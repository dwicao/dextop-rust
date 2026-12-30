package com.dextop.rust.data

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustStoreTest {

    @Test
    fun inMemoryPreferencesHandleTypesDefensiveCopiesClearAndListeners() {
        val prefs = RustSharedPreferences(
            docName = "unit_test_prefs",
            initial = mapOf(
                "count" to 7L,
                "ratio" to 2.5,
                "tags" to setOf("a", "b")
            ),
            persistent = false
        )
        assertEquals(7, prefs.getInt("count", 0))
        assertEquals(7L, prefs.getLong("count", 0L))
        assertEquals(2.5f, prefs.getFloat("ratio", 0f), 0.001f)

        val tagsCopy = prefs.getStringSet("tags", null)!!
        tagsCopy.add("mutated")
        assertEquals(setOf("a", "b"), prefs.getStringSet("tags", null))

        val changedKeys = mutableListOf<String?>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            changedKeys.add(key)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)

        // Writing the same value should not trigger listener noise
        prefs.edit().putLong("count", 7L).apply()
        assertTrue(changedKeys.isEmpty())

        assertTrue(
            prefs.edit()
                .clear()
                .putString("name", "dextop")
                .putBoolean("dark", true)
                .commit()
        )
        assertEquals("dextop", prefs.getString("name", null))
        assertTrue(prefs.getBoolean("dark", false))
        assertFalse(prefs.contains("count"))
        assertNull(prefs.getString("missing", null))
        assertEquals("dextop", prefs.snapshotJson().optString("name"))
        assertTrue(changedKeys.contains("name"))

        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Test
    fun cloneJson_producesIndependentDefensiveCopy() {
        val original = org.json.JSONObject().put("key", "initial").put("nested", org.json.JSONObject().put("n", 1))
        val copy = RustStore.cloneJson(original)!!
        copy.put("key", "mutated")
        copy.getJSONObject("nested").put("n", 99)
        assertEquals("initial", original.getString("key"))
        assertEquals(1, original.getJSONObject("nested").getInt("n"))
    }

    @Test
    fun duplicateListenerRegistration_firesOnlyOnce() {
        val prefs = RustSharedPreferences("dedupe_test", emptyMap(), persistent = false)
        var fireCount = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> fireCount++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        prefs.edit().putString("k", "v").commit()
        assertEquals(1, fireCount)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Test
    fun writeDocJsonString_rejectsUnreadyOrOversizedDoc() {
        assertFalse(RustStore.writeDocJsonString("unready_doc.json", "{}", sync = true))
        val big = "x".repeat(RustStore.MAX_DOC_BYTES + 1)
        assertFalse(RustStore.writeDocJsonString("too_big.json", big, sync = true))
    }
}
