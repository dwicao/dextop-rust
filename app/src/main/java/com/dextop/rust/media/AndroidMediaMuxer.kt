package com.dextop.rust.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Zero-bloat MP4 muxer powered by Android's built-in MediaExtractor + MediaMuxer
 * (API 18+, zero ffmpeg binary overhead).
 *
 * Merges separate adaptive YouTube / DASH video (MP4/H.264/HEVC/AV1) and audio
 * (M4A/AAC) tracks into one playable MP4 file with monotonic sample timestamps.
 */
object AndroidMediaMuxer {

    private const val COPY_BUFFER_BYTES = 2 * 1024 * 1024

    fun muxToMp4(videoFile: File, audioFile: File, outputFile: File): Result<File> = runCatching {
        require(videoFile.exists() && videoFile.length() > 0L) { "Video track missing or empty" }
        require(audioFile.exists() && audioFile.length() > 0L) { "Audio track missing or empty" }
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, "${outputFile.name}.mux.tmp")

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val vTrackIdx = findTrack(videoExtractor, "video/")
                ?: error("No video track found in ${videoFile.name}")
            val aTrackIdx = findTrack(audioExtractor, "audio/")
                ?: error("No audio track found in ${audioFile.name}")

            videoExtractor.selectTrack(vTrackIdx)
            audioExtractor.selectTrack(aTrackIdx)

            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(vTrackIdx))
            val muxAudioTrack = muxer.addTrack(audioExtractor.getTrackFormat(aTrackIdx))
            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(COPY_BUFFER_BYTES)
            val info = MediaCodec.BufferInfo()
            copySamples(videoExtractor, muxer, muxVideoTrack, buffer, info)
            copySamples(audioExtractor, muxer, muxAudioTrack, buffer, info)

            muxer.stop()
            started = false
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            check(tmpFile.renameTo(outputFile)) { "Could not finalize muxed MP4" }
            outputFile
        } catch (t: Throwable) {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackIndex: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        var lastPts = -1L
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break
            var pts = extractor.sampleTime
            if (pts < 0L) pts = (lastPts + 1L).coerceAtLeast(0L)
            if (pts < lastPts) pts = lastPts
            lastPts = pts
            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = pts
            val extFlags = extractor.sampleFlags
            var muxFlags = 0
            if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }
            if ((extFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            }
            info.flags = muxFlags
            muxer.writeSampleData(trackIndex, buffer, info)
            extractor.advance()
        }
    }
}
