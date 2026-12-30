package com.dextop.rust.ui

import android.graphics.Bitmap
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.databinding.ItemExtensionRowBinding
import org.mozilla.geckoview.WebExtension

class ExtensionsAdapter(
    private var items: List<WebExtension>,
    private var actions: Map<String, WebExtension.Action>,
    private val onToggleEnabled: (WebExtension, Boolean) -> Unit,
    private val onTogglePrivate: (WebExtension, Boolean) -> Unit,
    private val onOpenAction: (WebExtension) -> Unit,
    private val onOpenOptions: (WebExtension) -> Unit,
    private val onUninstall: (WebExtension) -> Unit
) : RecyclerView.Adapter<ExtensionsAdapter.ExtViewHolder>() {

    // Extension icons are decoded through GeckoResult on every bind otherwise; the
    // list is tiny and infrequently updated, so a plain Adapter (not ListAdapter)
    // is kept: Gecko MetaData instances are mutable snapshots, which makes
    // DiffUtil contents-equality unreliable for toggle state.
    private val iconCache = LruCache<String, Bitmap>(24)

    fun update(newItems: List<WebExtension>, newActions: Map<String, WebExtension.Action>) {
        val activeIds = newItems.mapTo(HashSet()) { it.id }
        iconCache.snapshot().keys.forEach { id ->
            if (id !in activeIds) iconCache.remove(id)
        }
        items = newItems
        actions = newActions
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ExtViewHolder {
        val binding = ItemExtensionRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ExtViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ExtViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ExtViewHolder(private val binding: ItemExtensionRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var boundExt: WebExtension? = null
        private var boundExtId: String? = null
        private var suppressSwitchCallback = false

        init {
            binding.switchExtEnabled.setOnCheckedChangeListener { _, isChecked ->
                val ext = boundExt
                if (!suppressSwitchCallback && ext != null) onToggleEnabled(ext, isChecked)
            }
            binding.btnExtPrivate.setOnClickListener {
                val ext = boundExt ?: return@setOnClickListener
                onTogglePrivate(ext, !ext.metaData.allowedInPrivateBrowsing)
            }
            binding.btnExtOpen.setOnClickListener {
                boundExt?.let(onOpenAction)
            }
            binding.btnExtOptions.setOnClickListener {
                boundExt?.let(onOpenOptions)
            }
            binding.root.setOnClickListener {
                val ext = boundExt ?: return@setOnClickListener
                if (ext.metaData.enabled) onOpenAction(ext)
            }
            binding.btnExtRemove.setOnClickListener {
                boundExt?.let(onUninstall)
            }
            binding.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.root.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.ivExtIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.switchExtEnabled.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnExtPrivate.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnExtOpen.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnExtOptions.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnExtRemove.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }

        fun bind(ext: WebExtension) {
            boundExt = ext
            boundExtId = ext.id
            val meta = ext.metaData
            val title = meta.name?.takeIf { it.isNotBlank() } ?: ext.id
            val version = meta.version.takeIf { it.isNotBlank() }?.let { "v$it" }.orEmpty()
            val desc = meta.description?.takeIf { it.isNotBlank() } ?: ext.id

            binding.tvExtName.text = listOf(title, version).filter { it.isNotBlank() }.joinToString(" ")
            binding.tvExtDesc.text = desc

            binding.ivExtIcon.setImageResource(R.drawable.ic_extension)
            binding.ivExtIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(binding.root.context, R.color.dextop_text_secondary)
            )
            val cachedIcon = iconCache.get(ext.id)
            if (cachedIcon != null) {
                binding.ivExtIcon.setImageBitmap(cachedIcon)
                binding.ivExtIcon.imageTintList = null
            } else {
                meta.icon.getBitmap(96).accept(
                    { bmp ->
                        if (bmp != null) {
                            iconCache.put(ext.id, bmp)
                            // Guard against a recycled holder now showing another extension.
                            if (boundExtId == ext.id) {
                                binding.ivExtIcon.setImageBitmap(bmp)
                                binding.ivExtIcon.imageTintList = null
                            }
                        }
                    },
                    { _ -> }
                )
            }

            suppressSwitchCallback = true
            binding.switchExtEnabled.isChecked = meta.enabled
            suppressSwitchCallback = false

            val allowedPrivate = meta.allowedInPrivateBrowsing
            binding.btnExtPrivate.text = if (allowedPrivate) "Private: ON" else "Private: OFF"

            val hasOptions = !meta.optionsPageUrl.isNullOrBlank()
            val isEnabled = meta.enabled
            binding.btnExtOpen.visibility = if (isEnabled) View.VISIBLE else View.GONE
            binding.btnExtOptions.visibility = if (isEnabled) View.VISIBLE else View.GONE
            binding.btnExtOptions.text = if (hasOptions) "Dashboard" else "Settings"

            // Accessibility: contentDescription for TalkBack (unified English)
            val enabledLabel = if (isEnabled) "enabled" else "disabled"
            val privateLabel = if (allowedPrivate) "allowed in private mode" else "blocked in private mode"
            val extLabel = buildString {
                append("Extension $title. ")
                if (version.isNotEmpty()) append("$version. ")
                append("$desc. Status: $enabledLabel. $privateLabel.")
            }
            binding.root.contentDescription = extLabel

            binding.ivExtIcon.contentDescription = "Extension icon for $title"

            binding.switchExtEnabled.contentDescription = if (isEnabled) {
                "Disable extension $title"
            } else {
                "Enable extension $title"
            }

            binding.btnExtPrivate.contentDescription = if (allowedPrivate) {
                "Disallow $title in private mode"
            } else {
                "Allow $title in private mode"
            }
            binding.btnExtPrivate.tooltipText = if (allowedPrivate) {
                "Allowed in private tabs"
            } else {
                "Off in private tabs"
            }

            binding.btnExtOpen.contentDescription = "Open action for $title"
            binding.btnExtOpen.tooltipText = "Open popup"

            binding.btnExtOptions.contentDescription = if (hasOptions) {
                "Open dashboard for $title"
            } else {
                "Open settings for $title"
            }
            binding.btnExtOptions.tooltipText = if (hasOptions) "Dashboard" else "Settings"

            binding.btnExtRemove.contentDescription = "Uninstall extension $title"
            binding.btnExtRemove.tooltipText = "Uninstall"
        }
    }
}
