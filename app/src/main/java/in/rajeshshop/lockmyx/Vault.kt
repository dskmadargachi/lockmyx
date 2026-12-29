package `in`.rajeshshop.lockmyx

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class Kind { PHOTO, VIDEO, AUDIO, DOC, NOTE }

data class VaultItem(
    val id: String, var name: String, val mime: String, val kind: Kind,
    var albumId: String?, val size: Long, val created: Long,
    val wrappedKey: String, val hasThumb: Boolean, var durationMs: Long = 0
)

data class Album(val id: String, var name: String, var parentId: String?)

/** App-wide settings (non-secret). Secrets never live here — only wrapped keys. */
class Prefs(ctx: Context) {
    private val appCtx = ctx.applicationContext
    val sp: SharedPreferences = ctx.getSharedPreferences("lockmyx", Context.MODE_PRIVATE)
    // Settings also mirror into the vault-folder manifest (survives reinstall).
    private fun sync() = VaultFolder.onSettingChanged(appCtx)
    var darkMode: Boolean get() = sp.getBoolean("dark", false)
        set(v) { sp.edit().putBoolean("dark", v).apply(); sync() }
    var followSystemTheme: Boolean get() = sp.getBoolean("sysTheme", true)
        set(v) { sp.edit().putBoolean("sysTheme", v).apply(); sync() }
    var autoLockSec: Int get() = sp.getInt("autoLock", 0)
        set(v) { sp.edit().putInt("autoLock", v).apply(); sync() }
    var intruderOn: Boolean get() = sp.getBoolean("intruder", true)
        set(v) { sp.edit().putBoolean("intruder", v).apply(); sync() }
    var shredOriginals: Boolean get() = sp.getBoolean("shred", false)
        set(v) { sp.edit().putBoolean("shred", v).apply(); sync() }
    var flipShakeLock: Boolean get() = sp.getBoolean("flipShake", false)
        set(v) { sp.edit().putBoolean("flipShake", v).apply(); sync() }
    var sortMode: Int get() = sp.getInt("sort", 0)
        set(v) { sp.edit().putInt("sort", v).apply(); sync() }
    var failCount: Int get() = sp.getInt("fails", 0); set(v) = sp.edit().putInt("fails", v).apply()
    var lockoutUntil: Long get() = sp.getLong("lockoutUntil", 0); set(v) = sp.edit().putLong("lockoutUntil", v).apply()
}

/**
 * One vault (real or fake/decoy). Since v1.4 ALL data lives in the ONE automatic hidden .LockMyX
 * user-chosen external folder (see VaultFolder): wrapped master-key record
 * in lockmyx.json, encrypted meta, flat b_/t_ (fake: fb_/ft_) blobs/thumbs
 * via SAF streams — uninstall/reinstall keeps the vault, choose the same
 * folder and unlock with the PIN. Internal filesDir/SharedPreferences are
 * only a kept backup of the pre-v1.3 vault (and a fallback before a folder
 * is chosen); they are never the live copy once a folder is adopted.
 */
class VaultStore(val ctx: Context, val name: String) {
    val prefs = Prefs(ctx)
    private val sp get() = prefs.sp
    private val dir = File(ctx.filesDir, name) // legacy internal backup only
    private val metaName = if (name == "fake") "fake-meta.enc" else "vault-meta.enc"
    private val blobPrefix = if (name == "fake") "fb_" else "b_"
    private val thumbPrefix = if (name == "fake") "ft_" else "t_"
    fun blobName(id: String) = "$blobPrefix$id.enc"
    fun thumbName(id: String) = "$thumbPrefix$id.enc"
    private val useFolder get() = VaultFolder.activeDir(ctx) != null &&
        VaultFolder.manifest(ctx) != null

    var masterKey: ByteArray? = null; private set
    val items = mutableListOf<VaultItem>()
    val albums = mutableListOf<Album>()
    val isFake get() = name == "fake"
    val isSetup get() = VaultFolder.record(ctx, name) != null ||
        (VaultFolder.treeUri(ctx) == null && sp.contains("${name}_wrapped"))
    val isUnlocked get() = masterKey != null

    /** Create a brand-new vault protected by [pin] (folder already chosen). */
    fun setup(pin: String) {
        masterKey = Crypto.randomBytes(32)
        wrapMaster(pin)
        items.clear(); albums.clear(); saveMeta()
        if (!isFake) IntruderKeys.ensure(ctx, masterKey!!)
    }

