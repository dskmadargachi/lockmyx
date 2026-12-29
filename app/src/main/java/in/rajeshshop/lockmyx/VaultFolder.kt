package `in`.rajeshshop.lockmyx

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * v1.4 automatic hidden vault folder (Rajesh's correction, like LockMyPix):
 * NO folder picker. All encrypted data + the wrapped key/password record
 * live in ONE hidden folder ".LockMyX" in the phone storage root, created
 * automatically. Uninstall/reinstall: grant all-files access once, the app
 * auto-detects .LockMyX and asks the old PIN.
 *
 * v1.5 subfolder layout (like .LOCKMYPIX): db/ (lockmyx.json key file +
 * meta), .encrypt/ (blobs), .encrypt_prev/ (thumbnails), .prev/ + .prev_hd/
 * (previews), .fencrypt/ + .fencrypt_prev/ (fake vault), intruder/,
 * backup/. Logical file names are unchanged; subDirFor() maps name->folder.
 * Flat v1.4 files are migrated copy+SHA-256-verify, then removed.
 *
 * Migration sources, in priority order, are copied + SHA-256/size verified
 * with the manifest LAST and never deleted: v1.4 fallback folder, v1.3 SAF
 * chosen folder, pre-v1.3 internal vault. A damaged .LockMyX manifest is
 * never overwritten.
 *
 * Fallback (only if the user declines all-files access): app-specific
 * external .LockMyX. It does NOT survive uninstall — the UI warns clearly.
 */
object VaultFolder {
    const val MANIFEST = "lockmyx.json"
    private const val MANIFEST_BAK = "lockmyx.json.bak"
    private const val PREF_SAF_URI = "folder_uri" // v1.3 source, kept as backup
    private const val PREF_MIGRATED = "hidden_migrated"
    private const val PREF_MODE = "vault_mode" // "root" | "fallback"

    @Volatile var suppressSettingsSync = false
    @Volatile private var manifestCache: JSONObject? = null
    @Volatile private var manifestDir: String? = null

    enum class FolderState { NO_FOLDER, PERMISSION_LOST, EMPTY, SKELETON, EXISTING_VAULT, CORRUPT }

    // ---------- locations / permission ----------
    fun hasAllFilesAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(ctx,
            Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    fun rootHiddenDir(): File =
        File(Environment.getExternalStorageDirectory(), ".LockMyX")

    fun fallbackDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, ".LockMyX")

    /** Live vault dir, or null. If .LockMyX exists in root but permission is
     *  missing, returns null instead of masking it with the fallback. */
    fun activeDir(ctx: Context): File? {
        val root = rootHiddenDir()
        if (hasAllFilesAccess(ctx)) return root.takeIf { it.isDirectory }
        if (root.isDirectory) return null
        return fallbackDir(ctx).takeIf { it.isDirectory }
    }

    fun usingFallback(ctx: Context): Boolean =
        activeDir(ctx)?.absolutePath == fallbackDir(ctx).absolutePath

    fun rootVaultInaccessible(ctx: Context): Boolean =
        !hasAllFilesAccess(ctx) && rootHiddenDir().isDirectory

    /** Compatibility for VaultStore: non-null once the vault dir exists. */
    fun treeUri(ctx: Context): Uri? = activeDir(ctx)?.let { Uri.fromFile(it) }

    fun folderName(ctx: Context): String =
        if (usingFallback(ctx)) ".LockMyX (app folder — uninstall deletes it)"
        else ".LockMyX"

    fun migratedFromInternal(ctx: Context): Boolean =
        Prefs(ctx).sp.getBoolean(PREF_MIGRATED, false)

    fun permissionIntent(ctx: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:" + ctx.packageName))
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + ctx.packageName))

    fun invalidate() { manifestCache = null; manifestDir = null }

    private fun inspectDir(dir: File): FolderState {
        val manifestFile = manifestFileIn(dir)
            ?: return FolderState.EMPTY
        val manifest = parseManifestFile(manifestFile)
            ?: parseManifestFile(File(dir, "db/$MANIFEST_BAK"))
            ?: parseManifestFile(File(dir, MANIFEST_BAK))
            ?: return FolderState.CORRUPT
        val rec = manifest.optJSONObject("vault")
        return if (rec != null && rec.optString("wrapped").isNotEmpty())
            FolderState.EXISTING_VAULT else FolderState.SKELETON
    }

    fun currentState(ctx: Context): FolderState {
        if (rootVaultInaccessible(ctx)) return FolderState.PERMISSION_LOST
        val dir = activeDir(ctx) ?: return FolderState.NO_FOLDER
        return inspectDir(dir)
    }

    // ---------- subfolder layout (v1.5, like .LOCKMYPIX) ----------
    val SUBFOLDERS = listOf(".encrypt", ".encrypt_prev", ".prev", ".prev_hd",
        "db", ".fencrypt", ".fencrypt_prev", "intruder", "backup")

    fun subDirFor(name: String): String = when {
        name.startsWith("fb_") -> ".fencrypt"
        name.startsWith("ft_") -> ".fencrypt_prev"
        name.startsWith("b_") -> ".encrypt"
        name.startsWith("t_") -> ".encrypt_prev"
        name.startsWith("intr_") -> "intruder"
        else -> "db" // manifest, *-meta.enc, .bak, tmp
    }

    fun ensureSubfolders(dir: File) {
        SUBFOLDERS.forEach { sub ->
            val d = File(dir, sub)
            try {
                if (!d.isDirectory) d.mkdirs()
                File(d, ".nomedia").takeIf { !it.exists() }?.createNewFile()
            } catch (_: Throwable) { }
        }
    }

    private fun manifestFileIn(dir: File): File? =
        File(dir, "db/$MANIFEST").takeIf { it.isFile }
            ?: File(dir, MANIFEST).takeIf { it.isFile }
            ?: File(dir, "db/$MANIFEST_BAK").takeIf { it.isFile }
            ?: File(dir, MANIFEST_BAK).takeIf { it.isFile }

    private fun dirOrThrow(ctx: Context): File = activeDir(ctx)
        ?: throw IOException("Vault folder .LockMyX is not available. " +
            "Allow all-files access for LockMyX.")

    /** Write target: always the subfolder. Read target: subfolder first,
     *  flat v1.4 file as fallback until migration moves it. */
    private fun safeFile(ctx: Context, name: String, forWrite: Boolean = false): File {
        require(!name.contains('/') && !name.contains('\\') && name != "..") {
            "Bad vault file name" }
        val dir = dirOrThrow(ctx)
        val sub = File(dir, subDirFor(name) + "/" + name)
        if (forWrite) return sub
        if (sub.isFile) return sub
        val flat = File(dir, name)
        return if (flat.isFile) flat else sub
    }

    fun listNames(ctx: Context, prefix: String): List<String> = try {
        val dir = dirOrThrow(ctx)
        val names = LinkedHashSet<String>()
        listOf(File(dir, subDirFor(prefix + "x")), dir).forEach { d ->
            d.listFiles()?.filter { it.isFile && it.name.startsWith(prefix) }
                ?.forEach { names += it.name }
        }
        names.toList()
    } catch (_: Throwable) { emptyList() }

    fun exists(ctx: Context, name: String): Boolean = try {
        safeFile(ctx, name).isFile
    } catch (_: Throwable) { false }

    fun openInput(ctx: Context, name: String): InputStream? = try {
        safeFile(ctx, name).takeIf { it.isFile }?.let { FileInputStream(it) }
    } catch (t: Throwable) { AppLog.error("folder", "openInput failed", t); null }

    fun openInputOrThrow(ctx: Context, name: String): InputStream =
        openInput(ctx, name) ?: throw IOException("Vault file missing in .LockMyX: $name")

    fun openOutput(ctx: Context, name: String): OutputStream {
        val f = safeFile(ctx, name, forWrite = true)
        f.parentFile?.mkdirs()
        return FileOutputStream(f, false)
    }

    fun delete(ctx: Context, name: String): Boolean = try {
        val dir = dirOrThrow(ctx)
        val a = File(dir, subDirFor(name) + "/" + name).delete()
        val b = File(dir, name).delete()
        a || b
    } catch (_: Throwable) { false }

    /** Overwrite with zeros (bounded memory), then delete. Best effort. */
    fun shred(ctx: Context, name: String) {
        try {
            val dir0 = dirOrThrow(ctx)
            listOf(File(dir0, subDirFor(name) + "/" + name), File(dir0, name))
                .filter { it.isFile }.forEach { f ->
            if (f.length() > 0) RandomAccessFile(f, "rw").use { raf ->
                val zeros = ByteArray(64 * 1024)
                var left = raf.length(); raf.seek(0)
                while (left > 0) {
                    val n = minOf(left, zeros.size.toLong()).toInt()
                    raf.write(zeros, 0, n); left -= n
                }
                raf.fd.sync()
            }
            }
        } catch (_: Throwable) { }
        delete(ctx, name)
    }

    fun writeBytesAtomic(ctx: Context, name: String, bytes: ByteArray) {
        val tmp = "$name.tmp-${System.nanoTime()}.enc"
        try {
            openOutput(ctx, tmp).use { it.write(bytes); it.flush() }
            replaceWithTmp(ctx, tmp, name)
        } catch (t: Throwable) {
            try { delete(ctx, tmp) } catch (_: Throwable) { }
            throw t
        }
    }

    fun replaceWithTmp(ctx: Context, tmp: String, name: String) {
        if (name == MANIFEST || name.endsWith("-meta.enc")) {
            try {
                openInput(ctx, name)?.use { input ->
                    openOutput(ctx, "$name.bak").use { out -> input.copyTo(out, 64 * 1024) }
                }
            } catch (t: Throwable) { AppLog.error("folder", "bak copy failed", t) }
        }
        val tmpFile = safeFile(ctx, tmp)
        if (!tmpFile.isFile) throw IOException("Temporary vault file missing")
        val dest = safeFile(ctx, name, forWrite = true)
        dest.parentFile?.mkdirs()
        if (dest.exists()) dest.delete()
        if (!tmpFile.renameTo(dest)) {
            FileInputStream(tmpFile).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024); out.flush() }
            }
            tmpFile.delete()
        }
    }

    fun readBytes(ctx: Context, name: String): ByteArray? =
        openInput(ctx, name)?.use { it.readBytes() }

    fun readBytesWithBak(ctx: Context, name: String): ByteArray? =
        readBytes(ctx, name) ?: readBytes(ctx, "$name.bak")

    // ---------- manifest (key file + settings) ----------
    private fun parseManifestFile(f: File): JSONObject? = try {
        if (!f.isFile) null else {
            val json = JSONObject(String(f.readBytes(), Charsets.UTF_8))
            if (json.optString("app") == "LockMyX") json else null
        }
    } catch (t: Throwable) { AppLog.error("folder", "manifest parse failed", t); null }

    @Synchronized
    fun manifest(ctx: Context, forceReload: Boolean = false): JSONObject? {
        val dir = activeDir(ctx) ?: return null
        if (!forceReload && manifestCache != null && manifestDir == dir.absolutePath)
            return manifestCache
        val parsed = parseManifestFile(File(dir, "db/$MANIFEST"))
            ?: parseManifestFile(File(dir, MANIFEST))
            ?: parseManifestFile(File(dir, "db/$MANIFEST_BAK"))
            ?: parseManifestFile(File(dir, MANIFEST_BAK))
        manifestCache = parsed; manifestDir = dir.absolutePath
        return parsed
    }

    fun skeleton(): JSONObject = JSONObject().apply {
        put("app", "LockMyX"); put("version", 3)
        put("created", System.currentTimeMillis())
    }

    @Synchronized
    fun updateManifest(ctx: Context, mutate: (JSONObject) -> Unit): JSONObject {
        val current = manifest(ctx) ?: skeleton()
        val next = JSONObject(current.toString())
        mutate(next)
        next.put("app", "LockMyX"); next.put("version", 3)
        writeBytesAtomic(ctx, MANIFEST, next.toString().toByteArray(Charsets.UTF_8))
        manifestCache = next; manifestDir = activeDir(ctx)?.absolutePath
        return next
    }

    fun record(ctx: Context, vaultName: String): JSONObject? {
        val rec = manifest(ctx)?.optJSONObject(vaultName) ?: return null
        return if (rec.optString("wrapped").isNotEmpty()) rec else null
    }

    fun saveRecord(ctx: Context, vaultName: String, saltB64: String,
                   wrappedB64: String, iter: Int, pinLen: Int) {
        updateManifest(ctx) { m ->
            m.put(vaultName, JSONObject().apply {
                put("salt", saltB64); put("wrapped", wrappedB64)
                put("iter", iter); put("pinlen", pinLen)
            })
        }
    }

    fun removeRecord(ctx: Context, vaultName: String) {
        updateManifest(ctx) { it.remove(vaultName) }
    }

    // ---------- settings mirror (survives reinstall in .LockMyX) ----------
    fun settingsJson(prefs: Prefs): JSONObject = JSONObject().apply {
        put("dark", prefs.darkMode); put("sysTheme", prefs.followSystemTheme)
        put("autoLock", prefs.autoLockSec); put("intruder", prefs.intruderOn)
        put("shred", prefs.shredOriginals); put("flipShake", prefs.flipShakeLock)
        put("sort", prefs.sortMode)
    }

    fun applySettings(ctx: Context) {
        val s = manifest(ctx)?.optJSONObject("settings") ?: return
        val prefs = Prefs(ctx)
        suppressSettingsSync = true
        try {
            if (s.has("dark")) prefs.darkMode = s.optBoolean("dark")
            if (s.has("sysTheme")) prefs.followSystemTheme = s.optBoolean("sysTheme", true)
            if (s.has("autoLock")) prefs.autoLockSec = s.optInt("autoLock")
            if (s.has("intruder")) prefs.intruderOn = s.optBoolean("intruder", true)
            if (s.has("shred")) prefs.shredOriginals = s.optBoolean("shred")
            if (s.has("flipShake")) prefs.flipShakeLock = s.optBoolean("flipShake")
            if (s.has("sort")) prefs.sortMode = s.optInt("sort")
        } finally { suppressSettingsSync = false }
    }

    fun onSettingChanged(ctx: Context) {
        if (suppressSettingsSync) return
        if (activeDir(ctx) == null) return
        Thread {
            try {
                if (manifest(ctx) != null)
                    updateManifest(ctx) { it.put("settings", settingsJson(Prefs(ctx))) }
            } catch (t: Throwable) { AppLog.error("folder", "settings sync failed", t) }
        }.start()
    }

    // ---------- hashing / verified copy ----------
    fun sha256(input: InputStream, sink: OutputStream? = null): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) { digest.update(buf, 0, n); sink?.write(buf, 0, n); total += n }
        }
        sink?.flush()
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    }

    /** Copy to active-dir [destName]; verify size + SHA-256 read-back.
     *  Skips if already identical (resume; also same-file safety). */
    fun copyVerified(ctx: Context, destName: String, openSrc: () -> InputStream) {
        val (srcHash, srcSize) = openSrc().use { sha256(it) }
        val dest = safeFile(ctx, destName, forWrite = true)
        dest.parentFile?.mkdirs()
        if (dest.isFile && dest.length() == srcSize) {
            val (hash, size) = FileInputStream(dest).use { sha256(it) }
            if (hash == srcHash && size == srcSize) return
        }
        openSrc().use { input ->
            FileOutputStream(dest, false).use { out ->
                input.copyTo(out, 64 * 1024); out.flush()
            }
        }
        val (hash, size) = FileInputStream(dest).use { sha256(it) }
        if (hash != srcHash || size != srcSize)
            throw IOException("Copy verification failed for a vault file (size/hash mismatch)")
    }

    // ---------- migration sources ----------
    fun legacyExists(ctx: Context): Boolean {
        val sp = Prefs(ctx).sp
        if (sp.contains("vault_wrapped") || sp.contains("fake_wrapped")) return true
        if (File(ctx.filesDir, "vault/meta.enc").exists() ||
            File(ctx.filesDir, "fake/meta.enc").exists()) return true
        if (safManifest(ctx) != null) return true
        val fb = fallbackDir(ctx)
        return fb.isDirectory && manifestFileIn(fb)?.let { parseManifestFile(it) } != null &&
            activeDir(ctx)?.absolutePath != fb.absolutePath
    }

    fun internalFiles(ctx: Context): List<Pair<String, File>> {
        val out = mutableListOf<Pair<String, File>>()
        fun addVault(dirName: String, metaName: String, blobPrefix: String, thumbPrefix: String) {
            val dir = File(ctx.filesDir, dirName)
            File(dir, "meta.enc").takeIf { it.isFile }?.let { out += metaName to it }
            File(dir, "blobs").listFiles()?.filter { it.isFile }?.forEach {
                out += "$blobPrefix${it.name}.enc" to it
            }
            File(dir, "thumbs").listFiles()?.filter { it.isFile }?.forEach {
                out += "$thumbPrefix${it.name}.enc" to it
            }
        }
        addVault("vault", "vault-meta.enc", "b_", "t_")
        addVault("fake", "fake-meta.enc", "fb_", "ft_")
        File(ctx.filesDir, "intruders").listFiles()?.filter { it.isFile }?.forEach {
            out += "intr_${it.name}" to it
        }
        return out
    }

    private fun relevant(name: String): Boolean =
        name == MANIFEST || name == MANIFEST_BAK || name.endsWith("-meta.enc") ||
        name.endsWith("-meta.enc.bak") || name.startsWith("b_") ||
        name.startsWith("t_") || name.startsWith("fb_") ||
        name.startsWith("ft_") || name.startsWith("intr_")

    private class Src(val name: String, val size: Long, val open: () -> InputStream)

    private fun safFiles(ctx: Context): List<Src> = try {
        val uri = Prefs(ctx).sp.getString(PREF_SAF_URI, null)?.let { Uri.parse(it) }
            ?: return emptyList()
        val root = DocumentFile.fromTreeUri(ctx, uri) ?: return emptyList()
        if (!root.exists() || !root.isDirectory) emptyList()
        else root.listFiles().filter { it.isFile && it.name != null && relevant(it.name!!) }
            .map { f -> Src(f.name!!, try { f.length() } catch (_: Throwable) { 0L }) {
                ctx.contentResolver.openInputStream(f.uri)
                    ?: throw IOException("Could not read a vault file from the old folder")
            } }
    } catch (t: Throwable) {
        AppLog.error("folder", "old SAF folder read failed", t); emptyList()
    }

    private fun safManifest(ctx: Context): JSONObject? = try {
        safFiles(ctx).firstOrNull { it.name == MANIFEST }?.open()?.use {
            val json = JSONObject(String(it.readBytes(), Charsets.UTF_8))
            if (json.optString("app") == "LockMyX") json else null
        }
    } catch (_: Throwable) { null }

    data class MigrationResult(val ok: Boolean, val message: String,
                               val files: Int = 0, val bytes: Long = 0)

    /** v1.5: move flat v1.4 files into subfolders, copy+SHA-256 verify,
     *  flat copy removed only after the subfolder copy verifies. A differing
     *  subfolder file wins (it is newer); the flat copy is kept and logged. */
    fun migrateFlatToSubfolders(ctx: Context, dir: File,
                                progress: (Int, Int) -> Unit = { _, _ -> }): Int {
        ensureSubfolders(dir)
        val flat = dir.listFiles()?.filter { it.isFile && relevant(it.name) }
            ?.sortedBy { if (it.name == MANIFEST) 1 else 0 } ?: return 0
        var moved = 0
        flat.forEachIndexed { i, f ->
            try {
                val dest = File(dir, subDirFor(f.name) + "/" + f.name)
                if (dest.absolutePath != f.absolutePath) {
                    val (srcHash, srcSize) = FileInputStream(f).use { sha256(it) }
                    var ok = false
                    if (dest.isFile && dest.length() == srcSize) {
                        val (h, sz) = FileInputStream(dest).use { sha256(it) }
                        ok = h == srcHash && sz == srcSize
                        if (!ok) AppLog.log("folder",
                            "flat/subfolder differ, keeping both: ${f.name}")
                    } else if (!dest.exists()) {
                        dest.parentFile?.mkdirs()
                        FileInputStream(f).use { input ->
                            FileOutputStream(dest).use { out ->
                                input.copyTo(out, 64 * 1024); out.flush() } }
                        val (h, sz) = FileInputStream(dest).use { sha256(it) }
                        ok = h == srcHash && sz == srcSize
                    }
                    if (ok) { f.delete(); moved++ }
                }
            } catch (t: Throwable) {
                AppLog.error("folder", "flat migrate failed ${f.name}", t)
            }
            progress(i + 1, flat.size)
        }
        if (moved > 0) { invalidate(); AppLog.log("folder",
            "flat->subfolder migration moved=$moved") }
        return moved
    }

    /**
     * Automatic setup: create .LockMyX (root with all-files access, else
     * fallback only when [allowFallback]), auto-detect an existing vault,
     * or migrate old vaults in copy+verify, manifest last, sources kept.
     * Must be called off the UI thread.
     */
    fun prepareAutomatic(ctx: Context, allowFallback: Boolean,
                         progress: (done: Int, total: Int) -> Unit): MigrationResult {
        val hasAccess = hasAllFilesAccess(ctx)
        if (!hasAccess && rootHiddenDir().isDirectory)
            return MigrationResult(false, "permission")
        if (!hasAccess && !allowFallback)
            return MigrationResult(false, "permission")
        val dest = if (hasAccess) rootHiddenDir() else fallbackDir(ctx)
        try {
            if (!dest.isDirectory && !dest.mkdirs() && !dest.isDirectory)
                return MigrationResult(false,
                    "Could not create .LockMyX folder. Allow all-files access and try again.")
            try { File(dest, ".nomedia").takeIf { !it.exists() }?.createNewFile() }
            catch (_: Throwable) { }
            ensureSubfolders(dest)
            Prefs(ctx).sp.edit()
                .putString(PREF_MODE, if (hasAccess) "root" else "fallback").apply()
            invalidate()
            when (inspectDir(dest)) {
                FolderState.EXISTING_VAULT -> {
                    migrateFlatToSubfolders(ctx, dest, progress)
                    manifest(ctx, forceReload = true); applySettings(ctx)
                    AppLog.log("folder", ".LockMyX existing vault auto-detected")
                    return MigrationResult(true, "existing")
                }
                FolderState.CORRUPT -> return MigrationResult(false,
                    "The .LockMyX folder has a damaged LockMyX file. Nothing was overwritten.")
                else -> { }
            }
            // Gather sources by priority; first name wins.
            val byName = LinkedHashMap<String, Src>()
            fun addAll(list: List<Src>) { list.forEach { byName.putIfAbsent(it.name, it) } }
            val fb = fallbackDir(ctx)
            if (dest.absolutePath != fb.absolutePath && fb.isDirectory) {
                val dirs = listOf(fb) + SUBFOLDERS.map { File(fb, it) }
                addAll(dirs.flatMap { d ->
                    d.listFiles()?.filter { it.isFile && relevant(it.name) }
                        ?.map { f -> Src(f.name, f.length()) { FileInputStream(f) } }
                        ?: emptyList() })
            }
            addAll(safFiles(ctx))
            addAll(internalFiles(ctx).map { (name, f) ->
                Src(name, f.length()) { FileInputStream(f) } })
            val sources = byName.values.toList()
            val manifestSrc = byName[MANIFEST]
            val sp = Prefs(ctx).sp
            val hasInternalRecord = sp.contains("vault_wrapped") ||
                sp.contains("fake_wrapped")
            var bytes = 0L
            if (sources.isEmpty() && !hasInternalRecord) {
                if (manifest(ctx) == null)
                    updateManifest(ctx) { it.put("settings", settingsJson(Prefs(ctx))) }
                AppLog.log("folder", ".LockMyX created fresh fallback=${!hasAccess}")
                return MigrationResult(true, "fresh")
            }
            val ordered = sources.sortedBy { if (it.name == MANIFEST) 1 else 0 }
            ordered.forEachIndexed { i, src ->
                copyVerified(ctx, src.name, src.open)
                bytes += src.size
                progress(i + 1, ordered.size)
            }
            if (manifestSrc == null) {
                // internal-only vault: build manifest from prefs, last.
                updateManifest(ctx) { m ->
                    listOf("vault", "fake").forEach { name ->
                        val wrapped = sp.getString("${name}_wrapped", null)
                        if (wrapped != null) m.put(name, JSONObject().apply {
                            put("salt", sp.getString("${name}_salt", ""))
                            put("wrapped", wrapped)
                            put("iter", sp.getInt("${name}_iter", Crypto.PBKDF2_ITERATIONS))
                            put("pinlen", sp.getInt("${name}_pinlen", 6))
                        })
                    }
                    m.put("settings", settingsJson(Prefs(ctx)))
                    m.put("migratedToHidden", true)
                }
            }
            val check = manifest(ctx, forceReload = true)
                ?: throw IOException("Manifest verification failed")
            if (manifestSrc != null) {
                val srcJson = manifestSrc.open().use {
                    JSONObject(String(it.readBytes(), Charsets.UTF_8)) }
                val srcWrapped = srcJson.optJSONObject("vault")?.optString("wrapped")
                if (!srcWrapped.isNullOrEmpty() &&
                    check.optJSONObject("vault")?.optString("wrapped") != srcWrapped)
                    throw IOException("Manifest verification failed")
            }
            migrateFlatToSubfolders(ctx, dest)
            sp.edit().putBoolean(PREF_MIGRATED, true).apply()
            applySettings(ctx)
            AppLog.log("folder",
                ".LockMyX migration ok files=${ordered.size} bytes=$bytes sources kept")
            return MigrationResult(true, "migrated", ordered.size, bytes)
        } catch (t: Throwable) {
            AppLog.error("folder", ".LockMyX prepare failed", t)
            return MigrationResult(false,
                "Moving the vault to .LockMyX did not finish: ${t.message}. " +
                "Your old vault is untouched; try again.")
        }
    }
}

