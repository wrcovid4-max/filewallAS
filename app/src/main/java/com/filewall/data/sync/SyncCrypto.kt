package com.filewall.data.sync

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.crypto.CipherInputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The "Tier A" portable encryption from FIREBASE_BLUEPRINT.md §5.
 *
 * [VaultCrypto] deliberately cannot do this job: its AES key lives in the Android Keystore and
 * is non-exportable *by design*, so a phone-only key can never be the thing a second phone, an
 * iPhone or a browser tab decrypts with. Cloud sync needs a key every signed-in device can
 * re-derive on its own — the same way `BACKUP_FORMAT.md`'s archive passphrase already works,
 * just applied per-blob instead of to one zip.
 *
 * The password is the user's **sync passphrase** — a separate secret from the hidden-vault PIN
 * and from the local-archive passphrase, entered once per device and (optionally) sealed
 * locally the same way `AutoBackupSecret` seals the archive passphrase, so it doesn't have to
 * be retyped on every background sync. Firebase Storage/Firestore only ever see the output of
 * [encrypt] — ciphertext Google cannot read, matching the zero-knowledge promise the vault is
 * built on even once files leave the device.
 */
object SyncCrypto {

    /** `[salt 16B][iv 12B][ciphertext][16B GCM tag]` — self-contained, no external state needed. */
    fun encrypt(plaintext: ByteArray, passphrase: CharArray): ByteArray {
        val salt = ByteArray(SALT_LENGTH).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
        val body = cipher.doFinal(plaintext)
        return salt + cipher.iv + body
    }