    private fun wrapMaster(pin: String) {
        val salt = Crypto.randomBytes(16)
        val kek = Crypto.deriveKek(pin, salt)
        val wrapped = Crypto.encryptBytes(kek, masterKey!!)
        Crypto.wipe(kek)
        // Live copy: folder manifest. Mirror: internal prefs (kept backup).
        if (VaultFolder.activeDir(ctx) != null)
            VaultFolder.saveRecord(ctx, name, Crypto.b64(salt), Crypto.b64(wrapped),
                Crypto.PBKDF2_ITERATIONS, pin.length)
        sp.edit()
            .putString("${name}_salt", Crypto.b64(salt))
            .putString("${name}_wrapped", Crypto.b64(wrapped))
            .putInt("${name}_iter", Crypto.PBKDF2_ITERATIONS)
            .putInt("${name}_pinlen", pin.length)
            .apply()
    }

    fun pinLength(): Int = VaultFolder.record(ctx, name)?.optInt("pinlen", 6)
        ?: sp.getInt("${name}_pinlen", 6)

    /** Try to unlock with [pin]. Returns true on success. Key is erased on [lock]. */
    fun unlock(pin: String): Boolean {
        val rec = VaultFolder.record(ctx, name)
        val saltB64 = rec?.optString("salt")?.takeIf { it.isNotEmpty() }
            ?: sp.getString("${name}_salt", null) ?: return false
        val wrappedB64 = rec?.optString("wrapped")?.takeIf { it.isNotEmpty() }
            ?: sp.getString("${name}_wrapped", null) ?: return false
        val iter = rec?.optInt("iter", Crypto.PBKDF2_ITERATIONS)
            ?: sp.getInt("${name}_iter", Crypto.PBKDF2_ITERATIONS)
        val kek = Crypto.deriveKek(pin, Crypto.unb64(saltB64), iter)
        return try {
            masterKey = Crypto.decryptBytes(kek, Crypto.unb64(wrappedB64))
            loadMeta()
            if (!isFake) {
                val mk = masterKey!!.copyOf()
                Thread { IntruderKeys.ensure(ctx, mk); Crypto.wipe(mk) }.start()
            }
            true
        } catch (_: Exception) {
            masterKey = null; false
        } finally { Crypto.wipe(kek) }
    }

    fun changePin(newPin: String) { check(isUnlocked); wrapMaster(newPin) }

    fun lock() {
        Crypto.wipe(masterKey); masterKey = null
        items.clear(); albums.clear()
    }

    fun destroy() {
        lock()
        // folder copy (live) + internal backup copy both go
        try {
            VaultFolder.listNames(ctx, blobPrefix).forEach { VaultFolder.shred(ctx, it) }
            VaultFolder.listNames(ctx, thumbPrefix).forEach { VaultFolder.shred(ctx, it) }
            VaultFolder.shred(ctx, metaName); VaultFolder.shred(ctx, "$metaName.bak")
            if (VaultFolder.manifest(ctx) != null) VaultFolder.removeRecord(ctx, name)
        } catch (t: Throwable) { AppLog.error("vault", "destroy folder part failed", t) }
        dir.deleteRecursively()
        sp.edit().remove("${name}_salt").remove("${name}_wrapped")
            .remove("${name}_iter").remove("${name}_pinlen").apply()
    }

