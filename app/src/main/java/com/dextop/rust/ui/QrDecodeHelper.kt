package com.dextop.rust.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import com.dextop.rust.RustCore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.max

/**
 * Pure-Rust QR code image decoder using `qr.decode` (`WanzenBug/rqrr`, Apache-2.0/MIT).
 * Zero Google Play Services / ML Kit / ZXing APK weight.
 */
object QrDecodeHelper {

    private const val MAX_DIM = 1024

    fun decodeFromUri(
        activity: BrowserActivity,
        scope: CoroutineScope,
        uri: Uri,
        onOpenUrl: (String) -> Unit
    ) {
        if (!RustCore.available) {
            Toast.makeText(activity, "Rust core unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    activity.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    val origW = bounds.outWidth
                    val origH = bounds.outHeight
                    if (origW <= 0 || origH <= 0) error("Invalid image")
                    var sample = 1
                    while (max(origW / sample, origH / sample) > MAX_DIM) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = activity.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    } ?: error("Cannot decode bitmap")
                    try {
                        val w = bmp.width
                        val h = bmp.height
                        val pixels = IntArray(w * h)
                        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                        val luma = ByteArray(w * h)
                        for (i in pixels.indices) {
                            val px = pixels[i]
                            val r = (px ushr 16) and 0xFF
                            val g = (px ushr 8) and 0xFF
                            val b = px and 0xFF
                            luma[i] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
                        }
                        val outBytes = RustCore.callBinaryOrNull(
                            "qr.decode",
                            JSONObject().put("width", w).put("height", h),
                            luma
                        ) ?: error("QR decoder returned empty result")
                        val json = JSONObject(outBytes.toString(Charsets.UTF_8))
                        val arr = json.optJSONArray("codes")
                        buildList {
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val c = arr.optString(i).trim()
                                    if (c.isNotEmpty()) add(c)
                                }
                            }
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            res.onSuccess { codes ->
                if (codes.isEmpty()) {
                    Toast.makeText(activity, "No QR code found in image", Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }
                val text = codes.first()
                val isUrl = text.startsWith("http://", true) || text.startsWith("https://", true)
                val builder = MaterialAlertDialogBuilder(activity)
                    .setTitle(if (codes.size > 1) "QR Codes Found (${codes.size})" else "QR Code Decoded")
                    .setMessage(text)
                    .setNeutralButton("Copy") { _, _ ->
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("QR Code", text))
                        Toast.makeText(activity, "Copied QR content", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null)
                if (isUrl) {
                    builder.setPositiveButton("Open URL") { _, _ -> onOpenUrl(text) }
                } else {
                    builder.setPositiveButton("Search") { _, _ -> onOpenUrl(text) }
                }
                builder.show()
            }.onFailure { err ->
                Toast.makeText(activity, "QR scan failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
