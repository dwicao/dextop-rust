package com.dextop.rust.adblock

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject

data class SponsorSegment(
    val uuid: String,
    val category: String,
    val actionType: String,
    val startSeconds: Double,
    val endSeconds: Double
) {
    fun containsTime(seconds: Double, bufferSeconds: Double = 0.35): Boolean {
        return endSeconds - startSeconds >= 0.5 &&
            seconds >= startSeconds &&
            seconds < (endSeconds - bufferSeconds)
    }
}

/**
 * SponsorBlock utilities (privacy SHA-256 4-char prefix, response parsing,
 * and playback skip matching).
 *
 * Implementation lives in Rust (`dextop-core::sponsorblock`), mirroring the
 * runtime WebExtension implementation.
 */
object SponsorBlockHelper {

    fun sha256Prefix4(videoId: String): String {
        if (!RustCore.available) return "0000"
        return RustCore.callString(
            "sponsor.sha256Prefix4",
            JSONObject().put("videoId", videoId),
            "result"
        )
    }

    fun parseSegmentsResponse(jsonText: String, targetVideoId: String): List<SponsorSegment> {
        if (!RustCore.available) return emptyList()
        val arr = RustCore.callArray(
            "sponsor.parseSegments",
            JSONObject().put("json", jsonText).put("videoId", targetVideoId),
            "segments"
        )
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            SponsorSegment(
                uuid = obj.optString("uuid"),
                category = obj.optString("category"),
                actionType = obj.optString("actionType"),
                startSeconds = obj.optDouble("startSeconds"),
                endSeconds = obj.optDouble("endSeconds")
            )
        }
    }

    fun findSkipTarget(
        segments: List<SponsorSegment>,
        currentTimeSeconds: Double,
        alreadySkippedUuids: Set<String>
    ): SponsorSegment? {
        if (!RustCore.available) return null
        val segmentsJson = JSONArray().apply {
            segments.forEach { seg ->
                put(
                    JSONObject()
                        .put("uuid", seg.uuid)
                        .put("category", seg.category)
                        .put("actionType", seg.actionType)
                        .put("startSeconds", seg.startSeconds)
                        .put("endSeconds", seg.endSeconds)
                )
            }
        }
        val result = RustCore.call(
            "sponsor.findSkipTarget",
            JSONObject()
                .put("segments", segmentsJson)
                .put("currentTime", currentTimeSeconds)
                .put("skipped", JSONArray(alreadySkippedUuids.toList()))
        )
        val seg = result.optJSONObject("segment") ?: return null
        return SponsorSegment(
            uuid = seg.optString("uuid"),
            category = seg.optString("category"),
            actionType = seg.optString("actionType"),
            startSeconds = seg.optDouble("startSeconds"),
            endSeconds = seg.optDouble("endSeconds")
        )
    }
}
