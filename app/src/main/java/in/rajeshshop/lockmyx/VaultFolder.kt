package `in`.rajeshshop.lockmyx

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
 * v1.3 external vault folder (like LockMyPix): ALL vault data lives in ONE
 * user-chosen folder (SAF OpenDocumentTree, persistable permission), so
 * uninstalling/reinstalling the app does not lose the vault. Reinstall ->
 * choose the same folder -> PIN unlock.
 *
 * Flat layout inside the chosen folder (no subfolders: some SAF providers
 * fail createDirectory, and flat names cannot collide):
 *   lockmyx.json      manifest/key file: wrapped master-key records (real +
 *                     fake), settings, intruder public key. Useless without PIN.
 *   lockmyx.json.bak  previous manifest (crash safety)
 *   vault-meta.enc    encrypted metadata (items/albums/wrapped file keys)
 *   fake-meta.enc     decoy vault metadata
 *   b_<uuid>.enc      encrypted blob          t_<uuid>.enc   encrypted thumb
 *   fb_<uuid>.enc     fake blob               ft_<uuid>.enc  fake thumb
 *   intr_<ts>.enc     intruder selfie (hybrid-encrypted, see IntruderKeys)
 * Every name ends in .enc/.json so SAF providers never append an extension.
 *
 * Internal storage (filesDir + SharedPreferences) is now only a cache /
 * pre-v1.3 backup: after migration the internal copy is KEPT (never deleted
 * by migration) and flagged, so a failed folder can never lose data.
 * Never log the folder URI or file names — only counts/sizes.
 */
object VaultFolder {
    const val MANIFEST = "lockmyx.json"
    private const val MANIFEST_BAK = "lockmyx.json.bak"
    private const val PREF_URI = "folder_uri"
    private const val PREF_NAME = "folder_name"
    private const val PREF_MIGRATED = "migrated_internal"
    private const val PREF_INTERNAL_BACKUP = "internal_backup_kept"

    @Volatile var suppressSettingsSync = false
    @Volatile private var cachedUri: String? = null
    @Volatile private var index: MutableMap<String, DocumentFile>? = null
    @Volatile private var manifestCache: JSONObject? = null

    enum class FolderState { NO_FOLDER, PERMISSION_LOST, EMPTY, SKELETON, EXISTING_VAULT, CORRUPT }

    // ---------- chosen folder / permission ----------
    fun treeUri(ctx: Context): Uri? =
        Prefs(ctx).sp.getString(PREF_URI, null)?.let { Uri.parse(it) }

    fun folderName(ctx: Context): String? = Prefs(ctx).sp.getString(PREF_NAME, null)
    fun migratedFromInternal(ctx: Context): Boolean =
        Prefs(ctx).sp.getBoolean(PREF_MIGRATED, false)
    fun internalBackupKept(ctx: Context): Boolean =
        Prefs(ctx).sp.getBoolean(PREF_INTERNAL_BACKUP, false)

