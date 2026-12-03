package tv.own.owntv.player

import android.content.Context

/**
 * glcn: standard-definition live channels (576 lines or fewer) get mpv's own picture chain instead of the direct
 * decoder-to-surface path: the copy path (hardware decode, frames drawn by the GPU), so mpv can deinterlace them to
 * 50 pictures a second, smooth the banding of a starved bitrate, and scale them with RAVU-Lite (a trained upscaler
 * that runs as a GPU shader) rather than the plain scaler.
 *
 * A channel is known as SD by its name ("… SD") or because it was seen at that size before; what it was seen at is
 * remembered by channel name — a live URL carries tokens that change, a name does not. Nothing to switch on: it only
 * ever applies to pictures this small, where the GPU has room to spare.
 */
object SdPicture {
    /** Height at or under which a picture is standard definition (PAL 576, NTSC 480). */
    const val MAX_HEIGHT = 576

    private const val PREFS = "glcn_sd_picture"
    private const val KEY = "channels"
    private const val KEEP = 400
    private const val SHADER_ASSET = "shaders/ravu-lite-r3.hook"

    private val names = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    @Volatile private var app: Context? = null
    @Volatile private var shaderFile: String? = null

    private val SD_WORD = Regex("""(^|[^A-Za-z0-9])SD([^A-Za-z0-9]|$)""")

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY, emptySet())?.let { names.addAll(it) }
        }
    }

    private fun key(name: String?) = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** The channel's name says SD ("DAZN Baloncesto SD (ES)"); "HD"/"FHD"/"UHD" never match. */
    fun nameSaysSd(name: String?): Boolean = name != null && SD_WORD.containsMatchIn(name)

    fun isKnown(name: String?): Boolean = key(name)?.let { it in names } == true

    /** Whether this channel gets the SD picture chain. */
    fun applies(name: String?): Boolean = nameSaysSd(name) || isKnown(name)

    /** A live channel was seen at [height]: remember it when it is SD, forget it when it is not any more. */
    fun seen(name: String?, height: Int) {
        val k = key(name) ?: return
        val changed = if (height in 1..MAX_HEIGHT) names.add(k) else if (height > MAX_HEIGHT) names.remove(k) else false
        if (!changed) return
        val lines = height
        LiveDiagnosticsLog.event(if (height <= MAX_HEIGHT) "SD picture: learned '$name' ($lines lines)" else "SD picture: '$name' is HD now ($lines lines)")
        synchronized(names) { while (names.size > KEEP) names.remove(names.first()) }
        val copy = synchronized(names) { names.toSet() }
        runCatching { app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putStringSet(KEY, copy)?.apply() }
    }

    /** The upscaler shader as a file mpv can read (copied out of the APK once); null if that failed. */
    fun shaderPath(): String? {
        shaderFile?.let { return it }
        val ctx = app ?: return null
        return runCatching {
            val out = java.io.File(ctx.filesDir, SHADER_ASSET)
            if (!out.exists()) {
                out.parentFile?.mkdirs()
                ctx.assets.open(SHADER_ASSET).use { input -> out.outputStream().use { input.copyTo(it) } }
            }
            out.absolutePath
        }.getOrNull()?.also { shaderFile = it }
    }
}
