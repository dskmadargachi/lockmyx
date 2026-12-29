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
    val sp: SharedPreferences = ctx.getSharedPreferences("lockmyx", Context.MODE_PRIVATE)
    var darkMode: Boolean get() = sp.getBoolean("dark", false); set(v) = sp.edit().putBoolean("dark", v).apply()
    var followSystemTheme: Boolean get() = sp.getBoolean("sysTheme", true); set(v) = sp.edit().putBoolean("sysTheme", v).apply()
    var autoLockSec: Int get() = sp.getInt("autoLock", 0); set(v) = sp.edit().putInt("autoLock", v).apply()
    var intruderOn: Boolean get() = sp.getBoolean("intruder", true); set(v) = sp.edit().putBoolean("intruder", v).apply()
    var shredOriginals: Boolean get() = sp.getBoolean("shred", false); set(v) = sp.edit().putBoolean("shred", v).apply()
    var flipShakeLock: Boolean get() = sp.getBoolean("flipShake", false); set(v) = sp.edit().putBoolean("flipShake", v).apply()
    var sortMode: Int get() = sp.getInt("sort", 0); set(v) = sp.edit().putInt("sort", v).apply()
    var failCount: Int get() = sp.getInt("fails", 0); set(v) = sp.edit().putInt("fails", v).apply()
    var lockoutUntil: Long get() = sp.getLong("lockoutUntil", 0); set(v) = sp.edit().putLong("lockoutUntil", v).apply()
}

/**
 * One vault (real or fake/decoy). Layout under filesDir/<name>/:
 *   meta.enc      encrypted JSON metadata (items, albums, wrapped per-file keys)
 *   blobs/<id>    AES-256-GCM encrypted file, unique key + nonce
 *   thumbs/<id>   encrypted JPEG thumbnail
 * The wrapped master key + salt live in SharedPreferences (useless without the PIN).
 */
class VaultStore(val ctx: Context, val name: String) {
    val prefs = Prefs(ctx)
    private val sp get() = prefs.sp
    val dir = File(ctx.filesDir, name)
    private val blobDir = File(dir, "blobs")
    private val thumbDir = File(dir, "thumbs")
    private val metaFile = File(dir, "meta.enc")

    var masterKey: ByteArray? = null; private set
    val items = mutableListOf<VaultItem>()
    val albums = mutableListOf<Album>()
    val isFake get() = name == "fake"
    val isSetup get() = sp.contains("${name}_wrapped")
    val isUnlocked get() = masterKey != null

    /** Create a brand-new vault protected by [pin]. */
    fun setup(pin: String) {
        dir.mkdirs(); blobDir.mkdirs(); thumbDir.mkdirs()
        masterKey = Crypto.randomBytes(32)
        wrapMaster(pin)
        items.clear(); albums.clear(); saveMeta()
    }

    private fun wrapMaster(pin: String) {
        val salt = Crypto.randomBytes(16)
        val kek = Crypto.deriveKek(pin, salt)
        val wrapped = Crypto.encryptBytes(kek, masterKey!!)
        Crypto.wipe(kek)
        sp.edit()
            .putString("${name}_salt", Crypto.b64(salt))
            .putString("${name}_wrapped", Crypto.b64(wrapped))
            .putInt("${name}_iter", Crypto.PBKDF2_ITERATIONS)
            .putInt("${name}_pinlen", pin.length)
            .apply()
    }

    fun pinLength(): Int = sp.getInt("${name}_pinlen", 6)

