package com.dextop.rust.ui

import android.net.Uri
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.dextop.rust.BuildConfig
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.databinding.DialogEngineUpdaterBinding
import com.dextop.rust.tabs.TabManager
import com.dextop.rust.update.EngineUpdateReport
import com.dextop.rust.update.GeckoEngineChannel
import com.dextop.rust.update.GeckoEngineUpdater
import com.dextop.rust.update.RemoteVersionInfo
import com.dextop.rust.update.UpdateChecker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Update-checker & engine-updater dialog controller for Dextop.
 *
 * Owns the startup update check, the GeckoEngine & Browser updater dialog,
 * the update-available prompt, and the APK download + verify + install flow.
 * All coroutines run on the activity [lifecycleScope]; blocking file and
 * network verification work is shifted to [Dispatchers.IO].
 */
class UpdateUiController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val effectiveDesktopModeProvider: () -> Boolean,
    private val isAlive: () -> Boolean,
    private val promptInstallApk: (apkFile: File) -> Unit,
    private val showDownloadsDialog: () -> Unit
) {

    fun maybeRunStartupUpdateCheck() {
        if (!UpdateChecker.shouldRunPeriodicCheck(activity)) return
        lifecycleScope.launch {
            // Don't compete with the first page load / Gecko startup for network + threads.
            delay(4_000L)
            val update = UpdateChecker.checkForUpdate()
            UpdateChecker.markChecked(activity)
            if (update != null && isAlive()) {
                showUpdateAvailableDialog(update)
            }
        }
    }

    fun showEngineUpdaterDialog() {
        val themeCtx = activity.themeContext()
        val updBinding = DialogEngineUpdaterBinding.inflate(LayoutInflater.from(themeCtx))
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        var latestReport: EngineUpdateReport? = null

        updBinding.tvEngineBundledInfo.text = buildString {
            append("• Dextop App: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n")
            append("• GeckoEngine: GeckoView ${BuildConfig.GECKOVIEW_VERSION}\n")
            append("• Desktop UA: Firefox ${BuildConfig.FIREFOX_VERSION} (True Stealth: ${if (app.adblockManager.status.value.stealthModeEnabled) "On" else "Off"})")
        }

        val currentChannel = GeckoEngineUpdater.getSelectedChannel(activity)
        when (currentChannel) {
            GeckoEngineChannel.RELEASE -> updBinding.rbEngineRelease.isChecked = true
            GeckoEngineChannel.NIGHTLY -> updBinding.rbEngineNightly.isChecked = true
        }

        var checkJob: kotlinx.coroutines.Job? = null
        fun runCheck() {
            checkJob?.cancel()
            updBinding.pbEngineCheck.visibility = View.VISIBLE
            updBinding.btnEngineInstallApk.isEnabled = false
            updBinding.tvEngineRemoteStatus.text = "Checking Mozilla Maven & GitHub Releases…"
            checkJob = lifecycleScope.launch {
                val report = GeckoEngineUpdater.checkEngineAndAppStatus(activity)
                if (!isAlive()) return@launch
                latestReport = report
                updBinding.pbEngineCheck.visibility = View.GONE
                UpdateChecker.markChecked(activity)

                val remoteApp = report.remoteAppInfo
                updBinding.tvEngineRemoteStatus.text = buildString {
                    append("• Upstream (${report.channel.label}): ${report.upstreamGeckoVersion ?: "unavailable"}")
                    if (report.hasUpstreamEngineUpdate) append(" (Newer!)")
                    append("\n• Latest GitHub APK: ")
                    if (remoteApp != null) {
                        val codePart = if (remoteApp.versionCode > 0) "code ${remoteApp.versionCode}" else "GitHub release"
                        append("${remoteApp.tag} ($codePart)")
                        if (remoteApp.geckoviewVersion.isNotBlank()) {
                            append(" · GeckoView ${remoteApp.geckoviewVersion}")
                        }
                        if (report.hasAppApkUpdate) append(" — Ready to install!")
                    } else {
                        append("unavailable")
                    }
                }
                updBinding.btnEngineInstallApk.isEnabled = report.hasAppApkUpdate
                updBinding.btnEngineInstallApk.text = if (report.hasAppApkUpdate && remoteApp != null) {
                    "Download & Install ${remoteApp.tag}"
                } else {
                    "Up to Date"
                }
            }
        }

        updBinding.rgEngineChannel.setOnCheckedChangeListener { _, checkedId ->
            val next = if (checkedId == R.id.rbEngineNightly) {
                GeckoEngineChannel.NIGHTLY
            } else {
                GeckoEngineChannel.RELEASE
            }
            GeckoEngineUpdater.setSelectedChannel(activity, next)
            runCheck()
        }

        updBinding.btnEngineRecheck.setOnClickListener { runCheck() }
        updBinding.btnEngineInstallApk.setOnClickListener {
            val info = latestReport?.remoteAppInfo ?: return@setOnClickListener
            dialog.dismiss()
            startUpdateDownload(info)
        }
        updBinding.btnEngineBuildWorkflow.setOnClickListener {
            dialog.dismiss()
            tabManager.openNewTab(
                initialUrl = GeckoEngineUpdater.WORKFLOW_DISPATCH_URL,
                isPrivate = false,
                desktopMode = effectiveDesktopModeProvider(),
                select = true
            )
        }

        dialog = MaterialAlertDialogBuilder(themeCtx)
            .setTitle("GeckoEngine & Browser Updater")
            .setView(updBinding.root)
            .setPositiveButton("Close", null)
            .setOnDismissListener { checkJob?.cancel() }
            .show()
        ResponsiveDialog.apply(dialog)

        runCheck()
    }

    fun showUpdateAvailableDialog(info: RemoteVersionInfo) {
        val latestLabel = if (info.versionCode > 0) {
            "v${info.versionName} (${info.versionCode})"
        } else {
            "v${info.versionName}"
        }
        val message = buildString {
            append("Current: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            append("Latest: $latestLabel\n\n")
            if (info.releaseNotes.isNotBlank()) {
                append(info.releaseNotes)
            } else {
                append("A new Dextop APK release is available.")
            }
        }
        val dlg = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Update Available (${info.tag})")
            .setMessage(message)
            .setNegativeButton("Later", null)
            .setPositiveButton("Download & Install") { _, _ ->
                startUpdateDownload(info)
            }
            .show()
        ResponsiveDialog.apply(dlg)
    }

    fun startUpdateDownload(info: RemoteVersionInfo) {
        Toast.makeText(activity, "Downloading Dextop ${info.tag}…", Toast.LENGTH_SHORT).show()
        val filename = "Dextop-${info.tag}-release.apk"
        val appCtx = activity.applicationContext
        app.downloader.enqueue(
            url = info.apkUrl,
            filename = filename,
            mimeType = "application/vnd.android.package-archive"
        ) { completed ->
            lifecycleScope.launch {
                val target = completed.savedPathOrUri
                var stagedTempFile: File? = null
                val apkFile: File? = if (target.startsWith("content://")) {
                    withContext(Dispatchers.IO) {
                        val tmp = File(appCtx.cacheDir, "update-${System.nanoTime()}.apk")
                        runCatching {
                            val input = appCtx.contentResolver.openInputStream(Uri.parse(target))
                                ?: return@runCatching null
                            input.use { src ->
                                tmp.outputStream().use { out -> src.copyTo(out) }
                            }
                            if (tmp.exists() && tmp.length() > 0L) tmp else null
                        }.getOrElse {
                            runCatching { tmp.delete() }
                            null
                        }
                    }.also { stagedTempFile = it }
                } else {
                    val f = File(target)
                    if (withContext(Dispatchers.IO) { f.exists() }) f else null
                }
                if (apkFile == null) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appCtx,
                            "Update downloaded to Downloads: ${completed.filename}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
                val valid = withContext(Dispatchers.IO) {
                    UpdateChecker.verifyDownloadedApk(apkFile, info.sha256Url)
                }
                if (!valid) {
                    withContext(Dispatchers.IO) { runCatching { apkFile.delete() } }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appCtx,
                            "APK checksum verification failed!",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    if (isAlive()) {
                        promptInstallApk(apkFile)
                    } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                        appCtx.packageManager.canRequestPackageInstalls()
                    ) {
                        runCatching {
                            appCtx.startActivity(UpdateChecker.buildApkInstallIntent(appCtx, apkFile))
                        }.onFailure {
                            stagedTempFile?.let { tmp -> runCatching { tmp.delete() } }
                        }
                    } else {
                        Toast.makeText(
                            appCtx,
                            "Verified update ready in Downloads: ${completed.filename}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        showDownloadsDialog()
    }
}
