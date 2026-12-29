package `in`.rajeshshop.lockmyx

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * LockMyX crypto core.
 * - Every file gets its own random AES-256 key + unique GCM nonce.
 * - The per-file key is wrapped by a random master key (stored in encrypted metadata).
 * - The master key is wrapped by a key derived from the user's PIN (any length)
 *   with PBKDF2-HMAC-SHA256 at high iterations. PIN only — any number of digits.
 * - Documents are GZIP-compressed before encryption; media is not (already compressed).
 */
object Crypto {
    private val random = SecureRandom()
    const val PBKDF2_ITERATIONS = 600_000
    private const val GCM_TAG_BITS = 128
    private const val NONCE_BYTES = 12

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
     * Stream-encrypt [input] into [outFile] with a fresh per-file key.
     * File layout: [1 byte compressed flag][12 byte nonce][GCM ciphertext].
     * Returns the per-file key (caller wraps it with the master key).
     */
    fun encryptStream(input: InputStream, outFile: File, compress: Boolean): ByteArray {
        val fileKey = randomBytes(32)
        val nonce = randomBytes(NONCE_BYTES)
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { raw ->
            raw.write(if (compress) 1 else 0)
            raw.write(nonce)
            val cipherOut = CipherOutputStream(raw, gcm(Cipher.ENCRYPT_MODE, fileKey, nonce))
            val sink: OutputStream = if (compress) GZIPOutputStream(cipherOut) else cipherOut
            input.use { it.copyTo(sink, 64 * 1024) }
            sink.flush()
            if (sink is GZIPOutputStream) sink.finish()
            cipherOut.close()
        }
        return fileKey
    }

    /** Stream-decrypt a file written by [encryptStream] into [output]. */
    fun decryptStream(encFile: File, fileKey: ByteArray, output: OutputStream) {
        encFile.inputStream().use { raw ->
            val compressed = raw.read() == 1
            val nonce = ByteArray(NONCE_BYTES).also { check(raw.read(it) == NONCE_BYTES) }
            val cipherIn = CipherInputStream(raw, gcm(Cipher.DECRYPT_MODE, fileKey, nonce))
            val source: InputStream = if (compressed) GZIPInputStream(cipherIn) else cipherIn
            source.copyTo(output, 64 * 1024)
        }
        output.flush()
    }

    fun decryptToBytes(encFile: File, fileKey: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        decryptStream(encFile, fileKey, out)
        return out.toByteArray()
    }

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