    // ---------- metadata (encrypted) ----------
    fun saveMeta() {
        val mk = masterKey ?: return
        val root = JSONObject()
        root.put("items", JSONArray().also { arr ->
            items.forEach { i -> arr.put(JSONObject().apply {
                put("id", i.id); put("name", i.name); put("mime", i.mime)
                put("kind", i.kind.name); put("album", i.albumId ?: JSONObject.NULL)
                put("size", i.size); put("created", i.created)
                put("key", i.wrappedKey); put("thumb", i.hasThumb); put("dur", i.durationMs)
            }) }
        })
        root.put("albums", JSONArray().also { arr ->
            albums.forEach { a -> arr.put(JSONObject().apply {
                put("id", a.id); put("name", a.name); put("parent", a.parentId ?: JSONObject.NULL)
            }) }
        })
        val bytes = Crypto.encryptBytes(mk, root.toString().toByteArray(Charsets.UTF_8))
        if (useFolder) VaultFolder.writeBytesAtomic(ctx, metaName, bytes)
        else {
            dir.mkdirs()
            val tmp = File(dir, "meta.tmp"); val metaFile = File(dir, "meta.enc")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(metaFile)) { tmp.copyTo(metaFile, overwrite = true); tmp.delete() }
        }
    }

    private fun loadMeta() {
        items.clear(); albums.clear()
        val enc = if (useFolder) VaultFolder.readBytesWithBak(ctx, metaName)
                  else File(dir, "meta.enc").takeIf { it.exists() }?.readBytes()
        if (enc == null || enc.isEmpty()) return
        val json = String(Crypto.decryptBytes(masterKey!!, enc), Charsets.UTF_8)
        val root = JSONObject(json)
        root.optJSONArray("items")?.let { arr ->
            for (n in 0 until arr.length()) { val o = arr.getJSONObject(n)
                items += VaultItem(o.getString("id"), o.getString("name"), o.getString("mime"),
                    Kind.valueOf(o.getString("kind")),
                    if (o.isNull("album")) null else o.getString("album"),
                    o.getLong("size"), o.getLong("created"), o.getString("key"),
                    o.optBoolean("thumb"), o.optLong("dur"))
            }
        }
        root.optJSONArray("albums")?.let { arr ->
            for (n in 0 until arr.length()) { val o = arr.getJSONObject(n)
                albums += Album(o.getString("id"), o.getString("name"),
                    if (o.isNull("parent")) null else o.getString("parent"))
            }
        }
    }

    // ---------- files ----------
    private fun fileKey(item: VaultItem): ByteArray =
        Crypto.decryptBytes(masterKey!!, Crypto.unb64(item.wrappedKey))


    fun kindOf(mime: String, fileName: String): Kind = when {
        mime.startsWith("image/") -> Kind.PHOTO
        mime.startsWith("video/") -> Kind.VIDEO
        mime.startsWith("audio/") -> Kind.AUDIO
        fileName.endsWith(".txt", true) || fileName.endsWith(".md", true) -> Kind.DOC
        else -> Kind.DOC
    }

    /** Import + encrypt a picked document. Documents are compressed first. */
    fun importUri(uri: Uri, albumId: String?): VaultItem? {
        check(masterKey != null) { "Vault is locked" }
        val cr = ctx.contentResolver
        // Keep read access if the picker offered it (SAF); harmless if not.
        try {
            cr.takePersistableUriPermission(uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) { }
        var displayName = "file"; var size = 0L
        try { cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) displayName = c.getString(ni) ?: displayName
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        } } catch (t: Throwable) { AppLog.error("import", "query failed", t) }
        val mime = cr.getType(uri) ?: "application/octet-stream"
        val kind = kindOf(mime, displayName)
        val thumb = makeThumb(uri, kind)
        var duration = 0L
        if (kind == Kind.VIDEO || kind == Kind.AUDIO) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(ctx, uri)
                duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
            } catch (t: Throwable) { AppLog.error("import", "duration probe failed", t) }
            finally { try { r.release() } catch (_: Throwable) { } }
        }
        val input = cr.openInputStream(uri)
            ?: throw java.io.IOException("Could not open the picked file")
        AppLog.log("import", "start kind=$kind mime=$mime size=$size")
        val item = importStream(input, displayName, mime, kind, albumId, thumb, duration)
        AppLog.log("import", "ok kind=$kind stored=${item.size}")
        return item
    }

    fun importStream(input: java.io.InputStream, displayName: String, mime: String,
                     kind: Kind, albumId: String?, thumbJpeg: ByteArray?,
                     durationMs: Long = 0): VaultItem {
        val mk = masterKey ?: throw IllegalStateException("Vault is locked")
        val id = UUID.randomUUID().toString()
        var fileKey: ByteArray? = null
        try {
            // Stream-encrypt straight into the vault folder (SAF stream,
            // bounded memory — a large video never loads whole into RAM).
            // Compress documents only; media is already compressed.
            val counting = CountingOutputStream(VaultFolder.openOutput(ctx, blobName(id)))
            fileKey = counting.use { out ->
                Crypto.encryptStream(input, out,
                    compress = kind == Kind.DOC || kind == Kind.NOTE)
            }
            var hasThumb = false
            if (thumbJpeg != null) {
                // thumbnail uses the same per-file key so one wrapped key covers both
                VaultFolder.openOutput(ctx, thumbName(id)).use { out ->
                    Crypto.encryptStreamWithKey(ByteArrayInputStream(thumbJpeg), out,
                        compress = false, fileKey)
                }
                hasThumb = true
            }
            val wrapped = Crypto.b64(Crypto.encryptBytes(mk, fileKey))
            val item = VaultItem(id, displayName, mime, kind, albumId, counting.count,
                System.currentTimeMillis(), wrapped, hasThumb, durationMs)
            synchronized(this) { items.add(0, item); saveMeta() }
            return item
        } catch (t: Throwable) {
            // never leave a half-encrypted blob behind
            try { VaultFolder.delete(ctx, blobName(id)) } catch (_: Throwable) { }
            try { VaultFolder.delete(ctx, thumbName(id)) } catch (_: Throwable) { }
            AppLog.error("import", "importStream failed kind=$kind", t)
            throw t
        } finally { Crypto.wipe(fileKey) }
    }

    private fun makeThumb(uri: Uri, kind: Kind): ByteArray? = try {
        val bmp: Bitmap? = when (kind) {
            Kind.PHOTO -> {
                // Two streaming passes (bounds, then sampled decode). The old
                // code read the WHOLE photo into memory with readBytes() —
                // a large camera photo OOM-crashed the app on import.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                var sample = 1
                while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 480) sample *= 2
                ctx.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null,
                        BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }
            Kind.VIDEO -> {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally { try { r.release() } catch (_: Throwable) { } }
            }
            else -> null
        }
        bmp?.let {
            val scaled = if (it.width > 480) Bitmap.createScaledBitmap(
                it, 480, (it.height * 480f / it.width).toInt().coerceAtLeast(1), true) else it
            ByteArrayOutputStream().also { o -> scaled.compress(Bitmap.CompressFormat.JPEG, 80, o) }.toByteArray()
        }
    } catch (t: Throwable) { AppLog.error("import", "thumbnail failed", t); null }

    fun thumbBytes(item: VaultItem): ByteArray? = try {
        if (!item.hasThumb) null
        else VaultFolder.openInput(ctx, thumbName(item.id))?.use { input ->
            ByteArrayOutputStream().also { Crypto.decryptStream(input, fileKey(item), it) }
                .toByteArray()
        }
    } catch (_: Exception) { null }

    /** Stream-decrypt from the vault folder (SAF stream, bounded memory). */
    fun decryptTo(item: VaultItem, out: java.io.OutputStream) =
        Crypto.decryptStream(VaultFolder.openInputOrThrow(ctx, blobName(item.id)),
            fileKey(item), out)

    fun decryptBytes(item: VaultItem): ByteArray =
        ByteArrayOutputStream().also { decryptTo(item, it) }.toByteArray()

    /** Decrypt to a private temp file for the mpv player. Caller deletes after use. */
    fun decryptToTemp(item: VaultItem): File {
        val tmpDir = File(ctx.cacheDir, "play").apply { mkdirs() }
        val ext = item.name.substringAfterLast('.', "bin")
        val f = File(tmpDir, "${item.id}.$ext")
        try {
            f.outputStream().use { decryptTo(item, it) }
        } catch (t: Throwable) {
            // never hand mpv a partial/unverified file (legacy v1 tag check is at EOF)
            try { f.delete() } catch (_: Throwable) { }
            AppLog.error("play", "decryptToTemp failed kind=${item.kind}", t)
            throw t
        }
        return f
    }

    fun deleteItem(item: VaultItem) {
        VaultFolder.shred(ctx, blobName(item.id))
        VaultFolder.shred(ctx, thumbName(item.id))
        items.remove(item); saveMeta()
    }

    fun addNote(title: String, text: String, albumId: String?): VaultItem =
        importStream(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
            title.ifBlank { "Note" }, "text/plain", Kind.NOTE, albumId, null)

    fun updateNote(item: VaultItem, text: String) {
        val key = fileKey(item)
        val tmp = "${blobName(item.id)}.tmp-${System.nanoTime()}.enc"
        try {
            VaultFolder.openOutput(ctx, tmp).use { out ->
                Crypto.encryptStreamWithKey(
                    ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
                    out, compress = true, key)
            }
            VaultFolder.replaceWithTmp(ctx, tmp, blobName(item.id))
        } catch (t: Throwable) {
            try { VaultFolder.delete(ctx, tmp) } catch (_: Throwable) { }
            throw t
        } finally { Crypto.wipe(key) }
        saveMeta()
    }

    // ---------- albums ----------
    fun addAlbum(name: String, parentId: String?): Album {
        val a = Album(UUID.randomUUID().toString(), name, parentId)
        albums += a; saveMeta(); return a
    }
    fun deleteAlbum(album: Album) {
        // items fall back to vault root; sub-albums are removed too
        val ids = mutableSetOf(album.id)
        var grew = true
        while (grew) { grew = false
            albums.forEach { if (it.parentId in ids && ids.add(it.id)) grew = true } }
        items.forEach { if (it.albumId in ids) it.albumId = null }
        albums.removeAll { it.id in ids }; saveMeta()
    }

    // ---------- encrypted backup / restore ----------
    /** Zip of the (already encrypted) vault + wrapped master record. PIN still required.
     *  Reads from the vault folder; entry names stay the old meta.enc/blobs/<id>
     *  layout so backups restore on old and new versions alike. */
    fun backupTo(out: java.io.OutputStream) {
        ZipOutputStream(out).use { zip ->
            val rec = VaultFolder.record(ctx, name)
            val record = JSONObject().apply {
                put("app", "LockMyX"); put("version", 1); put("vault", name)
                put("salt", rec?.optString("salt") ?: sp.getString("${name}_salt", ""))
                put("wrapped", rec?.optString("wrapped") ?: sp.getString("${name}_wrapped", ""))
                put("iter", rec?.optInt("iter", Crypto.PBKDF2_ITERATIONS)
                    ?: sp.getInt("${name}_iter", Crypto.PBKDF2_ITERATIONS))
                put("pinlen", pinLength())
            }
            zip.putNextEntry(ZipEntry("lockmyx-backup.json"))
            zip.write(record.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
            fun addEntry(entry: String, folderName: String) {
                VaultFolder.openInput(ctx, folderName)?.use { input ->
                    zip.putNextEntry(ZipEntry(entry))
                    input.copyTo(zip, 64 * 1024); zip.closeEntry()
                }
            }
            addEntry("meta.enc", metaName)
            VaultFolder.listNames(ctx, blobPrefix).forEach { fn ->
                addEntry("blobs/" + fn.removePrefix(blobPrefix).removeSuffix(".enc"), fn)
            }
            VaultFolder.listNames(ctx, thumbPrefix).forEach { fn ->
                addEntry("thumbs/" + fn.removePrefix(thumbPrefix).removeSuffix(".enc"), fn)
            }
        }
    }

    /** Restore a backup into this vault slot IN THE FOLDER. The zip is staged
     *  internally first, copied to the folder with size+SHA-256 verification,
     *  obsolete folder files removed, and the manifest key record switched
     *  LAST. Returns false if the file is not ours. */
    fun restoreFrom(input: java.io.InputStream): Boolean {
        lock()
        val staging = File(ctx.filesDir, "${name}_restore_tmp")
        staging.deleteRecursively(); staging.mkdirs()
        var record: JSONObject? = null
        try {
            ZipInputStream(input).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    if (e.name == "lockmyx-backup.json") {
                        record = JSONObject(String(zip.readBytes(), Charsets.UTF_8))
                    } else if (!e.isDirectory) {
                        val target = File(staging, e.name)
                        if (!target.canonicalPath.startsWith(staging.canonicalPath))
                            throw SecurityException("bad zip entry")
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zip.copyTo(it) }
                    }
                    zip.closeEntry(); e = zip.nextEntry
                }
            }
            val rec = record ?: return false
            if (rec.optString("app") != "LockMyX") return false
            // map staged files to flat folder names
            val mapped = mutableListOf<Pair<String, File>>()
            File(staging, "meta.enc").takeIf { it.isFile }?.let { mapped += metaName to it }
            File(staging, "blobs").listFiles()?.filter { it.isFile }?.forEach {
                mapped += blobName(it.name) to it
            }
            File(staging, "thumbs").listFiles()?.filter { it.isFile }?.forEach {
                mapped += thumbName(it.name) to it
            }
            mapped.forEach { (dest, src) ->
                VaultFolder.copyVerified(ctx, dest) { src.inputStream() }
            }
            // remove folder files of this vault that the backup does not have
            val keep = mapped.map { it.first }.toSet()
            (VaultFolder.listNames(ctx, blobPrefix) + VaultFolder.listNames(ctx, thumbPrefix))
                .filter { it !in keep }
                .forEach { VaultFolder.shred(ctx, it) }
            // key record last = commit point (folder manifest + internal mirror)
            VaultFolder.saveRecord(ctx, name, rec.getString("salt"),
                rec.getString("wrapped"),
                rec.optInt("iter", Crypto.PBKDF2_ITERATIONS), rec.optInt("pinlen", 6))
            sp.edit()
                .putString("${name}_salt", rec.getString("salt"))
                .putString("${name}_wrapped", rec.getString("wrapped"))
                .putInt("${name}_iter", rec.optInt("iter", Crypto.PBKDF2_ITERATIONS))
                .putInt("${name}_pinlen", rec.optInt("pinlen", 6))
                .apply()
            staging.deleteRecursively()
            AppLog.log("vault", "restore ok files=${mapped.size}")
            return true
        } catch (t: Throwable) {
            AppLog.error("vault", "restore failed", t)
            staging.deleteRecursively(); return false
        }
    }
}

