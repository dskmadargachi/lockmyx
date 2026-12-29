package `in`.rajeshshop.lockmyx

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device log (Settings > Log). Never log PINs, keys, file names or URIs —
 * only event kinds, sizes and error classes/messages.
 */
object AppLog {
    private var file: File? = null
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private const val MAX_BYTES = 256 * 1024

    @Synchronized
    fun init(ctx: Context) {
        if (file == null) file = File(ctx.filesDir, "lockmyx.log")
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        val f = file ?: return
        try {
            val line = "${fmt.format(Date())} [$tag] $msg\n"
            f.appendText(line)
            if (f.length() > MAX_BYTES) {
                val tail = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText(tail.substringAfter('\n', tail))
            }
        } catch (_: Throwable) { }
    }

    fun error(tag: String, msg: String, t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        log(tag, "$msg :: ${t.javaClass.simpleName}: ${t.message}\n$sw")
    }

    @Synchronized
    fun read(): String = try {
        val f = file
        if (f == null || !f.exists() || f.length() == 0L) "Log is empty."
        else f.readText()
    } catch (e: Throwable) { "Could not read log: ${e.message}" }

    @Synchronized
    fun clear() {
        try { file?.writeText("") } catch (_: Throwable) { }
        log("log", "Log cleared")
    }
}

/** While a system picker (SAF/camera permission) is open, returning to the
 *  app must not trigger auto-lock — that used to kill file import. */
object PickerGuard {
    @Volatile var active: Boolean = false
        private set
    fun begin() { active = true }
    fun end() { active = false }
}
