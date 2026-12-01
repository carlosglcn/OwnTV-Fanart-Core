package tv.own.owntv.player

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities

/**
 * glcn: what this device can do with a film or an episode — read from the device itself, once, never guessed:
 *
 * - **video**: every decoder for the formats that matter, hardware or software, the largest picture it takes, and
 *   the profiles that decide a file (HEVC Main 10, the Dolby Vision profiles, AV1 / VP9 10-bit);
 * - **sound**: which coded formats the HDMI chain (TV, soundbar, receiver) accepts untouched, how many channels it
 *   takes as plain PCM, and which formats the app can decode itself (the device's decoders, or FFmpeg's);
 * - **screen**: the HDR kinds the display reports and its refresh rates.
 *
 * Today this feeds the playback report and each file's technical sheet ([MediaProbe]); it is the ground the player
 * will choose its route on, before the first frame, instead of trying and falling back.
 *
 * The sound part can change (another HDMI input, a soundbar switched on): [refreshAudio] reads it again.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object DeviceMediaMap {

    /** One decoder for one format. [maxWidth]×[maxHeight] is the largest picture it accepts. */
    data class VideoDecoder(
        val format: VideoFormat,
        val name: String,
        val hardware: Boolean,
        val maxWidth: Int,
        val maxHeight: Int,
        /** Profile names that matter for this format (see [VideoFormat]); empty when none are told apart. */
        val profiles: List<String>,
        /** Dolby Vision profile numbers (5, 7, 8…) — only for [VideoFormat.DOLBY_VISION]. */
        val dvProfiles: List<Int> = emptyList(),
    )

    enum class VideoFormat(val mime: String, val label: String) {
        H264("video/avc", "H.264"),
        HEVC("video/hevc", "HEVC"),
        DOLBY_VISION("video/dolby-vision", "Dolby Vision"),
        AV1("video/av01", "AV1"),
        VP9("video/x-vnd.on2.vp9", "VP9"),
        MPEG2("video/mpeg2", "MPEG-2"),
        MPEG4("video/mp4v-es", "MPEG-4 Part 2"),
        VC1("video/wvc1", "VC-1"),
    }

    /** A coded sound format and how this device can play it. */
    data class AudioSupport(
        val format: AudioFormat,
        /** The HDMI chain takes it as it is (bitstream / passthrough). */
        val passthrough: Boolean,
        /** A decoder of the device's own takes it. */
        val deviceDecoder: String?,
        /** The app's FFmpeg decoder takes it. */
        val ffmpeg: Boolean,
    ) {
        val decodable: Boolean get() = deviceDecoder != null || ffmpeg
    }

    enum class AudioFormat(val mime: String, val encoding: Int, val label: String) {
        AC3("audio/ac3", C.ENCODING_AC3, "Dolby Digital"),
        EAC3("audio/eac3", C.ENCODING_E_AC3, "Dolby Digital Plus"),
        EAC3_JOC("audio/eac3-joc", C.ENCODING_E_AC3_JOC, "Dolby Atmos (DD+)"),
        TRUEHD("audio/true-hd", C.ENCODING_DOLBY_TRUEHD, "Dolby TrueHD / Atmos"),
        AC4("audio/ac4", C.ENCODING_AC4, "Dolby AC-4"),
        DTS("audio/vnd.dts", C.ENCODING_DTS, "DTS"),
        DTS_HD("audio/vnd.dts.hd", C.ENCODING_DTS_HD, "DTS-HD MA / DTS:X"),
        DTS_UHD("audio/vnd.dts.uhd;profile=p2", C.ENCODING_DTS_UHD_P2, "DTS:X P2"),
    }

    data class Screen(
        /** "HDR10", "HLG", "Dolby Vision", "HDR10+" — what the display reports it shows. */
        val hdr: List<String>,
        val refreshRates: List<Float>,
        val width: Int,
        val height: Int,
    )

    data class Snapshot(
        val video: List<VideoDecoder>,
        val audio: List<AudioSupport>,
        /** Channels the HDMI chain takes as plain PCM (2 = stereo only, 6 = 5.1, 8 = 7.1). */
        val pcmChannels: Int,
        val screen: Screen?,
        val ffmpegAvailable: Boolean,
        val readAtMs: Long,
    )

    @Volatile private var video: List<VideoDecoder>? = null
    @Volatile private var audio: Triple<List<AudioSupport>, Int, Boolean>? = null
    @Volatile private var screen: Screen? = null
    @Volatile private var readAt = 0L

    /** The map, read on first use (a few milliseconds; call off the main thread when it can be the first). */
    fun snapshot(context: Context): Snapshot {
        val app = context.applicationContext
        val v = video ?: readVideo().also { video = it }
        val a = audio ?: readAudio(app).also { audio = it }
        val s = screen ?: readScreen(app).also { screen = it }
        if (readAt == 0L) readAt = System.currentTimeMillis()
        return Snapshot(v, a.first, a.second, s, a.third, readAt)
    }

    /** The sound chain again — after an HDMI or audio-device change. Decoders and screen do not change. */
    fun refreshAudio() {
        audio = null
        screen = null
    }

    // ---- video ----

    private fun readVideo(): List<VideoDecoder> = runCatching {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        VideoFormat.entries.flatMap { f ->
            infos.filter { info -> info.supportedTypes.any { it.equals(f.mime, true) } }.mapNotNull { info ->
                runCatching {
                    val type = info.supportedTypes.first { it.equals(f.mime, true) }
                    val caps = info.getCapabilitiesForType(type)
                    val vc = caps.videoCapabilities
                    val levels = caps.profileLevels.map { it.profile }.distinct()
                    VideoDecoder(
                        format = f,
                        name = info.name,
                        hardware = isHardware(info),
                        maxWidth = vc?.supportedWidths?.upper ?: 0,
                        maxHeight = vc?.supportedHeights?.upper ?: 0,
                        profiles = profileNames(f, levels),
                        dvProfiles = if (f == VideoFormat.DOLBY_VISION) levels.filter { it > 0 }.map { Integer.numberOfTrailingZeros(it) }.distinct().sorted() else emptyList(),
                    )
                }.getOrNull()
            }
        }
    }.getOrDefault(emptyList())

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated && !info.isSoftwareOnly
        else DecoderNames.isHardware(info.name) ?: false

    private fun profileNames(f: VideoFormat, profiles: List<Int>): List<String> = when (f) {
        VideoFormat.HEVC -> listOfNotNull(
            "Main".takeIf { MediaCodecInfo.CodecProfileLevel.HEVCProfileMain in profiles },
            "Main 10".takeIf { MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 in profiles },
            "HDR10".takeIf { MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 in profiles },
            "HDR10+".takeIf { MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus in profiles },
        )
        VideoFormat.AV1 -> listOfNotNull(
            "Main 8".takeIf { MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8 in profiles },
            "Main 10".takeIf { MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 in profiles },
            "HDR10".takeIf { MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 in profiles },
        )
        VideoFormat.VP9 -> listOfNotNull(
            "Profile 0".takeIf { MediaCodecInfo.CodecProfileLevel.VP9Profile0 in profiles },
            "Profile 2 (10-bit)".takeIf { MediaCodecInfo.CodecProfileLevel.VP9Profile2 in profiles },
            "HDR".takeIf { MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR in profiles },
        )
        else -> emptyList()
    }

    // ---- sound ----

    private fun readAudio(context: Context): Triple<List<AudioSupport>, Int, Boolean> {
        val caps = runCatching { AudioCapabilities.getCapabilities(context) }.getOrNull()
        val decoders = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        }.getOrDefault(emptyList())
        val ffmpeg = runCatching { tv.own.owntv.player.ffmpeg.FfmpegLibrary.isAvailable() }.getOrDefault(false)
        val list = AudioFormat.entries.map { f ->
            val base = f.mime.substringBefore(';')
            AudioSupport(
                format = f,
                passthrough = caps?.supportsEncoding(f.encoding) == true,
                deviceDecoder = decoders.firstOrNull { info -> info.supportedTypes.any { it.equals(base, true) } }?.name,
                ffmpeg = ffmpeg && runCatching { tv.own.owntv.player.ffmpeg.FfmpegLibrary.supportsFormat(base) }.getOrDefault(false),
            )
        }
        return Triple(list, caps?.maxChannelCount ?: 2, ffmpeg)
    }

    // ---- screen ----

    @Suppress("DEPRECATION")
    private fun readScreen(context: Context): Screen? = runCatching {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java) ?: return null
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val hdr = d.hdrCapabilities?.supportedHdrTypes?.map {
            when (it) {
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
                else -> "type $it"
            }
        }.orEmpty()
        val modes = d.supportedModes.orEmpty()
        val best = modes.maxByOrNull { it.physicalWidth * it.physicalHeight }
        Screen(
            hdr = hdr,
            refreshRates = modes.map { it.refreshRate }.distinct().sorted(),
            width = best?.physicalWidth ?: 0,
            height = best?.physicalHeight ?: 0,
        )
    }.getOrNull()

    // ---- report ----

    /** The map as plain lines for the playback report. */
    fun reportText(context: Context): String {
        val s = snapshot(context)
        return buildString {
            appendLine("--- this device: video decoders ---")
            VideoFormat.entries.forEach { f ->
                val ds = s.video.filter { it.format == f }
                if (ds.isEmpty()) { appendLine("${f.label}: none"); return@forEach }
                ds.forEach { d ->
                    val kind = if (d.hardware) "hardware" else "software"
                    val extra = buildList {
                        if (d.profiles.isNotEmpty()) add(d.profiles.joinToString(", "))
                        if (d.dvProfiles.isNotEmpty()) add("DV profiles " + d.dvProfiles.joinToString(", "))
                    }.joinToString(" · ")
                    appendLine("${f.label}: ${d.name} ($kind) · up to ${d.maxWidth}×${d.maxHeight}${if (extra.isNotEmpty()) " · $extra" else ""}")
                }
            }
            appendLine()
            appendLine("--- this device: sound ---")
            appendLine("HDMI chain takes PCM up to ${s.pcmChannels} channels · FFmpeg decoder ${if (s.ffmpegAvailable) "present" else "absent"}")
            s.audio.forEach { a ->
                val ways = buildList {
                    if (a.passthrough) add("passthrough")
                    a.deviceDecoder?.let { add("device decoder $it") }
                    if (a.ffmpeg) add("FFmpeg")
                }
                appendLine("${a.format.label}: ${if (ways.isEmpty()) "no way to play" else ways.joinToString(" · ")}")
            }
            s.screen?.let { sc ->
                appendLine()
                appendLine("--- this device: screen ---")
                appendLine("${sc.width}×${sc.height} · HDR: ${sc.hdr.ifEmpty { listOf("none") }.joinToString(", ")}")
                appendLine("Refresh rates: ${sc.refreshRates.joinToString(", ") { "%.3f".format(java.util.Locale.US, it) }}")
            }
        }
    }
}
