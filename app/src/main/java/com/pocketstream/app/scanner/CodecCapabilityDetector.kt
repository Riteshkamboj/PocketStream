package com.pocketstream.app.scanner

import android.media.MediaCodecList
import com.pocketstream.app.model.CodecSupportResult

/**
 * Inspects actual Android MediaCodecList hardware/software decoders on the device
 * instead of blindly assuming containers/codecs are supported.
 */
object CodecCapabilityDetector {
    private val decodersByMime: Map<String, String> by lazy {
        val map = HashMap<String, String>()
        val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
        for (info in codecList.codecInfos) {
            if (info.isEncoder) continue
            for (type in info.supportedTypes) {
                val lower = type.lowercase()
                // Prefer hardware decoders when both exist
                val existing = map[lower]
                if (existing == null || !info.isSoftwareOnlyCompat()) {
                    map[lower] = info.name
                }
            }
        }
        map
    }

    private fun android.media.MediaCodecInfo.isSoftwareOnlyCompat(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            isSoftwareOnly
        } else {
            name.startsWith("OMX.google.", ignoreCase = true) ||
                name.startsWith("c2.android.", ignoreCase = true)
        }
    }

    fun checkSupport(videoMime: String?, audioMime: String?): CodecSupportResult {
        val vMime = videoMime?.lowercase()
        val aMime = audioMime?.lowercase()

        val videoDec = if (vMime != null) decodersByMime[vMime] else null
        val audioDec = if (aMime != null) decodersByMime[aMime] else null

        val vSupported = vMime == null || videoDec != null
        val aSupported = aMime == null || audioDec != null

        val warnings = mutableListOf<String>()
        if (!vSupported && vMime != null) {
            warnings += "No device decoder for video codec ($vMime); browser direct play may still work."
        }
        if (!aSupported && aMime != null) {
            warnings += "No device decoder for audio codec ($aMime)."
        }

        return CodecSupportResult(
            videoSupported = vSupported,
            audioSupported = aSupported,
            videoDecoderName = videoDec,
            audioDecoderName = audioDec,
            warning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
        )
    }

    fun summaryList(): List<String> {
        return decodersByMime.entries
            .filter { it.key.startsWith("video/") || it.key.startsWith("audio/") }
            .sortedBy { it.key }
            .map { "${it.key} -> ${it.value}" }
    }
}
