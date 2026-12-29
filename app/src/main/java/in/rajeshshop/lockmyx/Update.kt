package `in`.rajeshshop.lockmyx

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Force update (Rajesh's order): check GitHub on app start; if a newer
 * versionCode has a SUCCESSFUL Actions build, show a non-dismissible
 * "Update required" popup with an Install button that downloads the APK
 * and opens the installer. Settings also has an "App update" row.
 *
 * The workflow publishes every build to the fixed v1.0 release tag, so the
 * release name cannot be compared. Instead: latest successful workflow run
 * on main -> its head SHA -> app/build.gradle.kts at that SHA -> versionCode.
 * That guarantees the downloadable APK really is that version (no popup
 * offering the old APK while a build is still running).
 */
object Updater {
    private const val REPO = "dskmadargachi/lockmyx"
    const val APK_URL =
        "https://github.com/$REPO/releases/download/v1.0/LockMyX-v1.0.apk"

    data class Info(val versionCode: Int, val versionName: String)

    fun installed(ctx: Context): Info = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
                   else @Suppress("DEPRECATION") pi.versionCode
        Info(code, pi.versionName ?: "")
    } catch (_: Throwable) { Info(0, "") }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "LockMyX-Android")
        try {
            if (c.responseCode !in 200..299)
                throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    /** Newer built version, or null if up to date / check failed. IO thread. */
    fun check(ctx: Context): Info? = try {
        val runs = JSONObject(get(
            "https://api.github.com/repos/$REPO/actions/workflows/" +
            "build-apk.yml/runs?status=success&branch=main&per_page=1"))
        val run = runs.optJSONArray("workflow_runs")?.optJSONObject(0)
        val sha = run?.optString("head_sha").orEmpty()
        if (sha.isEmpty()) null else {
            val gradle = get("https://raw.githubusercontent.com/$REPO/$sha/" +
                "app/build.gradle.kts")
            val code = Regex("""versionCode\s*=\s*(\d+)""")
                .find(gradle)?.groupValues?.get(1)?.toIntOrNull()
            val name = Regex("""versionName\s*=\s*"([^"]+)"""")
                .find(gradle)?.groupValues?.get(1) ?: ""
            val cur = installed(ctx)
            AppLog.log("update", "installed=${cur.versionCode} built=$code ($name)")
            if (code != null && code > cur.versionCode) Info(code, name) else null
        }
    } catch (t: Throwable) {
        AppLog.error("update", "check failed", t); null
    }

    /** Download APK to cache with progress 0..100 (-1 unknown). IO thread. */
    fun download(ctx: Context, progress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        val out = File(dir, "LockMyX-update.apk")
        val c = URL(APK_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000
        c.setRequestProperty("User-Agent", "LockMyX-Android")
        try {
            if (c.responseCode !in 200..299)
                throw java.io.IOException("Download failed: HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                out.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        sink.write(buf, 0, n); done += n
                        progress(if (total > 0) (done * 100 / total).toInt() else -1)
                    }
                    sink.flush()
                }
            }
        } finally { c.disconnect() }
        if (out.length() < 1_000_000) throw java.io.IOException("Downloaded file is too small")
        return out
    }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(ctx: Context): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:" + ctx.packageName))

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx,
            "in.rajeshshop.lockmyx.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                     Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

/** Non-dismissible force-update popup. [info] null = hidden. */
@Composable
fun ForceUpdateDialog(info: Updater.Info?) {
    if (info == null) return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(-1) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { /* force update: cannot dismiss */ },
        title = { Text("Update required", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("LockMyX v${info.versionName} is available. " +
                     "Please install the update to continue. " +
                     "Your vault and PIN stay safe.")
                if (downloading) {
                    if (percent in 0..100) {
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            color = Brand.Orange,
                            modifier = Modifier.fillMaxWidth())
                        Text("Downloading… $percent%", fontSize = 13.sp)
                    } else {
                        LinearProgressIndicator(color = Brand.Orange,
                            modifier = Modifier.fillMaxWidth())
                        Text("Downloading…", fontSize = 13.sp)
                    }
                }
                if (error != null) Text(error!!,
                    color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
        },
        confirmButton = {
            Button(enabled = !downloading, onClick = {
                if (!Updater.canInstall(ctx)) {
                    error = "Allow LockMyX to install apps, then tap Install again."
                    PickerGuard.begin()
                    try { ctx.startActivity(Updater.installPermissionIntent(ctx)) }
                    catch (t: Throwable) { PickerGuard.end(); error = t.message }
                } else {
                    downloading = true; error = null; percent = -1
                    scope.launch {
                        try {
                            val apk = withContext(Dispatchers.IO) {
                                Updater.download(ctx) { p ->
                                    scope.launch(Dispatchers.Main) { percent = p }
                                }
                            }
                            PickerGuard.begin()
                            Updater.install(ctx, apk)
                        } catch (t: Throwable) {
                            AppLog.error("update", "download/install failed", t)
                            error = "Update failed: ${t.message}. Tap Install to retry."
                        }
                        downloading = false
                    }
                }
            }, colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange)) {
                Text(if (downloading) "Downloading…" else "Install update",
                    color = Color.White, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { /* no Later button: force update */ })
}
