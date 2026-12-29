plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
}

println("::add-matcher::problem-matcher.json")
// Surface the real failure as a GitHub annotation (logs need auth to read).
gradle.buildFinished {
    val f = failure
    if (f != null) {
        var e: Throwable? = f
        val sb = StringBuilder()
        while (e != null) {
            sb.append(e.javaClass.name).append(": ").append(e.message).append(" | ")
            e = e.cause
        }
        println("::error::BUILDFAIL " + sb.toString().replace("\n", " ").take(3000))
    }
}