/**
 * Intruder selfies must be encryptable while the vault is LOCKED (no master
 * key) yet survive uninstall. Solution: an RSA key pair whose public key
 * lives in the folder manifest and whose private key is wrapped by the real
 * master key in the manifest. Locked capture hybrid-encrypts with the public
 * key; viewing (vault unlocked) unwraps the private key with the master key.
 * Old keystore-encrypted selfies still read on the same install.
 */
object IntruderKeys {
    private fun oaep() = OAEPParameterSpec(
        "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

    fun hasPublicKey(ctx: Context): Boolean =
        VaultFolder.manifest(ctx)?.optJSONObject("intruder")
            ?.optString("pub")?.isNotEmpty() == true

    /** Generate the pair if missing. Needs the real master key. */
    @Synchronized
    fun ensure(ctx: Context, masterKey: ByteArray) {
        try {
            if (hasPublicKey(ctx)) return
            if (VaultFolder.manifest(ctx) == null) return
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                .generateKeyPair()
            val wrappedPriv = Crypto.encryptBytes(masterKey, pair.private.encoded)
            VaultFolder.updateManifest(ctx) { m ->
                m.put("intruder", JSONObject().apply {
                    put("pub", Crypto.b64(pair.public.encoded))
                    put("privWrapped", Crypto.b64(wrappedPriv))
                })
            }
            AppLog.log("intruder", "folder intruder key created")
        } catch (t: Throwable) { AppLog.error("intruder", "key create failed", t) }
    }

    /** Hybrid-encrypt a JPEG for the folder. Null if no public key yet. */
    fun encrypt(ctx: Context, jpeg: ByteArray): ByteArray? = try {
        val pubB64 = VaultFolder.manifest(ctx)?.optJSONObject("intruder")
            ?.optString("pub")?.takeIf { it.isNotEmpty() } ?: return null
        val pub = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(Crypto.unb64(pubB64)))
        val aesKey = Crypto.randomBytes(32)
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
            init(Cipher.ENCRYPT_MODE, pub, oaep())
        }.doFinal(aesKey)
        val ct = Crypto.encryptBytes(aesKey, jpeg)
        Crypto.wipe(aesKey)
        val out = ByteArray(4 + wrapped.size + ct.size)
        out[0] = (wrapped.size ushr 24).toByte(); out[1] = (wrapped.size ushr 16).toByte()
        out[2] = (wrapped.size ushr 8).toByte(); out[3] = wrapped.size.toByte()
        wrapped.copyInto(out, 4); ct.copyInto(out, 4 + wrapped.size)
        out
    } catch (t: Throwable) { AppLog.error("intruder", "encrypt failed", t); null }

    fun decrypt(ctx: Context, masterKey: ByteArray?, data: ByteArray): ByteArray? = try {
        if (masterKey == null || data.size < 5) null else {
            val wrappedLen = ((data[0].toInt() and 0xFF) shl 24) or
                ((data[1].toInt() and 0xFF) shl 16) or ((data[2].toInt() and 0xFF) shl 8) or
                (data[3].toInt() and 0xFF)
            val privWrapped = VaultFolder.manifest(ctx)?.optJSONObject("intruder")
                ?.optString("privWrapped")?.takeIf { it.isNotEmpty() }
            if (privWrapped == null || 4 + wrappedLen >= data.size) null else {
                val privBytes = Crypto.decryptBytes(masterKey, Crypto.unb64(privWrapped))
                val priv = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(privBytes))
                Crypto.wipe(privBytes)
                val aesKey = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
                    init(Cipher.DECRYPT_MODE, priv, oaep())
                }.doFinal(data.copyOfRange(4, 4 + wrappedLen))
                val jpeg = Crypto.decryptBytes(aesKey, data.copyOfRange(4 + wrappedLen, data.size))
                Crypto.wipe(aesKey)
                jpeg
            }
        }
    } catch (_: Exception) { null }
}

class CountingOutputStream(private val out: OutputStream) : OutputStream() {
    var count = 0L; private set
    override fun write(b: Int) { out.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    override fun flush() = out.flush()
    override fun close() = out.close()
}