    /** File-to-file variant for large media. Memory use is bounded by the stream buffer. */
    fun encryptFile(source: File, destination: File, passphrase: CharArray) {
        val salt = ByteArray(SALT_LENGTH).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        destination.parentFile?.mkdirs()
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                output.write(salt)
                output.write(cipher.iv)
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val encrypted = cipher.update(buffer, 0, count)
                    if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
                }
                val final = cipher.doFinal()
                if (final.isNotEmpty()) output.write(final)
                output.fd.sync()
            }
        }
    }

    /**
     * Portable streaming envelope shared with iOS and Web:
     * "FWIOS002", then records [type:1][length:4 BE][AES-GCM combined].
     * Each record authenticates its type and monotonically increasing index.
     */
    fun encryptFile(source: File, destination: File, passphrase: CharArray) {
        val salt = ByteArray(SALT_LENGTH).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        destination.parentFile?.mkdirs()
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                output.write(CHUNKED_MAGIC)
                output.write(salt)
                var index = 0L
                val buffer = ByteArray(CHUNK_SIZE)
                while (true) {
                    var count = 0
                    while (count < buffer.size) {
                        val read = input.read(buffer, count, buffer.size - count)
                        if (read < 0) break
                        if (read == 0) continue
                        count += read
                    }
                    if (count == 0) break
                    writeChunk(output, key, DATA_RECORD, index, buffer.copyOf(count))
                    index++
                    if (count < buffer.size) break
                }
                writeChunk(output, key, FINAL_RECORD, index, ByteArray(0))
                output.fd.sync()
            }
        }
    }

    /** V2 is interoperable with iOS ChunkedVaultCipher and Web's matching record format. */
    private fun decryptChunked(input: java.io.InputStream, destination: File, passphrase: CharArray) {
        val salt = ByteArray(SALT_LENGTH).also { SecureRandom().nextBytes(it) }
        // V2 uses the salt stored immediately after the magic header.
        readFully(input, salt)
        val key = deriveKey(passphrase, salt)
        destination.parentFile?.mkdirs()
        try {
            FileOutputStream(destination).use { output ->
                var index = 0L
                var finished = false
                while (!finished) {
                    val type = input.read()
                    require(type >= 0) { "Sync payload is truncated" }
                    val lengthBytes = ByteArray(4)
                    readFully(input, lengthBytes)
                    val length = ((lengthBytes[0].toLong() and 0xff) shl 24) or
                        ((lengthBytes[1].toLong() and 0xff) shl 16) or
                        ((lengthBytes[2].toLong() and 0xff) shl 8) or
                        (lengthBytes[3].toLong() and 0xff)
                    require(length in 28..(CHUNK_SIZE + 64).toLong()) { "Invalid sync chunk length" }
                    val combined = ByteArray(length.toInt())
                    readFully(input, combined)
                    val nonce = combined.copyOfRange(0, 12)
                    val body = combined.copyOfRange(12, combined.size)
                    val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
                        updateAAD(recordAad(type.toByte(), index))
                    }
                    val clear = cipher.doFinal(body)
                    when (type) {
                        DATA_RECORD -> {
                            require(clear.isNotEmpty()) { "Invalid empty data record" }
                            output.write(clear)
                            index++
                        }
                        FINAL_RECORD -> {
                            require(clear.isEmpty()) { "Invalid final record" }
                            require(input.read() == -1) { "Trailing sync data" }
                            finished = true
                        }
                        else -> throw IllegalArgumentException("Unknown sync record")
                    }
                }
                output.fd.sync()
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private fun writeChunk(output: FileOutputStream, key: SecretKeySpec, type: Byte, index: Long, clear: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(recordAad(type, index))
        }
        val body = cipher.doFinal(clear)
        val combined = cipher.iv + body
        output.write(byteArrayOf(type))
        output.write(byteArrayOf(
            (combined.size ushr 24).toByte(), (combined.size ushr 16).toByte(),
            (combined.size ushr 8).toByte(), combined.size.toByte()
        ))
        output.write(combined)
    }

    private fun recordAad(type: Byte, index: Long): ByteArray =
        byteArrayOf(type) + java.nio.ByteBuffer.allocate(8).putLong(index).array()

    private fun readFully(input: java.io.InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count <= 0) throw IllegalArgumentException("Sync payload is truncated")
            offset += count
        }
    }

    /** Decrypts to a private staging file; callers must not publish it unless this returns. */
    fun decryptFile(source: File, destination: File, passphrase: CharArray) {
        require(source.length() > SALT_LENGTH + GCM_IV_LENGTH) { "Sync payload is truncated" }
        destination.parentFile?.mkdirs()
        try {
            java.io.BufferedInputStream(FileInputStream(source)).use { input ->
                input.mark(16)
                val header = ByteArray(CHUNKED_MAGIC.size)
                var read = 0
                while (read < header.size) {
                    val n = input.read(header, read, header.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read == CHUNKED_MAGIC.size && header.contentEquals(CHUNKED_MAGIC)) {
                    decryptChunked(input, destination, passphrase)
                } else {
                    input.reset()
                    val salt = ByteArray(SALT_LENGTH).also { readFully(input, it) }
                    val iv = ByteArray(GCM_IV_LENGTH).also { readFully(input, it) }
                    val key = deriveKey(passphrase, salt)
                    val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                    }
                    CipherInputStream(input, cipher).use { decrypted ->
                        FileOutputStream(destination).use { output ->
                            decrypted.copyTo(output, STREAM_BUFFER_SIZE)
                            output.fd.sync()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private fun readFully(input: java.io.InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count <= 0) throw IllegalArgumentException("Sync payload is truncated")
            offset += count
        }
    }

    fun decrypt(payload: ByteArray, passphrase: CharArray): ByteArray {
        require(payload.size > SALT_LENGTH + GCM_IV_LENGTH) { "Sync payload is truncated" }
        val salt = payload.copyOfRange(0, SALT_LENGTH)
        val iv = payload.copyOfRange(SALT_LENGTH, SALT_LENGTH + GCM_IV_LENGTH)
        val body = payload.copyOfRange(SALT_LENGTH + GCM_IV_LENGTH, payload.size)
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        return cipher.doFinal(body)
    }

    /**
     * A fingerprint of the passphrase alone (fixed salt, never secret) so the app can warn
     * "that doesn't look like the same passphrase this account was set up with" *before*
     * spending a slow KDF pass on every blob and getting a wall of decrypt failures. Never
     * stored anywhere that isn't already gated by the user's own Firebase auth.
     */
    fun fingerprint(passphrase: CharArray): String {
        val key = deriveKey(passphrase, FINGERPRINT_SALT)
        return key.encoded.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, KEY_BITS)
        val raw = SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private val CHUNKED_MAGIC = "FWIOS002".toByteArray(Charsets.US_ASCII)
    private const val CHUNK_SIZE = 1_048_576
    private const val DATA_RECORD: Byte = 1
    private const val FINAL_RECORD: Byte = 0
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    // Matches VaultArchive's iteration count so the two share one "how slow is this on a
    // mid-range phone" budget instead of inventing a second number to tune.
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_LENGTH = 16
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private val FINGERPRINT_SALT = ByteArray(SALT_LENGTH) { 0x46 } // constant, non-secret
}
