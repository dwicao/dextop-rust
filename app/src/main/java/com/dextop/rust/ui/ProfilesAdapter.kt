package com.dextop.rust.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.databinding.ItemProfileRowBinding
import com.dextop.rust.profiles.BrowserProfile

class ProfilesAdapter(
    private val onLaunch: (BrowserProfile) -> Unit,
    private val onEdit: (BrowserProfile) -> Unit,
    private val onMore: (BrowserProfile, View) -> Unit
) : ListAdapter<ProfilesAdapter.Row, ProfilesAdapter.VH>(DIFF) {

    data class Row(val profile: BrowserProfile, val isActive: Boolean)

    fun submit(profiles: List<BrowserProfile>, activeId: String) {
        submitList(profiles.map { Row(it, it.id == activeId) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemProfileRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    private fun currentRowAt(holder: RecyclerView.ViewHolder): Row? {
        val position = holder.bindingAdapterPosition
        return if (position == RecyclerView.NO_POSITION) null else getItem(position)
    }

    inner class VH(private val binding: ItemProfileRowBinding) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.btnLaunchProfile.setOnClickListener {
                val row = currentRowAt(this) ?: return@setOnClickListener
                if (!row.isActive) onLaunch(row.profile)
            }
            binding.btnEditProfile.setOnClickListener {
                currentRowAt(this)?.let { onEdit(it.profile) }
            }
            binding.btnProfileMore.setOnClickListener { view ->
                currentRowAt(this)?.let { onMore(it.profile, view) }
            }
            binding.root.setOnClickListener {
                val row = currentRowAt(this) ?: return@setOnClickListener
                if (!row.isActive) onLaunch(row.profile) else onEdit(row.profile)
            }
            binding.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.root.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.viewColorDot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnLaunchProfile.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnEditProfile.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnProfileMore.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }

        fun bind(row: Row) {
            val profile = row.profile
            val isActive = row.isActive
            binding.viewColorDot.backgroundTintList = ColorStateList.valueOf(profile.colorTag.colorHex)
            binding.tvProfileName.text = profile.name
            binding.tvActiveChip.visibility = if (isActive) View.VISIBLE else View.GONE
            binding.tvHardwareLine.text = profile.hardwareSummary()

            val regionParts = buildList {
                add(profile.proxy.displaySummary())
                if (profile.timezoneOverride.isNotBlank()) add(profile.timezoneOverride)
                if (profile.localeOverride.isNotBlank()) add(profile.localeOverride)
            }
            binding.tvProxyRegionLine.text = regionParts.joinToString(" · ")

            if (profile.notes.isNotBlank()) {
                binding.tvNotesLine.visibility = View.VISIBLE
                binding.tvNotesLine.text = profile.notes
            } else {
                binding.tvNotesLine.visibility = View.GONE
            }

            binding.btnLaunchProfile.text = if (isActive) "Active ✓" else "Launch"
            binding.btnLaunchProfile.isEnabled = !isActive

            // Accessibility: contentDescription for TalkBack (unified English)
            val profileLabel = buildString {
                append("Profile ${profile.name}. ")
                if (regionParts.isNotEmpty()) append(regionParts.joinToString(" · "))
                append(". ")
                if (isActive) append("Active. ") else append("Inactive. ")
                append("Tap to ${if (isActive) "edit" else "launch"} profile.")
            }
            binding.root.contentDescription = profileLabel

            binding.viewColorDot.contentDescription = "Color indicator for ${profile.name}"

            binding.btnLaunchProfile.contentDescription = if (isActive) {
                "Profile ${profile.name} is active"
            } else {
                "Launch profile ${profile.name}"
            }

            binding.btnEditProfile.contentDescription = "Edit profile ${profile.name}"
            binding.btnEditProfile.tooltipText = "Edit profile"

            binding.btnProfileMore.contentDescription = "More options for profile ${profile.name}"
            binding.btnProfileMore.tooltipText = "More options"
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem.profile.id == newItem.profile.id

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem == newItem
        }
    }
}