    fun takePermission(ctx: Context, uri: Uri) {
        ctx.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun hasPermission(ctx: Context, uri: Uri): Boolean = try {
        ctx.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    } catch (_: Throwable) { false }

    fun rootFor(ctx: Context, uri: Uri): DocumentFile? = try {
        DocumentFile.fromTreeUri(ctx, uri)?.takeIf {
            it.exists() && it.isDirectory && it.canRead() && it.canWrite()
        }
    } catch (t: Throwable) {
        AppLog.error("folder", "root check failed", t); null
    }

    fun root(ctx: Context): DocumentFile? {
        val uri = treeUri(ctx) ?: return null
        if (!hasPermission(ctx, uri)) return null
        return rootFor(ctx, uri)
    }

    fun adopt(ctx: Context, uri: Uri, name: String?) {
        Prefs(ctx).sp.edit().putString(PREF_URI, uri.toString())
            .putString(PREF_NAME, name ?: "LockMyX").apply()
        invalidate()
    }

    fun invalidate() { index = null; cachedUri = null; manifestCache = null }

    /** Inspect a candidate folder WITHOUT adopting it. */
    fun inspect(ctx: Context, uri: Uri): FolderState {
        val root = rootFor(ctx, uri) ?: return FolderState.PERMISSION_LOST
        val files = listRoot(root)
        val manifestFile = files[MANIFEST] ?: files[MANIFEST_BAK]
            ?: return FolderState.EMPTY
        val manifest = readManifestFrom(ctx, files) ?: return FolderState.CORRUPT
        val rec = manifest.optJSONObject("vault")
        return if (rec != null && rec.optString("wrapped").isNotEmpty())
            FolderState.EXISTING_VAULT else FolderState.SKELETON
    }

    /** State of the currently adopted folder. */
    fun currentState(ctx: Context): FolderState {
        val uri = treeUri(ctx) ?: return FolderState.NO_FOLDER
        if (!hasPermission(ctx, uri)) return FolderState.PERMISSION_LOST
        return inspect(ctx, uri)
    }

    // ---------- file index (listFiles is slow: cache it) ----------
    private fun listRoot(root: DocumentFile): MutableMap<String, DocumentFile> {
        val map = mutableMapOf<String, DocumentFile>()
        try {
            root.listFiles().forEach { f ->
                val n = f.name
                if (n != null && f.isFile) map[n] = f
            }
        } catch (t: Throwable) { AppLog.error("folder", "listFiles failed", t) }
        return map
    }

    @Synchronized
    fun refreshIndex(ctx: Context): MutableMap<String, DocumentFile> {
        val uri = treeUri(ctx)?.toString()
        val root = root(ctx) ?: throw IOException("Vault folder is not available. Choose the folder again.")
        val map = listRoot(root)
        index = map; cachedUri = uri
        return map
    }

    @Synchronized
    private fun index(ctx: Context): MutableMap<String, DocumentFile> {
        val uri = treeUri(ctx)?.toString()
        val cur = index
        if (cur != null && cachedUri == uri) return cur
        return refreshIndex(ctx)
    }

    fun find(ctx: Context, name: String): DocumentFile? = try {
        index(ctx)[name] ?: root(ctx)?.findFile(name)?.also {
            if (it.isFile) index(ctx)[name] = it
        }
    } catch (t: Throwable) { AppLog.error("folder", "find failed", t); null }

    fun listNames(ctx: Context, prefix: String): List<String> = try {
        index(ctx).keys.filter { it.startsWith(prefix) }
    } catch (_: Throwable) { emptyList() }

    fun exists(ctx: Context, name: String): Boolean = find(ctx, name) != null

    fun openInput(ctx: Context, name: String): InputStream? {
        val f = find(ctx, name) ?: return null
        return ctx.contentResolver.openInputStream(f.uri)
    }

    fun openInputOrThrow(ctx: Context, name: String): InputStream =
        openInput(ctx, name) ?: throw IOException("Vault file missing in folder: $name")

    /**
     * Open [name] for writing, truncating if it exists, creating it if not.
     * If the provider creates a different name (collision rename / appended
     * extension) that file is deleted and we fail loudly instead of silently
     * writing vault data under a name we will never find again.
     */
    fun openOutput(ctx: Context, name: String): OutputStream {
        val existing = find(ctx, name)
        if (existing != null) {
            return ctx.contentResolver.openOutputStream(existing.uri, "wt")
                ?: throw IOException("Could not open vault file for writing")
        }
        val root = root(ctx) ?: throw IOException("Vault folder is not available. Choose the folder again.")
        val mime = if (name.endsWith(".json")) "application/json" else "application/octet-stream"
        val created = root.createFile(mime, name)
            ?: throw IOException("Could not create file in vault folder")
        if (created.name != name) {
            try { created.delete() } catch (_: Throwable) { }
            throw IOException("Folder provider renamed the file; choose a different folder")
        }
        synchronized(this) { index(ctx)[name] = created }
        return ctx.contentResolver.openOutputStream(created.uri, "wt")
            ?: throw IOException("Could not open vault file for writing")
    }

    fun delete(ctx: Context, name: String): Boolean {
        val f = find(ctx, name) ?: return false
        val ok = try { f.delete() } catch (_: Throwable) { false }
        if (ok) synchronized(this) { index?.remove(name) }
        return ok
    }

    /** Overwrite with zeros (bounded memory), then delete. Best effort. */
    fun shred(ctx: Context, name: String) {
        try {
            val f = find(ctx, name) ?: return
            val len = try { f.length() } catch (_: Throwable) { 0L }
            if (len > 0) ctx.contentResolver.openOutputStream(f.uri, "wt")?.use { out ->
                val zeros = ByteArray(64 * 1024)
                var left = len
                while (left > 0) {
                    val n = minOf(left, zeros.size.toLong()).toInt()
                    out.write(zeros, 0, n); left -= n
                }
                out.flush()
            }
        } catch (_: Throwable) { }
        delete(ctx, name)
    }

    /**
     * Atomic-ish replace: write tmp, keep previous as <name>.bak for the
     * manifest/meta, delete target, rename tmp. If rename is unsupported,
     * copy tmp over the target and delete tmp. A crash in between leaves
     * the .bak, which readers fall back to.
     */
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
        // keep a .bak of the current manifest/meta before replacing it
        if (name == MANIFEST || name.endsWith("-meta.enc")) {
            try {
                openInput(ctx, name)?.use { input ->
                    openOutput(ctx, "$name.bak").use { out -> input.copyTo(out, 64 * 1024) }
                }
            } catch (t: Throwable) { AppLog.error("folder", "bak copy failed", t) }
        }
        val tmpFile = find(ctx, tmp) ?: throw IOException("Temporary vault file missing")
        delete(ctx, name)
        val renamed = try { tmpFile.renameTo(name) } catch (_: Throwable) { false }
        if (renamed && tmpFile.name == name) {
            synchronized(this) { index?.remove(tmp); index?.put(name, tmpFile) }
            return
        }
        // rename unsupported / refused: copy over, then remove tmp
        openInput(ctx, tmp)?.use { input ->
            openOutput(ctx, name).use { out -> input.copyTo(out, 64 * 1024); out.flush() }
        } ?: throw IOException("Temporary vault file unreadable")
        delete(ctx, tmp)
    }