/**
 * Intruder selfies. New ones hybrid-encrypt into the vault folder with the
 * manifest public key (taken while locked, survives reinstall — see
 * IntruderKeys). Old keystore-encrypted internal ones still list/read on the
 * same install and were copied to the folder as intr_<ts>.enc at migration.
 */
object Intruders {
    data class Entry(val name: String, val ts: Long, val inFolder: Boolean)

    private fun dir(ctx: Context) = File(ctx.filesDir, "intruders").apply { mkdirs() }

    fun save(ctx: Context, jpeg: ByteArray) {
        // SAF + RSA work off the camera callback thread
        Thread { saveNow(ctx, jpeg) }.start()
    }

    private fun saveNow(ctx: Context, jpeg: ByteArray) {
        val ts = System.currentTimeMillis()
        val encrypted = IntruderKeys.encrypt(ctx, jpeg)
        if (encrypted != null && VaultFolder.activeDir(ctx) != null) {
            VaultFolder.openOutput(ctx, "intr_$ts.enc").use { it.write(encrypted); it.flush() }
        } else {
            // no folder public key yet (before first real unlock): keystore fallback
            File(dir(ctx), "$ts.enc")
                .writeBytes(KeystoreKeys.encryptWithKey(KeystoreKeys.plainKey(), jpeg))
        }
    }

