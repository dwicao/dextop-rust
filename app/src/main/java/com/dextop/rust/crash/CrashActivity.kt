package com.dextop.rust.crash

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.dextop.rust.BuildConfig
import com.dextop.rust.databinding.ActivityCrashBinding
import com.dextop.rust.ui.BrowserActivity

/**
 * Runs in an isolated :crash_ui process so users always see exact error messages and stacktraces
 * even if the main browser process crashed.
 */
class CrashActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_REPORT = "extra_crash_report"
        const val EXTRA_SAVED_PATH = "extra_saved_path"
    }

    private lateinit var binding: ActivityCrashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCrashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val report = intent.getStringExtra(EXTRA_REPORT)
            ?: CrashLogger.readLastCrashReport(this)
            ?: "No crash report details recorded for Dextop v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})."
        val savedPath = intent.getStringExtra(EXTRA_SAVED_PATH) ?: "Download/Dextop"

        val summaryLine = report.lineSequence()
            .firstOrNull { it.startsWith("Exception:") }
            ?.removePrefix("Exception:")
            ?.trim()
            ?: "Unexpected browser error"

        binding.tvCrashSummary.text = summaryLine
        binding.tvCrashPath.text = "Saved log: $savedPath"
        binding.tvCrashStacktrace.text = report

        binding.btnCopyCrash.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Dextop Crash Log", report))
            Toast.makeText(this, "Stacktrace copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareCrash.setOnClickListener {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Dextop Crash Report")
                putExtra(Intent.EXTRA_TEXT, report)
            }
            runCatching {
                startActivity(Intent.createChooser(shareIntent, "Share crash log"))
            }.onFailure {
                Toast.makeText(this, "No share app available", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnRestartApp.setOnClickListener {
            val restartIntent = Intent(this, BrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(restartIntent)
            finish()
        }
    }
}