    fun readBytes(ctx: Context, name: String): ByteArray? =
        openInput(ctx, name)?.use { it.readBytes() }

    /** Read with .bak fallback (manifest / meta crash safety). */
    fun readBytesWithBak(ctx: Context, name: String): ByteArray? =
        readBytes(ctx, name) ?: readBytes(ctx, "$name.bak")

    // ---------- manifest (key file + settings) ----------
    private fun readManifestFrom(ctx: Context, files: Map<String, DocumentFile>): JSONObject? {
        for (name in listOf(MANIFEST, MANIFEST_BAK)) {
            val f = files[name] ?: continue
            try {
                val text = ctx.contentResolver.openInputStream(f.uri)?.use {
                    String(it.readBytes(), Charsets.UTF_8)
                } ?: continue
                val json = JSONObject(text)
                if (json.optString("app") == "LockMyX") return json
            } catch (t: Throwable) { AppLog.error("folder", "manifest parse failed", t) }
        }
        return null
    }

    @Synchronized
    fun manifest(ctx: Context, forceReload: Boolean = false): JSONObject? {
        if (!forceReload) manifestCache?.let { return it }
        val root = root(ctx) ?: return null
        val parsed = readManifestFrom(ctx, listRoot(root))
        manifestCache = parsed
        return parsed
    }

    fun skeleton(): JSONObject = JSONObject().apply {
        put("app", "LockMyX"); put("version", 2)
        put("created", System.currentTimeMillis())
    }

    @Synchronized
    fun updateManifest(ctx: Context, mutate: (JSONObject) -> Unit): JSONObject {
        val current = manifest(ctx) ?: skeleton()
        // deep copy so a failed write does not poison the cache
        val next = JSONObject(current.toString())
        mutate(next)
        next.put("app", "LockMyX"); next.put("version", 2)
        writeBytesAtomic(ctx, MANIFEST, next.toString().toByteArray(Charsets.UTF_8))
        manifestCache = next
        return next
    }

    /** Wrapped master-key record for "vault" / "fake", or null. */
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

    // ---------- settings mirror (folder copy survives reinstall) ----------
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