    fun list(ctx: Context): List<Entry> {
        val out = mutableListOf<Entry>()
        val seen = mutableSetOf<Long>()
        try {
            VaultFolder.listNames(ctx, "intr_").forEach { fn ->
                val ts = fn.removePrefix("intr_").removeSuffix(".enc").toLongOrNull()
                if (ts != null && seen.add(ts)) out += Entry(fn, ts, inFolder = true)
            }
        } catch (_: Throwable) { }
        dir(ctx).listFiles()?.forEach { f ->
            val ts = f.name.removeSuffix(".enc").toLongOrNull()
            if (ts != null && seen.add(ts)) out += Entry(f.name, ts, inFolder = false)
        }
        return out.sortedByDescending { it.ts }
    }

    /** [masterKey] is the unlocked real-vault key (folder selfies need it). */
    fun read(ctx: Context, entry: Entry, masterKey: ByteArray?): ByteArray? = try {
        if (entry.inFolder) {
            val data = VaultFolder.readBytes(ctx, entry.name)
            // hybrid format first; migrated old keystore files as fallback
            data?.let { IntruderKeys.decrypt(ctx, masterKey, it) }
                ?: data?.let {
                    try { KeystoreKeys.decryptWithKey(KeystoreKeys.plainKey(), it) }
                    catch (_: Exception) { null }
                }
        } else {
            val f = File(dir(ctx), entry.name)
            if (f.exists()) KeystoreKeys.decryptWithKey(KeystoreKeys.plainKey(), f.readBytes())
            else null
        }
    } catch (_: Exception) { null }

    fun clear(ctx: Context) {
        try {
            VaultFolder.listNames(ctx, "intr_").forEach { VaultFolder.shred(ctx, it) }
        } catch (_: Throwable) { }
        dir(ctx).listFiles()?.forEach { Crypto.shred(it) }
    }
}