    /** Try to unlock with [pin]. Returns true on success. Key is erased on [lock]. */
    fun unlock(pin: String): Boolean {
        val salt = Crypto.unb64(sp.getString("${name}_salt", null) ?: return false)
        val wrapped = Crypto.unb64(sp.getString("${name}_wrapped", null) ?: return false)
        val iter = sp.getInt("${name}_iter", Crypto.PBKDF2_ITERATIONS)
        val kek = Crypto.deriveKek(pin, salt, iter)
        return try {
            masterKey = Crypto.decryptBytes(kek, wrapped)
            loadMeta(); true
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
        dir.mkdirs()
        val tmp = File(dir, "meta.tmp")
        tmp.writeBytes(Crypto.encryptBytes(mk, root.toString().toByteArray(Charsets.UTF_8)))
        if (!tmp.renameTo(metaFile)) { tmp.copyTo(metaFile, overwrite = true); tmp.delete() }
    }

    private fun loadMeta() {
        items.clear(); albums.clear()
        if (!metaFile.exists()) return
        val json = String(Crypto.decryptBytes(masterKey!!, metaFile.readBytes()), Charsets.UTF_8)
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

    fun blobFile(item: VaultItem) = File(blobDir, item.id)
    fun thumbFile(item: VaultItem) = File(thumbDir, item.id)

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
        blobDir.mkdirs(); thumbDir.mkdirs()
        val blob = File(blobDir, id)
        val thumbFile = File(thumbDir, id)
        var fileKey: ByteArray? = null
        try {
            // compress documents only — media is already compressed
            fileKey = Crypto.encryptStream(input, blob,
                compress = kind == Kind.DOC || kind == Kind.NOTE)
            var hasThumb = false
            if (thumbJpeg != null) {
                // thumbnail uses the same per-file key so one wrapped key covers both
                encryptThumbWithKey(thumbJpeg, thumbFile, fileKey)
                hasThumb = true
            }
            val wrapped = Crypto.b64(Crypto.encryptBytes(mk, fileKey))
            val item = VaultItem(id, displayName, mime, kind, albumId, blob.length(),
                System.currentTimeMillis(), wrapped, hasThumb, durationMs)
            synchronized(this) { items.add(0, item); saveMeta() }
            return item
        } catch (t: Throwable) {
            // never leave a half-encrypted blob behind
            try { blob.delete() } catch (_: Throwable) { }
            try { thumbFile.delete() } catch (_: Throwable) { }
            AppLog.error("import", "importStream failed kind=$kind", t)
            throw t
        } finally { Crypto.wipe(fileKey) }
    }

    private fun encryptThumbWithKey(jpeg: ByteArray, out: File, key: ByteArray) {
        // same on-disk format as Crypto.encryptStream but with the item's key
        val nonce = Crypto.randomBytes(12)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, nonce))
        out.outputStream().use { it.write(0); it.write(nonce); it.write(cipher.doFinal(jpeg)) }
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
        else Crypto.decryptToBytes(thumbFile(item), fileKey(item))
    } catch (_: Exception) { null }

    fun decryptTo(item: VaultItem, out: java.io.OutputStream) =
        Crypto.decryptStream(blobFile(item), fileKey(item), out)

    fun decryptBytes(item: VaultItem): ByteArray =
        Crypto.decryptToBytes(blobFile(item), fileKey(item))

    /** Decrypt to a private temp file for the mpv player. Caller deletes after use. */
    fun decryptToTemp(item: VaultItem): File {
        val tmpDir = File(ctx.cacheDir, "play").apply { mkdirs() }
        val ext = item.name.substringAfterLast('.', "bin")
        val f = File(tmpDir, "${item.id}.$ext")
        f.outputStream().use { decryptTo(item, it) }
        return f
    }

    fun deleteItem(item: VaultItem) {
        Crypto.shred(blobFile(item)); Crypto.shred(thumbFile(item))
        items.remove(item); saveMeta()
    }

    fun addNote(title: String, text: String, albumId: String?): VaultItem =
        importStream(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
            title.ifBlank { "Note" }, "text/plain", Kind.NOTE, albumId, null)

    fun updateNote(item: VaultItem, text: String) {
        val key = fileKey(item)
        val nonce = Crypto.randomBytes(12)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, nonce))
        val gz = ByteArrayOutputStream().also { o ->
            java.util.zip.GZIPOutputStream(o).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        blobFile(item).outputStream().use { it.write(1); it.write(nonce); it.write(cipher.doFinal(gz)) }
        Crypto.wipe(key); saveMeta()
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
    /** Zip of the (already encrypted) vault + wrapped master record. PIN still required. */
    fun backupTo(out: java.io.OutputStream) {
        ZipOutputStream(out).use { zip ->
            val record = JSONObject().apply {
                put("app", "LockMyX"); put("version", 1); put("vault", name)
                put("salt", sp.getString("${name}_salt", ""))
                put("wrapped", sp.getString("${name}_wrapped", ""))
                put("iter", sp.getInt("${name}_iter", Crypto.PBKDF2_ITERATIONS))
                put("pinlen", pinLength())
            }
            zip.putNextEntry(ZipEntry("lockmyx-backup.json"))
            zip.write(record.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(dir).path))
                f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
        }
    }

    /** Restore a backup into this vault slot. Returns false if the file is not ours. */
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
            dir.deleteRecursively()
            staging.renameTo(dir)
            sp.edit()
                .putString("${name}_salt", rec.getString("salt"))
                .putString("${name}_wrapped", rec.getString("wrapped"))
                .putInt("${name}_iter", rec.optInt("iter", Crypto.PBKDF2_ITERATIONS))
                .putInt("${name}_pinlen", rec.optInt("pinlen", 6))
                .apply()
            return true
        } catch (_: Exception) {
            staging.deleteRecursively(); return false
        }
    }
}

/** Intruder selfies: encrypted with a Keystore key so they can be taken while locked. */
object Intruders {
    private fun dir(ctx: Context) = File(ctx.filesDir, "intruders").apply { mkdirs() }
    fun save(ctx: Context, jpeg: ByteArray) {
        val f = File(dir(ctx), "${System.currentTimeMillis()}.enc")
        f.writeBytes(KeystoreKeys.encryptWithKey(KeystoreKeys.plainKey(), jpeg))
    }
    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles()?.sortedByDescending { it.name } ?: emptyList()
    fun read(ctx: Context, f: File): ByteArray? = try {
        KeystoreKeys.decryptWithKey(KeystoreKeys.plainKey(), f.readBytes())
    } catch (_: Exception) { null }
    fun clear(ctx: Context) { dir(ctx).listFiles()?.forEach { Crypto.shred(it) } }
}
