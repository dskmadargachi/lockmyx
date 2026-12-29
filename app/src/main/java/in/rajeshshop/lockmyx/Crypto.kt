package `in`.rajeshshop.lockmyx

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * LockMyX crypto core.
 * - Every file gets its own random AES-256 key.
 * - The per-file key is wrapped by a random master key (stored in encrypted metadata).
 * - The master key is wrapped by a key derived from the user's PIN (any length)
 *   with PBKDF2-HMAC-SHA256 at high iterations. PIN only — any number of digits.
 * - Documents are GZIP-compressed before encryption; media is not (already compressed).
 *
 * On-disk blob format v2 (chunked, bounded memory — v1.2+):
 *   [2][compressed flag][chunk size BE32][8-byte nonce prefix]
 *   then chunks, each: [final flag][ciphertext length BE32][AES-256-GCM ct+tag]
 *   Chunk i nonce = prefix || BE32(i); AAD = header || BE64(i) || final flag.
 *   Each chunk is at most 1 MiB of plaintext, so a 247 MB video encrypts and
 *   decrypts in ~1 MiB of RAM. (Format v1 used one GCM operation for the whole
 *   file; Android's Conscrypt AEAD buffers the entire plaintext, which OOM'd
 *   on videos over ~130 MB — Rajesh's log, 2026-12-29.)
 *
 * Legacy format v1 (read-only, files imported by v1.0/v1.1):
 *   [compressed flag 0/1][12-byte nonce][single GCM ciphertext+tag]
 *   Decrypted with a streaming AES-CTR + GHASH verifier so even a large v1
 *   blob never needs whole-file memory; the tag is checked at EOF and any
 *   mismatch throws (callers must discard partial output — decryptToTemp and
 *   export/share do).
 */
object Crypto {
    private val random = SecureRandom()
    const val PBKDF2_ITERATIONS = 600_000
    private const val GCM_TAG_BITS = 128
    private const val NONCE_BYTES = 12
    private const val FORMAT_V2 = 2
    private const val CHUNK_BYTES = 1024 * 1024
    private const val HEADER_BYTES = 14 // version+flag+chunkSize+prefix

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
    fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

    /** Derive a 256-bit key-encryption key from a credential. */
    fun deriveKek(credential: String, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): ByteArray {
        val spec = PBEKeySpec(credential.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray): Cipher {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        return c
    }

    /** Encrypt small payload. Returns nonce || ciphertext. */
    fun encryptBytes(key: ByteArray, plain: ByteArray): ByteArray {
        val nonce = randomBytes(NONCE_BYTES)
        return nonce + gcm(Cipher.ENCRYPT_MODE, key, nonce).doFinal(plain)
    }

    /** Decrypt nonce || ciphertext. Throws on wrong key / tampering. */
    fun decryptBytes(key: ByteArray, data: ByteArray): ByteArray {
        val nonce = data.copyOfRange(0, NONCE_BYTES)
        return gcm(Cipher.DECRYPT_MODE, key, nonce)
            .doFinal(data.copyOfRange(NONCE_BYTES, data.size))
    }

    /**
     * Stream-encrypt [input] into [outFile] (format v2, chunked) with a fresh
     * per-file key. Returns the per-file key (caller wraps it with the master key).
     * Memory use is bounded by one chunk regardless of file size.
     */
    fun encryptStream(input: InputStream, outFile: File, compress: Boolean): ByteArray {
        outFile.parentFile?.mkdirs()
        return BufferedOutputStream(outFile.outputStream(), 64 * 1024).use { out ->
            encryptStream(input, out, compress)
        }
    }

    /** Stream-encrypt into any [OutputStream] (e.g. a SAF vault-folder file).
     *  Bounded memory. Caller owns/closes [out]. Returns the per-file key. */
    fun encryptStream(input: InputStream, out: OutputStream, compress: Boolean): ByteArray {
        val fileKey = randomBytes(32)
        encryptStreamWithKey(input, out, compress, fileKey)
        return fileKey
    }

    /** Same as [encryptStream] but with a caller-supplied key (thumbnails, notes). */
    fun encryptStreamWithKey(input: InputStream, outFile: File, compress: Boolean, fileKey: ByteArray) {
        outFile.parentFile?.mkdirs()
        BufferedOutputStream(outFile.outputStream(), 64 * 1024).use { out ->
            encryptStreamWithKey(input, out, compress, fileKey)
        }
    }

    /** Stream-encrypt with a caller-supplied key into any [OutputStream]. */
    fun encryptStreamWithKey(input: InputStream, out: OutputStream, compress: Boolean, fileKey: ByteArray) {
        val prefix = randomBytes(8)
        val header = ByteArray(HEADER_BYTES)
        header[0] = FORMAT_V2.toByte()
        header[1] = if (compress) 1 else 0
        putBe32(header, 2, CHUNK_BYTES)
        prefix.copyInto(header, 6)
        val raw = if (out is BufferedOutputStream) out else BufferedOutputStream(out, 64 * 1024)
        raw.write(header)
        val chunkOut = ChunkEncryptOutputStream(raw, fileKey, header, prefix)
        val sink: OutputStream = if (compress) GZIPOutputStream(chunkOut, 64 * 1024) else chunkOut
        input.use { it.copyTo(sink, 64 * 1024) }
        if (sink is GZIPOutputStream) sink.finish()
        sink.flush()
        chunkOut.finish()
        raw.flush()
    }

    /** Stream-decrypt a v1 or v2 blob file into [output]. Bounded memory. */
    fun decryptStream(encFile: File, fileKey: ByteArray, output: OutputStream) =
        decryptStream(encFile.inputStream(), fileKey, output)

    /** Stream-decrypt a v1 or v2 blob from any [InputStream] (e.g. a SAF
     *  vault-folder file) into [output]. Bounded memory; closes [input]. */
    fun decryptStream(input: InputStream, fileKey: ByteArray, output: OutputStream) {
        BufferedInputStream(input, 64 * 1024).use { raw ->
            val first = raw.read()
            if (first < 0) throw EOFException("Empty encrypted file")
            val compressed: Boolean
            val plain: InputStream = when (first) {
                0, 1 -> { // legacy v1
                    compressed = first == 1
                    val nonce = ByteArray(NONCE_BYTES)
                    readFully(raw, nonce)
                    LegacyGcmInputStream(raw, fileKey, nonce)
                }
                FORMAT_V2 -> {
                    val rest = ByteArray(HEADER_BYTES - 1)
                    readFully(raw, rest)
                    val header = byteArrayOf(first.toByte()) + rest
                    compressed = header[1].toInt() == 1
                    val chunkSize = getBe32(header, 2)
                    if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024)
                        throw IOException("Bad chunk size in encrypted file")
                    ChunkDecryptInputStream(raw, fileKey, header, header.copyOfRange(6, 14), chunkSize)
                }
                else -> throw IOException("Unsupported encrypted file format: $first")
            }
            val source: InputStream = if (compressed) GZIPInputStream(plain, 64 * 1024) else plain
            source.copyTo(output, 64 * 1024)
        }
        output.flush()
    }

    fun decryptToBytes(encFile: File, fileKey: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        decryptStream(encFile, fileKey, out)
        return out.toByteArray()
    }

    // ---------- v2 chunked streams ----------

    private class ChunkEncryptOutputStream(
        private val raw: OutputStream, private val key: ByteArray,
        private val header: ByteArray, private val prefix: ByteArray
    ) : OutputStream() {
        private val buf = ByteArray(CHUNK_BYTES)
        private var pos = 0
        private var index = 0L
        private var finished = false

        override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off; var left = len
            while (left > 0) {
                val n = minOf(left, buf.size - pos)
                b.copyInto(buf, pos, o, o + n)
                pos += n; o += n; left -= n
                if (pos == buf.size) flushChunk(final = false)
            }
        }

        private fun flushChunk(final: Boolean) {
            val nonce = prefix + be32(index.toInt())
            val cipher = gcm(Cipher.ENCRYPT_MODE, key, nonce)
            cipher.updateAAD(aad(header, index, final))
            val ct = cipher.doFinal(buf, 0, pos)
            raw.write(if (final) 1 else 0)
            raw.write(be32(ct.size))
            raw.write(ct)
            pos = 0; index++
        }

        fun finish() {
            if (finished) return
            flushChunk(final = true)
            finished = true
        }

        override fun flush() { raw.flush() }
        override fun close() { finish(); raw.flush() }
    }

    private class ChunkDecryptInputStream(
        private val raw: InputStream, private val key: ByteArray,
        private val header: ByteArray, private val prefix: ByteArray,
        private val chunkSize: Int
    ) : InputStream() {
        private var plain = ByteArray(0)
        private var pos = 0
        private var index = 0L
        private var sawFinal = false
        private var eof = false

        private fun fill(): Boolean {
            if (pos < plain.size) return true
            if (eof) return false
            if (sawFinal) {
                if (raw.read() != -1) throw IOException("Trailing data in encrypted file")
                eof = true; return false
            }
            val finalByte = raw.read()
            if (finalByte < 0) throw EOFException("Truncated encrypted file (no final chunk)")
            if (finalByte != 0 && finalByte != 1) throw IOException("Corrupt chunk header")
            val lenBytes = ByteArray(4); readFully(raw, lenBytes)
            val ctLen = getBe32(lenBytes, 0)
            if (ctLen < 16 || ctLen > chunkSize + 16) throw IOException("Corrupt chunk length")
            val ct = ByteArray(ctLen); readFully(raw, ct)
            val nonce = prefix + be32(index.toInt())
            val cipher = gcm(Cipher.DECRYPT_MODE, key, nonce)
            cipher.updateAAD(aad(header, index, finalByte == 1))
            plain = cipher.doFinal(ct) // tag verified per chunk before any byte is released
            pos = 0; index++
            if (finalByte == 1) sawFinal = true
            return plain.isNotEmpty() || fill()
        }

        override fun read(): Int = if (fill()) plain[pos++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, plain.size - pos)
            plain.copyInto(b, off, pos, pos + n)
            pos += n
            return n
        }
    }

    private fun aad(header: ByteArray, index: Long, final: Boolean): ByteArray {
        val a = ByteArray(header.size + 9)
        header.copyInto(a)
        for (i in 0 until 8) a[header.size + i] = (index ushr (56 - 8 * i)).toByte()
        a[header.size + 8] = if (final) 1 else 0
        return a
    }

    // ---------- legacy v1 streaming GCM decrypt (AES-CTR + GHASH) ----------

    /**
     * Decrypts a single-operation AES-256-GCM ciphertext (v1 blobs) as a
     * stream. Plaintext is released before the final tag check, so callers
     * MUST discard output if this throws at EOF (decryptToTemp/export do).
     */
    private class LegacyGcmInputStream(
        private val raw: InputStream, key: ByteArray, nonce: ByteArray
    ) : InputStream() {
        private val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        private val h: ByteArray = ecb.doFinal(ByteArray(16))
        private val j0: ByteArray = nonce + byteArrayOf(0, 0, 0, 1)
        private var counter: Long = 2 // inc32(J0)
        private val noncePrefix: ByteArray = nonce.copyOf()
        private var ghashY = ByteArray(16)
        private var ghashPartial = ByteArray(0)
        private var cipherBytes = 0L
        private var pending = ByteArray(0) // ciphertext held back (last 16 = tag)
        private var plain = ByteArray(0)
        private var pos = 0
        private var rawEof = false
        private var verified = false

        private fun fill(): Boolean {
            if (pos < plain.size) return true
            if (verified) return false
            while (pending.size <= 16 && !rawEof) {
                val tmp = ByteArray(64 * 1024)
                val n = raw.read(tmp)
                if (n < 0) rawEof = true
                else if (n > 0) pending += tmp.copyOf(n)
            }
            if (rawEof && pending.size <= 16) {
                if (pending.size != 16) throw EOFException("Truncated encrypted file")
                verifyTag(pending)
                verified = true
                return false
            }
            val processLen = pending.size - 16
            val ct = pending.copyOf(processLen)
            pending = pending.copyOfRange(processLen, pending.size)
            ghashUpdate(ct)
            cipherBytes += ct.size
            plain = ctrCrypt(ct)
            pos = 0
            return plain.isNotEmpty() || fill()
        }

        private fun ctrCrypt(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            var off = 0
            while (off < data.size) {
                val blocks = minOf((data.size - off + 15) / 16, 4096)
                val counters = ByteArray(blocks * 16)
                for (i in 0 until blocks) {
                    noncePrefix.copyInto(counters, i * 16)
                    putBe32(counters, i * 16 + 12, (counter + i).toInt())
                }
                counter += blocks
                val keystream = ecb.doFinal(counters)
                val n = minOf(data.size - off, blocks * 16)
                for (i in 0 until n) out[off + i] = (data[off + i].toInt() xor keystream[i].toInt()).toByte()
                off += n
            }
            return out
        }

        private fun ghashUpdate(data: ByteArray) {
            var buf = ghashPartial + data
            var off = 0
            while (buf.size - off >= 16) {
                val block = buf.copyOfRange(off, off + 16)
                for (i in 0 until 16) ghashY[i] = (ghashY[i].toInt() xor block[i].toInt()).toByte()
                ghashY = gfMul(ghashY, h)
                off += 16
            }
            ghashPartial = buf.copyOfRange(off, buf.size)
        }

        private fun verifyTag(tag: ByteArray) {
            if (ghashPartial.isNotEmpty()) {
                val block = ByteArray(16)
                ghashPartial.copyInto(block)
                for (i in 0 until 16) ghashY[i] = (ghashY[i].toInt() xor block[i].toInt()).toByte()
                ghashY = gfMul(ghashY, h)
                ghashPartial = ByteArray(0)
            }
            val lenBlock = ByteArray(16)
            val bits = cipherBytes * 8
            for (i in 0 until 8) lenBlock[8 + i] = (bits ushr (56 - 8 * i)).toByte()
            for (i in 0 until 16) ghashY[i] = (ghashY[i].toInt() xor lenBlock[i].toInt()).toByte()
            ghashY = gfMul(ghashY, h)
            val s = ecb.doFinal(j0)
            val expected = ByteArray(16) { (ghashY[it].toInt() xor s[it].toInt()).toByte() }
            if (!MessageDigest.isEqual(expected, tag))
                throw IOException("Encrypted file failed authentication (wrong key or tampered)")
        }

        override fun read(): Int = if (fill()) plain[pos++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, plain.size - pos)
            plain.copyInto(b, off, pos, pos + n)
            pos += n
            return n
        }
    }

    /** GF(2^128) multiplication as in NIST SP 800-38D (GHASH). */
    private fun gfMul(x: ByteArray, y: ByteArray): ByteArray {
        val z = ByteArray(16)
        val v = y.copyOf()
        for (i in 0 until 128) {
            val bit = (x[i / 8].toInt() ushr (7 - i % 8)) and 1
            if (bit == 1) for (j in 0 until 16) z[j] = (z[j].toInt() xor v[j].toInt()).toByte()
            val lsb = v[15].toInt() and 1
            // shift v right by 1
            var carry = 0
            for (j in 0 until 16) {
                val cur = v[j].toInt() and 0xFF
                v[j] = ((cur ushr 1) or (carry shl 7)).toByte()
                carry = cur and 1
            }
            if (lsb == 1) v[0] = (v[0].toInt() xor 0xE1).toByte()
        }
        return z
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("Truncated encrypted file")
            off += n
        }
    }

    private fun be32(v: Int): ByteArray = ByteArray(4).also { putBe32(it, 0, v) }
    private fun putBe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte(); b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte(); b[off + 3] = v.toByte()
    }
    private fun getBe32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
        ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    /** Best-effort secure erase: overwrite then delete. */
    fun shred(file: File) {
        try {
            if (file.exists() && file.isFile && file.canWrite()) {
                val len = file.length()
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var left = len
                    while (left > 0) {
                        random.nextBytes(buf)
                        val n = minOf(left, buf.size.toLong()).toInt()
                        out.write(buf, 0, n); left -= n
                    }
                    out.flush()
                }
            }
        } catch (_: Exception) { }
        try { file.delete() } catch (_: Exception) { }
    }

    fun wipe(b: ByteArray?) { b?.fill(0) }
}

/** Android Keystore plain key — encrypts intruder selfies taken while locked
 *  (the vault master key is not available then). */
object KeystoreKeys {
    private const val PLAIN_ALIAS = "lockmyx_plain"
    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun plainKey(): SecretKey {
        val ks = keyStore()
        (ks.getKey(PLAIN_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(PLAIN_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
    fun encryptWithKey(key: SecretKey, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.iv + c.doFinal(plain)
    }
    fun decryptWithKey(key: SecretKey, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data.copyOfRange(0, 12)))
        return c.doFinal(data.copyOfRange(12, data.size))
    }
}
