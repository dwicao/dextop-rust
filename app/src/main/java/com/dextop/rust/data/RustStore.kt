package com.dextop.rust.data

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Rust-owned persistence (Tier 2).
 *
 * [init] hands the app files directory to the Rust store once; preference
 * documents and text blobs then live as atomic JSON/text files under
 * `<filesDir>/dextop-store/` managed by `dextop-core::store`. The
 * [sharedPrefs] facade is a drop-in `SharedPreferences` replacement backed
 * by a Rust document (in-memory map + write-behind single-thread executor,
 * mirroring `apply()` semantics). On first use a legacy SharedPreferences
 * file's contents are imported into the Rust document; the legacy file is
 * left untouched as a rollback safety net. When the native store is
 * unavailable (e.g. plain JVM tests) the facade degrades to in-memory only.
 */
object RustStore {

    @Volatile
    private var ready = false
    private val initLock = Any()
    private val docCache = ConcurrentHashMap<String, JSONObject>()
    private val prefInstances = ConcurrentHashMap<String, SharedPreferences>()
    private val importsDone = ConcurrentHashMap.newKeySet<String>()
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rust-store-writer").apply { isDaemon = true }
    }

    // Pending async writes, coalesced per document: rapid successive
    // writeDoc calls for the same name (history on every navigation)
    // collapse into one serialization of the newest doc. Guarded by
    // pendingLock; the writer task re-reads the map at run time.
    private val pendingLock = Any()
    private val pendingDocs = HashMap<String, JSONObject>()
    private val pendingScheduled = HashSet<String>()
    private val pendingGenerations = HashMap<String, Long>()

    fun init(context: Context) {
        if (ready) return
        synchronized(initLock) {
            if (ready || !RustCore.available) return
            val dir = context.applicationContext.filesDir
            val ok = runCatching {
                RustCore.callBool("store.init", JSONObject().put("dir", dir.absolutePath))
            }.getOrDefault(false)
            ready = ok
        }
    }

    fun isReady(): Boolean = ready && RustCore.available

    private fun sanitize(raw: String): String = buildString(raw.length) {
        for (c in raw) append(if (c.isLetterOrDigit() || c == '.' || c == '_' || c == '-') c else '_')
    }

    const val MAX_DOC_BYTES = 16 * 1024 * 1024

    fun sharedPrefs(context: Context, name: String): SharedPreferences {
        val docName = "prefs_" + sanitize(name) + ".json"
        prefInstances[docName]?.let { return it }
        synchronized(initLock) {
            prefInstances[docName]?.let { return it }
            val created = createSharedPrefs(context, docName, name)
            prefInstances[docName] = created
            // Drop the transient JSON copy now that RustSharedPreferences owns the map.
            docCache.remove(docName)
            return created
        }
    }

    private fun createSharedPrefs(context: Context, docName: String, legacyName: String): SharedPreferences {
        if (!isReady()) return RustSharedPreferences(docName, emptyMap(), persistent = false)
        val rawBytes = runCatching { RustCore.nativeReadDocRaw(docName) }.getOrNull()
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            val rawText = String(rawBytes, Charsets.UTF_8)
            val parsed = runCatching { JSONObject(rawText) }.getOrNull()
            if (parsed != null) {
                return RustSharedPreferences(docName, jsonToMap(parsed), persistent = true)
            }
            // Back up corrupt JSON before falling back so user prefs/profiles are never silently lost.
            runCatching {
                writeText("${docName}.corrupt_${System.currentTimeMillis()}.bak", rawText)
            }
        }
        val legacyAll = runCatching {
            context.applicationContext.getSharedPreferences(legacyName, Context.MODE_PRIVATE).all
        }.getOrNull()
        val imported = legacyAll.orEmpty().mapValues { (_, v) -> normalizeValue(v) }.filterValues { it != null }
        val prefs = RustSharedPreferences(docName, imported, persistent = true)
        if (imported.isNotEmpty()) {
            writeDoc(docName, prefs.snapshotJson(), sync = true)
        }
        return prefs
    }

    internal fun normalizeValue(v: Any?): Any? = when (v) {
        null -> null
        is Set<*> -> LinkedHashSet(v.map { it.toString() })
        is JSONArray -> LinkedHashSet(List(v.length()) { i -> v.optString(i) })
        is JSONObject -> null
        else -> v
    }

    internal fun jsonToMap(doc: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in doc.keys()) {
            val v = doc.opt(key) ?: continue
            if (v === JSONObject.NULL) continue
            val normalized = normalizeValue(v)
            if (normalized != null) out[key] = normalized
        }
        return out
    }

    internal fun cloneJson(doc: JSONObject): JSONObject? =
        runCatching { JSONObject(doc.toString()) }.getOrNull()

    fun readDoc(name: String): JSONObject? {
        if (!prefInstances.containsKey(name)) {
            synchronized(pendingLock) {
                docCache[name]?.let { cached -> return cloneJson(cached) }
            }
        }
        if (!isReady()) return null
        val bytes = runCatching { RustCore.nativeReadDocRaw(name) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (!prefInstances.containsKey(name)) {
            synchronized(pendingLock) {
                docCache[name] = json
            }
            return cloneJson(json)
        }
        return json
    }

    /** Persists [doc]; async unless [sync], which waits for the write.
     *  Uses raw UTF-8 byte JNI to skip triple JSON serialize/parse/clone.
     *  Skips retaining a duplicate JSONObject copy once a SharedPreferences
     *  instance already owns the in-memory map. */
    fun writeDoc(name: String, doc: JSONObject, sync: Boolean = false): Boolean {
        if (!isReady()) return false
        if (sync) {
            val task = submitWriteDoc(name, doc, sync = true) ?: return false
            return runCatching { task.get() }.getOrDefault(false)
        }
        return submitWriteDoc(name, doc, sync = false) != null
    }

    /** Enqueues [doc] on the single writer thread; returns the Future when [sync].
     *  Callers that mutate an in-memory map under a lock can call this while holding
     *  the lock to preserve exact write ordering, then await the returned Future outside. */
    internal fun submitWriteDoc(
        name: String,
        doc: JSONObject,
        sync: Boolean
    ): java.util.concurrent.Future<Boolean>? {
        if (!isReady()) return null
        val serialized = doc.toString()
        val bytes = serialized.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_DOC_BYTES) return null
        val cachedCopy = if (prefInstances.containsKey(name)) null else runCatching { JSONObject(serialized) }.getOrNull()
        if (sync) {
            val myGen = synchronized(pendingLock) {
                if (cachedCopy != null) {
                    docCache[name] = cachedCopy
                } else {
                    docCache.remove(name)
                }
                pendingDocs.remove(name)
                val g = (pendingGenerations[name] ?: 0L) + 1L
                pendingGenerations[name] = g
                g
            }
            return writer.submit<Boolean> {
                val superseded = synchronized(pendingLock) {
                    (pendingGenerations[name] ?: 0L) != myGen
                }
                if (superseded) {
                    false
                } else {
                    runCatching { RustCore.nativeWriteDocRaw(name, bytes) }.getOrDefault(false)
                }
            }
        }
        var schedule = false
        synchronized(pendingLock) {
            if (cachedCopy != null) {
                docCache[name] = cachedCopy
            } else {
                docCache.remove(name)
            }
            val gen = (pendingGenerations[name] ?: 0L) + 1L
            pendingGenerations[name] = gen
            pendingDocs[name] = doc
            if (pendingScheduled.add(name)) schedule = true
        }
        if (schedule) {
            writer.submit {
                while (true) {
                    val next: JSONObject?
                    val nextGen: Long
                    synchronized(pendingLock) {
                        next = pendingDocs.remove(name)
                        nextGen = pendingGenerations[name] ?: 0L
                        if (next == null) pendingScheduled.remove(name)
                    }
                    if (next == null) break
                    runCatching {
                        val stale = synchronized(pendingLock) {
                            (pendingGenerations[name] ?: 0L) != nextGen
                        }
                        if (!stale) {
                            val bytes = next.toString().toByteArray(Charsets.UTF_8)
                            if (bytes.size <= MAX_DOC_BYTES) {
                                RustCore.nativeWriteDocRaw(name, bytes)
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    /** Persists an already-serialized JSON string directly as raw UTF-8 bytes. */
    fun writeDocJsonString(name: String, json: String, doc: JSONObject? = null, sync: Boolean = false): Boolean {
        if (!isReady()) return false
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_DOC_BYTES) return false
        val cachedCopy = if (doc != null && !prefInstances.containsKey(name)) cloneJson(doc) else null
        val myGen = synchronized(pendingLock) {
            if (cachedCopy != null) {
                docCache[name] = cachedCopy
            } else {
                docCache.remove(name)
            }
            val g = (pendingGenerations[name] ?: 0L) + 1L
            pendingGenerations[name] = g
            pendingDocs.remove(name)
            g
        }
        if (sync) {
            val task = writer.submit<Boolean> {
                val superseded = synchronized(pendingLock) {
                    (pendingGenerations[name] ?: 0L) != myGen
                }
                if (superseded) false
                else runCatching { RustCore.nativeWriteDocRaw(name, bytes) }.getOrDefault(false)
            }
            return runCatching { task.get() }.getOrDefault(false)
        }
        writer.submit {
            val superseded = synchronized(pendingLock) {
                (pendingGenerations[name] ?: 0L) != myGen
            }
            if (!superseded) {
                runCatching { RustCore.nativeWriteDocRaw(name, bytes) }
            }
        }
        return true
    }

    // --- text blobs (filter caches, startup props) via the binary channel ---

    fun readText(name: String): String? {
        if (!isReady()) return null
        val bytes = RustCore.callBinaryOrNull("store.readText", JSONObject().put("name", name))
            ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    fun writeText(name: String, text: String): Boolean {
        if (!isReady()) return false
        val payload = text.toByteArray(Charsets.UTF_8)
        val task = writer.submit<Boolean> {
            val out = RustCore.callBinaryOrNull(
                "store.writeText",
                JSONObject().put("name", name),
                payload
            )
            out != null && out.isNotEmpty() && out[0].toInt() != 0
        }
        return runCatching { task.get() }.getOrDefault(false)
    }

    /** (sizeBytes, mtimeMs) or null when absent. */
    fun stat(name: String): Pair<Long, Long>? {
        if (!isReady()) return null
        val result = RustCore.callOrNull("store.stat", JSONObject().put("name", name)) ?: return null
        val size = result.optLong("size", -1L)
        if (size < 0L) return null
        return size to result.optLong("mtimeMs", 0L)
    }

    fun delete(name: String): Boolean {
        val delGen = synchronized(pendingLock) {
            val g = (pendingGenerations[name] ?: 0L) + 1L
            pendingGenerations[name] = g
            pendingDocs.remove(name)
            docCache.remove(name)
            g
        }
        if (!isReady()) {
            synchronized(pendingLock) {
                if (pendingGenerations[name] == delGen) pendingGenerations.remove(name)
            }
            return false
        }
        val task = writer.submit<Boolean> {
            val result = RustCore.callOrNull("store.delete", JSONObject().put("name", name))
            synchronized(pendingLock) {
                if (pendingGenerations[name] == delGen) {
                    pendingGenerations.remove(name)
                }
            }
            result?.optBoolean("result") ?: false
        }
        return runCatching { task.get() }.getOrDefault(false)
    }

    /** One-time legacy file import: copies [fromPath] in when absent. */
    fun importFileOnce(name: String, fromPath: String) {
        if (!importsDone.add(name)) return
        if (!isReady()) return
        runCatching {
            RustCore.callOrNull(
                "store.importFile",
                JSONObject().put("name", name).put("path", fromPath)
            )
        }
    }

    /** Blocks until queued async writes have been handed to Rust. */
    fun awaitIdle() {
        runCatching { writer.submit { }.get() }
    }

    const val STARTUP_PROPS_NAME = "startup_props.properties"
    const val STARTUP_PROPS_FILE_LEGACY = "fingerprint_startup.properties"
    internal val startupPropsLock = Any()

    /**
     * Startup fingerprint properties text (timezone/locale/screen preset),
     * from the Rust store with one-time legacy file import and legacy-file
     * fallback. Returns null when nothing was ever persisted.
     */
    fun readStartupPropsText(context: Context): String? {
        readText(STARTUP_PROPS_NAME)?.let { return it }
        val legacy = File(context.applicationContext.filesDir, STARTUP_PROPS_FILE_LEGACY)
        if (!legacy.exists()) return null
        importFileOnce(STARTUP_PROPS_NAME, legacy.absolutePath)
        readText(STARTUP_PROPS_NAME)?.let { return it }
        return runCatching { legacy.readText(Charsets.UTF_8) }.getOrNull()
    }
}

/**
 * `SharedPreferences` backed by a Rust store document. Reads come from the
 * in-memory map; `apply()` writes behind on RustStore's single writer
 * thread, `commit()` waits for the write and reports success.
 */
class RustSharedPreferences internal constructor(
    private val docName: String,
    initial: Map<String, Any?>,
    private val persistent: Boolean
) : SharedPreferences {

    private val lock = Any()
    private val data = ConcurrentHashMap<String, Any>()
    private val listeners = CopyOnWriteArrayList<WeakReference<SharedPreferences.OnSharedPreferenceChangeListener>>()

    init {
        for ((k, v) in initial) {
            val normalized = RustStore.normalizeValue(v) ?: continue
            data[k] = normalized
        }
    }

    fun snapshotJson(): JSONObject {
        val obj = JSONObject()
        for ((k, v) in data) {
            obj.put(k, if (v is Set<*>) JSONArray(v.toList()) else v)
        }
        return obj
    }

    override fun getAll(): MutableMap<String, *> {
        val out = HashMap<String, Any>()
        for ((k, v) in data) out[k] = if (v is Set<*>) LinkedHashSet(v) else v
        return out
    }

    override fun getString(key: String, defValue: String?): String? =
        data[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
        val v = data[key] as? Set<String> ?: return defValues
        return LinkedHashSet(v)
    }

    override fun getInt(key: String, defValue: Int): Int =
        (data[key] as? Number)?.toInt() ?: defValue

    override fun getLong(key: String, defValue: Long): Long =
        (data[key] as? Number)?.toLong() ?: defValue

    override fun getFloat(key: String, defValue: Float): Float =
        (data[key] as? Number)?.toFloat() ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        data[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = data.containsKey(key)

    override fun edit(): SharedPreferences.Editor = RustEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        synchronized(lock) {
            listeners.removeAll { it.get() == null || it.get() === listener }
            listeners.add(WeakReference(listener))
        }
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        synchronized(lock) {
            listeners.removeAll { it.get() == null || it.get() === listener }
        }
    }

    private inner class RustEditor : SharedPreferences.Editor {
        private val staged = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            staged[key] = value; return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            staged[key] = values?.let { LinkedHashSet(it) }; return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            staged[key] = value; return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            staged[key] = value; return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            staged[key] = value; return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            staged[key] = value; return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            staged[key] = null; return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearAll = true; staged.clear(); return this
        }

        override fun commit(): Boolean = finish(sync = true)

        override fun apply() {
            finish(sync = false)
        }

        private fun finish(sync: Boolean): Boolean {
            val changed = ArrayList<String>()
            val pendingFuture: java.util.concurrent.Future<Boolean>?
            synchronized(lock) {
                if (clearAll) {
                    changed.addAll(data.keys)
                    data.clear()
                }
                for ((k, v) in staged) {
                    if (v == null) {
                        if (data.remove(k) != null) changed.add(k)
                    } else {
                        if (data[k] != v) changed.add(k)
                        data[k] = v
                    }
                }
                staged.clear()
                clearAll = false
                pendingFuture = if (persistent) {
                    RustStore.submitWriteDoc(docName, snapshotJson(), sync = sync)
                } else {
                    null
                }
            }
            val ok = if (sync && persistent) {
                pendingFuture?.let { runCatching { it.get() }.getOrDefault(false) } ?: false
            } else {
                true
            }
            if (changed.isNotEmpty()) {
                val live = listeners.mapNotNull { it.get() }
                for (listener in live) {
                    for (k in changed) listener.onSharedPreferenceChanged(this@RustSharedPreferences, k)
                }
            }
            return ok
        }
    }
}
