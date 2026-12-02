package tv.own.owntv.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.inspector.MetadataRetriever
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * glcn: a film's or an episode's technical sheet, read from the file's own header **before it plays** — container,
 * the picture (codec, size, frame rate, bit depth, HDR / Dolby Vision profile), every sound track (codec, channels,
 * language) and the subtitles — and set against what this device can do ([DeviceMediaMap]).
 *
 * Read while the title waits on screen (a settled focus, a show's page): only the header, a few hundred KB at most,
 * one file at a time, and dropped the moment anything starts playing ([cancelPending]) — a panel that allows one
 * connection must never find this one in the way.
 *
 * Kept per title (its content key), in memory and in a small file, with what happened when it played ([note]):
 * the playback report shows the last ones. The player will choose its route from these sheets (engine, decoding,
 * sound path) instead of trying and falling back.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object MediaProbe {

    enum class Kind { VIDEO, AUDIO, TEXT, OTHER }

    data class Track(
        val kind: Kind,
        val mime: String?,
        val codecs: String?,
        val language: String?,
        val label: String?,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Float = 0f,
        val bitDepth: Int = 0,
        /** [C.COLOR_TRANSFER_ST2084] (PQ, HDR10), [C.COLOR_TRANSFER_HLG], or another / unknown. */
        val transfer: Int = Format.NO_VALUE,
        val channels: Int = 0,
        val sampleRate: Int = 0,
        val bitrate: Int = 0,
    ) {
        /** The Dolby Vision profile from `dvhe.08.06` / `dvh1.05.06`, or null. */
        val dvProfile: Int?
            get() = codecs?.takeIf { it.startsWith("dvh") || it.startsWith("dav") }
                ?.split('.')?.getOrNull(1)?.toIntOrNull()
    }

    data class Sheet(
        val key: String,
        val title: String?,
        val atMs: Long,
        val container: String?,
        val durationMs: Long,
        val tracks: List<Track>,
        /** Why the header could not be read (ExoPlayer's own parsers refused it, the server, a timeout). */
        val failure: String? = null,
        /** What happened when it played — "failed on mpv: …", newest last. */
        val notes: List<String> = emptyList(),
    ) {
        val video: Track? get() = tracks.firstOrNull { it.kind == Kind.VIDEO }
        val audio: List<Track> get() = tracks.filter { it.kind == Kind.AUDIO }
        val text: List<Track> get() = tracks.filter { it.kind == Kind.TEXT }
    }

    private const val SETTLE_MS = 1_500L
    /** A sheet older than this is read again before the player routes by it (a week). */
    private const val FRESH_MS = 7L * 24 * 60 * 60 * 1000
    private const val PROBE_TIMEOUT_MS = 10_000L
    private const val MEMORY_MAX = 200
    private const val FILE_MAX = 30
    private const val NOTES_MAX = 6
    private const val FILE_NAME = "media_sheets.json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sheets = object : LinkedHashMap<String, Sheet>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Sheet>?) = size > MEMORY_MAX
    }
    @Volatile private var pending: Job? = null
    @Volatile private var pendingKey: String? = null
    @Volatile private var loaded = false
    private var appContext: Context? = null

    /**
     * The sheet read for [key] within the last [FRESH_MS] — what the player routes by. An older one (the file may
     * have been replaced on the server since) is not used, and the next settled focus reads it again; until then
     * the guess from the name stands. The report still lists old sheets ([reportText]).
     */
    fun sheet(key: String): Sheet? = synchronized(sheets) { sheets[key] }
        ?.takeIf { System.currentTimeMillis() - it.atMs < FRESH_MS && (it.tracks.isNotEmpty() || it.failure != null) }

    /**
     * Read [url]'s header after a short settle, unless it was read already. A newer request replaces an older
     * one that has not finished; [cancelPending] drops it.
     */
    fun request(
        context: Context,
        client: okhttp3.OkHttpClient,
        key: String,
        url: String,
        title: String?,
        userAgent: String?,
        headers: Map<String, String>,
    ) {
        val app = context.applicationContext
        appContext = app
        ensureLoaded(app)
        if (sheet(key)?.let { it.failure == null && it.tracks.isNotEmpty() } == true) return
        if (pendingKey == key && pending?.isActive == true) return
        if (!url.startsWith("http", ignoreCase = true)) return
        pending?.cancel()
        pendingKey = key
        pending = scope.launch {
            delay(SETTLE_MS)
            val sheet = read(app, client, key, url, title, userAgent, headers) ?: return@launch
            put(sheet)
            persist(app)
        }
    }

    /** Something is starting to play: no header read may hold a connection now. */
    fun cancelPending() {
        pending?.cancel()
        pending = null
        pendingKey = null
    }

    /** What happened with [key] when it played, for the report ("failed on ExoPlayer: …"). */
    fun note(key: String?, line: String) {
        if (key.isNullOrBlank()) return
        val app = appContext
        synchronized(sheets) {
            val s = sheets[key] ?: Sheet(key, null, System.currentTimeMillis(), null, 0, emptyList(), failure = "not read before playing")
            sheets[key] = s.copy(notes = (s.notes + line).takeLast(NOTES_MAX))
        }
        if (app != null) scope.launch { persist(app) }
    }

    // ---- reading ----

    private suspend fun read(
        context: Context,
        client: okhttp3.OkHttpClient,
        key: String,
        url: String,
        title: String?,
        userAgent: String?,
        headers: Map<String, String>,
    ): Sheet? {
        val http = OkHttpDataSource.Factory(client)
            .setUserAgent(StreamHeaders.userAgentOf(headers) ?: userAgent?.takeIf { it.isNotBlank() } ?: HttpClient.DEFAULT_USER_AGENT)
            .setDefaultRequestProperties(headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) })
        val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http))
        val retriever = MetadataRetriever.Builder(context, MediaItem.fromUri(url)).setMediaSourceFactory(sources).build()
        val started = System.currentTimeMillis()
        return try {
            withTimeout(PROBE_TIMEOUT_MS) {
                val groups = retriever.retrieveTrackGroups().await()
                val durationUs = runCatching { retriever.retrieveDurationUs().await() }.getOrDefault(C.TIME_UNSET)
                val formats = (0 until groups.length).flatMap { g -> val group = groups[g]; (0 until group.length).map { group.getFormat(it) } }
                Sheet(
                    key = key,
                    title = title,
                    atMs = started,
                    container = formats.firstNotNullOfOrNull { it.containerMimeType },
                    durationMs = if (durationUs == C.TIME_UNSET) 0 else durationUs / 1000,
                    tracks = formats.map(::trackOf),
                )
            }
        } catch (e: TimeoutCancellationException) {
            Sheet(key, title, started, null, 0, emptyList(), failure = "no answer in ${PROBE_TIMEOUT_MS / 1000} s")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cause = generateSequence<Throwable>(e) { it.cause }.last()
            Sheet(key, title, started, null, 0, emptyList(), failure = "${cause.javaClass.simpleName}: ${cause.message ?: ""}".trim().take(200))
        } finally {
            runCatching { retriever.close() }
        }
    }

    private fun trackOf(f: Format): Track {
        val mime = f.sampleMimeType
        val kind = when {
            MimeTypes.isVideo(mime) -> Kind.VIDEO
            MimeTypes.isAudio(mime) -> Kind.AUDIO
            MimeTypes.isText(mime) || mime == MimeTypes.APPLICATION_PGS || mime == MimeTypes.APPLICATION_VOBSUB ||
                mime == MimeTypes.APPLICATION_DVBSUBS || mime == MimeTypes.TEXT_SSA || mime == MimeTypes.APPLICATION_SUBRIP -> Kind.TEXT
            else -> Kind.OTHER
        }
        return Track(
            kind = kind,
            mime = mime,
            codecs = f.codecs,
            language = f.language,
            label = f.label,
            width = f.width.coerceAtLeast(0),
            height = f.height.coerceAtLeast(0),
            fps = f.frameRate.takeIf { it > 0 } ?: 0f,
            bitDepth = f.colorInfo?.lumaBitdepth?.takeIf { it > 0 } ?: 0,
            transfer = f.colorInfo?.colorTransfer ?: Format.NO_VALUE,
            channels = f.channelCount.coerceAtLeast(0),
            sampleRate = f.sampleRate.coerceAtLeast(0),
            bitrate = f.bitrate.coerceAtLeast(0),
        )
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener({
            try {
                cont.resume(get())
            } catch (e: java.util.concurrent.ExecutionException) {
                cont.resumeWithException(e.cause ?: e)
            } catch (e: Exception) {
                cont.resumeWithException(e)
            }
        }, MoreExecutors.directExecutor())
        cont.invokeOnCancellation { cancel(true) }
    }

    // ---- verdict ----

    /** The sheet set against this device: one line per part, plain English for the report. */
    fun verdict(sheet: Sheet, map: DeviceMediaMap.Snapshot): List<String> = buildList {
        if (sheet.failure != null && sheet.tracks.isEmpty()) {
            add("header: not read — ${sheet.failure}")
            return@buildList
        }
        sheet.video?.let { v -> add("video: ${describe(v)} → ${videoRoute(v, map)}") } ?: add("video: none")
        enginePick(sheet)?.let { (p, why) -> add("engine: ${if (p == tv.own.owntv.core.player.EngineHint.Pick.MPV) "mpv" else "ExoPlayer"} — $why") }
        sheet.audio.forEachIndexed { i, a -> add("sound ${i + 1}: ${describe(a)} → ${audioRoute(a, map)}") }
        if (sheet.text.isNotEmpty()) add("subtitles: " + sheet.text.joinToString(", ") { t -> listOfNotNull(subtitleName(t.mime), t.language).joinToString(" ") })
    }

    private fun describe(t: Track): String = when (t.kind) {
        Kind.VIDEO -> listOfNotNull(
            codecName(t.mime, t.codecs),
            t.dvProfile?.let { "DV profile $it" },
            "${t.width}×${t.height}".takeIf { t.width > 0 },
            "%.3f fps".format(java.util.Locale.US, t.fps).takeIf { t.fps > 0 },
            "${t.bitDepth}-bit".takeIf { t.bitDepth > 0 },
            when (t.transfer) { C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"; C.COLOR_TRANSFER_HLG -> "HLG"; else -> null },
        ).joinToString(" · ")
        else -> listOfNotNull(
            codecName(t.mime, t.codecs),
            "${t.channels} ch".takeIf { t.channels > 0 },
            t.language,
            t.label,
        ).joinToString(" · ")
    }

    /**
     * The hardware decoder of this device that takes [v] as it is — a Dolby Vision decoder for its profile, or for
     * profiles 7 / 8 the HEVC decoder for their HDR10 layer — or null.
     */
    private fun hardwareFor(v: Track, map: DeviceMediaMap.Snapshot): DeviceMediaMap.VideoDecoder? {
        val dv = v.dvProfile
        if (v.mime == MimeTypes.VIDEO_DOLBY_VISION || dv != null) {
            map.video.firstOrNull { it.format == DeviceMediaMap.VideoFormat.DOLBY_VISION && it.hardware && dv != null && dv in it.dvProfiles }
                ?.let { return it }
            return if (dv == 7 || dv == 8) fitting(DeviceMediaMap.VideoFormat.HEVC, v, map) else null
        }
        val format = DeviceMediaMap.VideoFormat.entries.firstOrNull { it.mime.equals(v.mime, true) } ?: return null
        return fitting(format, v, map)
    }

    private fun fitting(format: DeviceMediaMap.VideoFormat, v: Track, map: DeviceMediaMap.Snapshot): DeviceMediaMap.VideoDecoder? {
        val needs10 = v.bitDepth >= 10 || v.transfer == C.COLOR_TRANSFER_ST2084 || v.transfer == C.COLOR_TRANSFER_HLG
        return map.video.firstOrNull { d ->
            d.format == format && d.hardware && (v.width == 0 || (d.maxWidth >= v.width && d.maxHeight >= v.height)) &&
                (!needs10 || (format != DeviceMediaMap.VideoFormat.H264 && d.profiles.isEmpty()) ||
                    d.profiles.any { it.contains("10") || it.contains("HDR") || it.contains("Profile 2") })
        }
    }

    /**
     * glcn: no hardware decoder of this device takes the file's picture, and it is a format a software decoder
     * reads (H.264, HEVC, AV1, VP9, MPEG-2/4, VC-1) — so it can only play decoded in software. False whenever the
     * sheet is not sure (unread header, Dolby Vision profile 5, an unknown format): the usual route stays.
     */
    fun needsSoftwareVideo(sheet: Sheet, map: DeviceMediaMap.Snapshot): Boolean {
        if (sheet.failure != null) return false
        val v = sheet.video ?: return false
        if (v.mime == MimeTypes.VIDEO_DOLBY_VISION || v.dvProfile != null) return false
        if (DeviceMediaMap.VideoFormat.entries.none { it.mime.equals(v.mime, true) }) return false
        return hardwareFor(v, map) == null
    }

    /** glcn: the picture is HDR (PQ / HLG) or Dolby Vision — from the file itself; null when the sheet has no picture. */
    fun isHdr(sheet: Sheet): Boolean? {
        val v = sheet.video ?: return null
        return v.mime == MimeTypes.VIDEO_DOLBY_VISION || v.dvProfile != null ||
            v.transfer == C.COLOR_TRANSFER_ST2084 || v.transfer == C.COLOR_TRANSFER_HLG
    }

    /**
     * glcn: the engine this file suits, from what it really holds — the same policy as the guess from its name
     * ([tv.own.owntv.core.player.EngineHint]), on facts:
     *
     * - mpv when ExoPlayer's own readers could not open the file's header (an unrecognised or malformed
     *   container), or its picture is VC-1 or MPEG-4 Part 2 (Xvid / DivX), which ExoPlayer reads poorly, or it
     *   carries styled subtitles (ASS / SSA) mpv draws as made — never for Dolby Vision, which only ExoPlayer shows;
     * - ExoPlayer for Dolby Vision, 4K and HDR (the device's own video path);
     * - ExoPlayer for Atmos / TrueHD / DTS-HD sound when the receiver takes it undecoded (checked by the player);
     * - null — no opinion — otherwise, and whenever the header was not read for another reason (network, time).
     *
     * A picture no hardware decoder takes goes to mpv in software separately ([needsSoftwareVideo]).
     * The second value says why, for the report.
     */
    fun enginePick(sheet: Sheet): Pair<tv.own.owntv.core.player.EngineHint.Pick, String>? {
        val mpv = tv.own.owntv.core.player.EngineHint.Pick.MPV
        val exo = tv.own.owntv.core.player.EngineHint.Pick.EXO
        val exoForSound = tv.own.owntv.core.player.EngineHint.Pick.EXO_FOR_SOUND
        sheet.failure?.let { f ->
            return if (sheet.tracks.isEmpty() && (f.startsWith("UnrecognizedInputFormatException") || f.startsWith("ParserException"))) {
                mpv to "ExoPlayer's readers cannot open this file"
            } else null
        }
        val v = sheet.video
        val dolbyVision = v != null && (v.mime == MimeTypes.VIDEO_DOLBY_VISION || v.dvProfile != null)
        if (dolbyVision) return exo to "Dolby Vision"
        if (v?.mime == MimeTypes.VIDEO_VC1 || v?.mime == MimeTypes.VIDEO_MP4V) return mpv to "${codecName(v.mime, v.codecs)} picture"
        if (sheet.text.any { it.mime == MimeTypes.TEXT_SSA }) return mpv to "styled subtitles (ASS/SSA)"
        if (v != null && (v.width >= 3800 || v.height >= 2100)) return exo to "4K picture"
        if (isHdr(sheet) == true) return exo to "HDR picture"
        if (sheet.audio.any { it.mime == MimeTypes.AUDIO_TRUEHD || it.mime == MimeTypes.AUDIO_E_AC3_JOC || it.mime == MimeTypes.AUDIO_DTS_HD || it.mime == MimeTypes.AUDIO_DTS_X }) {
            return exoForSound to "lossless / Atmos sound"
        }
        return null
    }

    private fun videoRoute(v: Track, map: DeviceMediaMap.Snapshot): String {
        val hdrLine = when (v.transfer) {
            C.COLOR_TRANSFER_ST2084 -> if (map.screen?.hdr?.contains("HDR10") == true) "" else " (the screen reports no HDR10: tone-mapped)"
            C.COLOR_TRANSFER_HLG -> if (map.screen?.hdr?.contains("HLG") == true) "" else " (the screen reports no HLG)"
            else -> ""
        }
        val dv = v.dvProfile
        val hw = hardwareFor(v, map)
        if (v.mime == MimeTypes.VIDEO_DOLBY_VISION || dv != null) {
            val screenDv = map.screen?.hdr?.contains("Dolby Vision") == true
            return when {
                hw != null && hw.format == DeviceMediaMap.VideoFormat.DOLBY_VISION ->
                    "Dolby Vision decoder ${hw.name}${if (screenDv) "" else " (the screen reports no Dolby Vision)"}"
                hw != null -> "no decoder for DV profile $dv here: plays its HDR10 base layer on ${hw.name}"
                dv == 5 -> "no decoder for DV profile 5 here: it has no HDR10 layer, colours come out wrong unless converted"
                else -> "no Dolby Vision decoder for this profile"
            }
        }
        if (DeviceMediaMap.VideoFormat.entries.none { it.mime.equals(v.mime, true) }) {
            return "format not in the device's list (${v.mime ?: "unknown"}): software only"
        }
        val tenBit = if (v.bitDepth >= 10) {
            if (DeviceMediaMap.gpuTakes16Bit) ", drawn at ${v.bitDepth} bits" else ", turned into 8 bits to be drawn (the GPU has no 16-bit textures)"
        } else ""
        return if (hw != null) "hardware decoder ${hw.name}$hdrLine"
        else "no hardware decoder takes it: decoded in software by mpv from the start$tenBit$hdrLine"
    }

    private fun audioRoute(a: Track, map: DeviceMediaMap.Snapshot): String {
        val base = a.mime?.substringBefore(';')
        val coded = map.audio.firstOrNull { it.format.mime.substringBefore(';').equals(base, true) }
            ?: return "common format: decoded in the app, PCM ${pcm(a.channels, map)}"
        return when {
            coded.passthrough -> "passthrough: the TV / soundbar decodes it"
            coded.decodable -> "the HDMI chain does not take it: decoded in the app (${coded.deviceDecoder ?: "FFmpeg"}), PCM ${pcm(a.channels, map)}"
            else -> "no way here: neither the HDMI chain nor a decoder of this device or of ExoPlayer takes it (mpv decodes it)"
        }
    }

    private fun pcm(channels: Int, map: DeviceMediaMap.Snapshot): String =
        if (channels > map.pcmChannels) "$channels → ${map.pcmChannels} ch (downmixed: the HDMI chain takes no more)"
        else "${channels.coerceAtLeast(1)} ch"

    private fun codecName(mime: String?, codecs: String?): String = when (mime) {
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision (${codecs ?: "?"})"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.VIDEO_MP4V -> "MPEG-4 Part 2"
        MimeTypes.VIDEO_VC1 -> "VC-1"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "Dolby Digital"
        MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus"
        MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Atmos (DD+)"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
        MimeTypes.AUDIO_DTS_X -> "DTS:X"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_MPEG_L2 -> "MP2"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_RAW -> "PCM"
        else -> mime ?: "unknown"
    }

    private fun subtitleName(mime: String?): String = when (mime) {
        MimeTypes.APPLICATION_SUBRIP -> "SRT"
        MimeTypes.TEXT_SSA -> "ASS/SSA"
        MimeTypes.APPLICATION_PGS -> "PGS (image)"
        MimeTypes.APPLICATION_VOBSUB -> "VobSub (image)"
        MimeTypes.APPLICATION_DVBSUBS -> "DVB (image)"
        MimeTypes.TEXT_VTT -> "WebVTT"
        MimeTypes.APPLICATION_TX3G -> "tx3g"
        else -> mime ?: "?"
    }

    // ---- report ----

    /** The last sheets read, each against this device, with what happened when it played. */
    fun reportText(context: Context): String {
        ensureLoaded(context.applicationContext)
        val list = synchronized(sheets) { sheets.values.toList() }.sortedByDescending { it.atMs }.take(12)
        if (list.isEmpty()) return ""
        val map = DeviceMediaMap.snapshot(context)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        return buildString {
            appendLine("--- files read before playing (most recent) ---")
            list.forEach { s ->
                appendLine("[${stamp.format(java.util.Date(s.atMs))}] ${s.title ?: s.key}")
                s.container?.let { appendLine("  container: $it") }
                if (s.durationMs > 0) appendLine("  length: ${s.durationMs / 60_000} min")
                verdict(s, map).forEach { appendLine("  $it") }
                s.notes.forEach { appendLine("  played: $it") }
                appendLine()
            }
        }
    }

    // ---- storage ----

    private fun put(sheet: Sheet) = synchronized(sheets) {
        val old = sheets[sheet.key]
        sheets[sheet.key] = if (old != null) sheet.copy(notes = old.notes) else sheet
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val f = File(context.filesDir, FILE_NAME)
            if (!f.exists()) return
            val arr = JSONArray(f.readText())
            synchronized(sheets) {
                for (i in 0 until arr.length()) {
                    val s = fromJson(arr.getJSONObject(i))
                    if (s.key !in sheets) sheets[s.key] = s
                }
            }
        }
    }

    private fun persist(context: Context) {
        runCatching {
            val list = synchronized(sheets) { sheets.values.toList() }.sortedByDescending { it.atMs }.take(FILE_MAX)
            val arr = JSONArray()
            list.forEach { arr.put(toJson(it)) }
            File(context.filesDir, FILE_NAME).writeText(arr.toString())
        }
    }

    private fun toJson(s: Sheet) = JSONObject().apply {
        put("key", s.key); put("title", s.title); put("at", s.atMs); put("container", s.container)
        put("duration", s.durationMs); put("failure", s.failure)
        put("notes", JSONArray(s.notes))
        put("tracks", JSONArray().apply {
            s.tracks.forEach { t ->
                put(JSONObject().apply {
                    put("kind", t.kind.name); put("mime", t.mime); put("codecs", t.codecs); put("lang", t.language)
                    put("label", t.label); put("w", t.width); put("h", t.height); put("fps", t.fps.toDouble())
                    put("bits", t.bitDepth); put("transfer", t.transfer); put("ch", t.channels); put("rate", t.sampleRate)
                    put("bitrate", t.bitrate)
                })
            }
        })
    }

    private fun fromJson(o: JSONObject): Sheet {
        val tracks = o.optJSONArray("tracks")?.let { arr ->
            (0 until arr.length()).map { i ->
                val t = arr.getJSONObject(i)
                Track(
                    kind = runCatching { Kind.valueOf(t.optString("kind")) }.getOrDefault(Kind.OTHER),
                    mime = t.optString("mime").ifEmpty { null }, codecs = t.optString("codecs").ifEmpty { null },
                    language = t.optString("lang").ifEmpty { null }, label = t.optString("label").ifEmpty { null },
                    width = t.optInt("w"), height = t.optInt("h"), fps = t.optDouble("fps", 0.0).toFloat(),
                    bitDepth = t.optInt("bits"), transfer = t.optInt("transfer", Format.NO_VALUE),
                    channels = t.optInt("ch"), sampleRate = t.optInt("rate"), bitrate = t.optInt("bitrate"),
                )
            }
        }.orEmpty()
        val notes = o.optJSONArray("notes")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }.orEmpty()
        return Sheet(
            key = o.getString("key"), title = o.optString("title").ifEmpty { null }, atMs = o.optLong("at"),
            container = o.optString("container").ifEmpty { null }, durationMs = o.optLong("duration"),
            tracks = tracks, failure = o.optString("failure").ifEmpty { null }, notes = notes,
        )
    }
}