    /** Called by Prefs setters; writes the settings mirror off-thread. */
    fun onSettingChanged(ctx: Context) {
        if (suppressSettingsSync) return
        if (treeUri(ctx) == null) return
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

    /** Copy [openSrc] to folder file [destName]; verify size + SHA-256 by
     *  reading the destination back. Skips the copy if already identical
     *  (resume after an interrupted migration). */
    fun copyVerified(ctx: Context, destName: String, openSrc: () -> InputStream) {
        val (srcHash, srcSize) = openSrc().use { sha256(it) }
        val existing = find(ctx, destName)
        if (existing != null && existing.length() == srcSize) {
            val (hash, size) = openInputOrThrow(ctx, destName).use { sha256(it) }
            if (hash == srcHash && size == srcSize) return
        }
        openSrc().use { input ->
            openOutput(ctx, destName).use { out -> input.copyTo(out, 64 * 1024); out.flush() }
        }
        val (hash, size) = openInputOrThrow(ctx, destName).use { sha256(it) }
        if (hash != srcHash || size != srcSize)
            throw IOException("Copy verification failed for a vault file (size/hash mismatch)")
    }

    // ---------- legacy internal vault / migration ----------
    fun legacyExists(ctx: Context): Boolean {
        val sp = Prefs(ctx).sp
        if (sp.contains("vault_wrapped") || sp.contains("fake_wrapped")) return true
        return File(ctx.filesDir, "vault/meta.enc").exists() ||
            File(ctx.filesDir, "fake/meta.enc").exists()
    }

    /** Internal files mapped to flat folder names. */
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

    data class MigrationResult(val ok: Boolean, val message: String,
                               val files: Int = 0, val bytes: Long = 0)

    /**
     * Migrate the pre-v1.3 internal vault into [uri] folder: copy + verify
     * (SHA-256 + size) every file, write the manifest LAST (commit point),
     * then adopt the folder. The internal copy is kept as a backup and is
     * never deleted here. On failure nothing is switched; partial copies in
     * the folder are inert (no manifest) and a retry resumes/skips verified
     * files. Must be called off the UI thread.
     */
    fun migrateInternalTo(ctx: Context, uri: Uri,
                          progress: (done: Int, total: Int) -> Unit): MigrationResult {
        val state = inspect(ctx, uri)
        if (state == FolderState.EXISTING_VAULT)
            return MigrationResult(false, "existing")
        if (state == FolderState.CORRUPT)
            return MigrationResult(false, "That folder has a damaged LockMyX file. Choose another folder.")
        if (state == FolderState.PERMISSION_LOST)
            return MigrationResult(false, "Folder permission was not given. Choose the folder again and tap Allow / Use this folder.")
        // Remember the pending folder first so a crash mid-migration resumes
        // on next launch (folder set + no manifest + internal vault = retry).
        val root = rootFor(ctx, uri)
        adopt(ctx, uri, root?.name)
        refreshIndex(ctx)
        val files = internalFiles(ctx)
        var bytes = 0L
        try {
            files.forEachIndexed { i, (destName, src) ->
                copyVerified(ctx, destName) { src.inputStream() }
                bytes += src.length()
                progress(i + 1, files.size)
            }
            // manifest last = commit point
            val sp = Prefs(ctx).sp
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
                m.put("migratedFromInternal", true)
            }
            // read the manifest back and check the key record survived
            val check = manifest(ctx, forceReload = true)
            if (sp.contains("vault_wrapped") &&
                check?.optJSONObject("vault")?.optString("wrapped") !=
                    sp.getString("vault_wrapped", null))
                throw IOException("Manifest verification failed")
            sp.edit().putBoolean(PREF_MIGRATED, true)
                .putBoolean(PREF_INTERNAL_BACKUP, true).apply()
            AppLog.log("folder", "migration ok files=${files.size} bytes=$bytes internal backup kept")
            return MigrationResult(true, "ok", files.size, bytes)
        } catch (t: Throwable) {
            AppLog.error("folder", "migration failed files=${files.size}", t)
            return MigrationResult(false,
                "Migration did not finish: ${t.message}. Your old vault inside the app is untouched. " +
                "Choose the same folder and try again.")
        }
    }

    /** Change folder: copy the whole current folder to a new empty folder,
     *  verify, manifest last, then switch. Old folder is kept untouched. */
    fun copyFolderTo(ctx: Context, destUri: Uri,
                     progress: (done: Int, total: Int) -> Unit): MigrationResult {
        val state = inspect(ctx, destUri)
        if (state == FolderState.EXISTING_VAULT)
            return MigrationResult(false, "That folder already has a LockMyX vault. Choose an empty folder.")
        if (state == FolderState.CORRUPT || state == FolderState.PERMISSION_LOST)
            return MigrationResult(false, "That folder cannot be used. Choose another folder and tap Allow / Use this folder.")
        val srcUri = treeUri(ctx) ?: return MigrationResult(false, "No current vault folder")
        if (destUri == srcUri) return MigrationResult(false, "That is already your vault folder.")
        val names = refreshIndex(ctx).keys.filter {
            it == MANIFEST || it.endsWith("-meta.enc") || it.startsWith("b_") ||
            it.startsWith("t_") || it.startsWith("fb_") || it.startsWith("ft_") ||
            it.startsWith("intr_")
        }.sortedBy { if (it == MANIFEST) 1 else 0 } // manifest last
        // Read all source streams via the OLD folder, write via a temporary
        // adoption of the new one, then switch for real only on success.
        val srcRoot = root(ctx) ?: return MigrationResult(false, "Current vault folder is not available")
        val srcFiles = listRoot(srcRoot)
        val oldName = folderName(ctx)
        adopt(ctx, destUri, rootFor(ctx, destUri)?.name)
        refreshIndex(ctx)
        var bytes = 0L
        try {
            names.forEachIndexed { i, name ->
                val src = srcFiles[name] ?: throw IOException("Vault file missing in current folder")
                copyVerified(ctx, name) {
                    ctx.contentResolver.openInputStream(src.uri)
                        ?: throw IOException("Could not read a vault file")
                }
                bytes += src.length()
                progress(i + 1, names.size)
            }
            manifest(ctx, forceReload = true)
                ?: throw IOException("Manifest verification failed")
            AppLog.log("folder", "folder change ok files=${names.size} bytes=$bytes old folder kept")
            return MigrationResult(true, "ok", names.size, bytes)
        } catch (t: Throwable) {
            // switch back to the old folder; partial copies stay inert there
            adopt(ctx, srcUri, oldName)
            try { refreshIndex(ctx); manifest(ctx, forceReload = true) } catch (_: Throwable) { }
            AppLog.error("folder", "folder change failed", t)
            return MigrationResult(false,
                "Folder change did not finish: ${t.message}. Your vault still uses the old folder.")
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
