package org.quell.browser.passwords

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Vault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "logins.v1"))
    private val hashesFile = AtomicFile(File(context.noBackupFilesDir, "login_hashes.v1"))
    private val alias = "quell.passwords.v1"

    private fun hasHashesFile(): Boolean =
        hashesFile.baseFile.exists() || File(hashesFile.baseFile.path + ".bak").exists()

    @Suppress("DEPRECATION")
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create && !store.containsAlias(alias))
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationValidityDurationSeconds(120)
            .build()
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run { init(spec); generateKey() }
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    fun read(): List<Login> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
            if (hasHashesFile()) clearOriginHashes()
            return emptyList()
        }
        val bytes = file.openRead().use { bounded(it, Csv.MAX_BYTES + 28) }
        require(bytes.size >= 28)
        val c = cipher()
        c.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        c.updateAAD(alias.toByteArray(Charsets.UTF_8))
        val plain = c.doFinal(bytes, 12, bytes.size - 12)
        val decoded = try { Csv.decode(plain) } finally { plain.fill(0) }
        if (decoded.isEmpty()) {
            if (hasHashesFile()) clearOriginHashes()
        } else if (!hasHashesFile()) {
            try { writeOriginHashes(decoded) } catch (_: Exception) {
                android.util.Log.w("QuellDiag", "origin hash index backfill failed")
                clearSharedCache()
            }
        }
        return decoded
    }

    fun write(rows: List<Login>) {
        val plain = Csv.encode(rows).toByteArray(Charsets.UTF_8)
        val c = cipher()
        val encrypted = try {
            require(plain.size <= Csv.MAX_BYTES)
            val hasStore = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
            c.init(Cipher.ENCRYPT_MODE, key(!hasStore))
            c.updateAAD(alias.toByteArray(Charsets.UTF_8))
            check(c.iv.size == 12)
            c.doFinal(plain)
        } finally { plain.fill(0) }
        val stream = file.startWrite()
        try {
            stream.write(c.iv)
            stream.write(encrypted)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        try {
            writeOriginHashes(rows)
        } catch (_: Exception) {
            android.util.Log.w("QuellDiag", "origin hash index update failed")
            clearOriginHashes()
        }
    }

    // A vault created before the origin index was introduced needs one authenticated
    // read to build it. PasswordActivity still enforces the exact origin after unlock.
    fun canOfferLogin(origin: String): Boolean {
        val norm = exactOrigin(origin) ?: return false
        return hasOrigin(norm) ||
            (!hasHashesFile() && (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()))
    }

    /** Fast check with zero Keystore prompt and zero plaintext origins stored on disk. */
    fun hasOrigin(origin: String?): Boolean {
        val norm = exactOrigin(origin) ?: return false
        if (!hasHashesFile()) {
            clearSharedCache()
            return false
        }
        val target = hashesFile.baseFile
        val mtime = target.lastModified()
        val size = target.length()
        val gen = cacheGen.get()
        var snap = sharedCache
        if (snap == null || snap.gen != gen || snap.mtime != mtime || snap.size != size) {
            snap = synchronized(cacheLock) {
                val cur = sharedCache
                val curGen = cacheGen.get()
                if (cur != null && cur.gen == curGen && cur.mtime == mtime && cur.size == size) {
                    cur
                } else {
                    try {
                        val lines = hashesFile.openRead().use { bounded(it, 512 * 1024) }
                            .toString(Charsets.UTF_8)
                            .lineSequence()
                            .filter { it.isNotBlank() }
                            .toList()
                        val loadedSalt = lines.firstOrNull()?.let(::hexToBytes)
                        if (loadedSalt == null || loadedSalt.size != 32) {
                            sharedCache = null
                            return@synchronized null
                        }
                        val next = HashCache(curGen, target.lastModified(), target.length(), loadedSalt, lines.drop(1).toHashSet())
                        sharedCache = next
                        next
                    } catch (_: Exception) {
                        sharedCache = null
                        return@synchronized null
                    }
                }
            }
        }
        val loaded = snap ?: return false
        return hashOrigin(loaded.salt, norm) in loaded.hashes
    }

    private fun clearOriginHashes() {
        try { hashesFile.delete() } catch (_: Exception) {}
        clearSharedCache()
    }

    private fun writeOriginHashes(rows: List<Login>) {
        if (rows.isEmpty()) {
            clearOriginHashes()
            return
        }
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val md = MessageDigest.getInstance("SHA-256")
        val hashes = rows.asSequence()
            .map { hashOrigin(salt, it.origin, md) }
            .distinct()
            .sorted()
            .toList()
        val payload = buildString {
            append(bytesToHex(salt)).append('\n')
            for (h in hashes) append(h).append('\n')
        }.toByteArray(Charsets.UTF_8)
        val stream = hashesFile.startWrite()
        try {
            stream.write(payload)
            stream.fd.sync()
            hashesFile.finishWrite(stream)
            synchronized(cacheLock) {
                val nextGen = cacheGen.incrementAndGet()
                sharedCache = HashCache(nextGen, hashesFile.baseFile.lastModified(), hashesFile.baseFile.length(), salt, hashes.toHashSet())
            }
        } catch (e: Exception) {
            hashesFile.failWrite(stream)
            throw e
        }
    }

    companion object {
        private class HashCache(
            val gen: Long,
            val mtime: Long,
            val size: Long,
            val salt: ByteArray,
            val hashes: Set<String>
        )

        private val cacheLock = Any()
        private val cacheGen = AtomicLong(0L)
        @Volatile private var sharedCache: HashCache? = null

        private fun clearSharedCache() {
            synchronized(cacheLock) {
                cacheGen.incrementAndGet()
                sharedCache = null
            }
        }

        fun exactOrigin(url: String?): String? = Csv.normalizeOrigin(url)

        private fun hashOrigin(
            salt: ByteArray,
            origin: String,
            md: MessageDigest = MessageDigest.getInstance("SHA-256")
        ): String {
            md.reset()
            md.update(salt)
            md.update(0)
            md.update(origin.toByteArray(Charsets.UTF_8))
            return bytesToHex(md.digest())
        }

        private fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            val hex = "0123456789abcdef"
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        fun bounded(input: InputStream, limit: Int = Csv.MAX_BYTES): ByteArray {
            var buf = ByteArray(minOf(4096, limit + 1))
            var n = 0
            var zeroReads = 0
            try {
                while (true) {
                    if (n == buf.size) {
                        if (n > limit) error("File too large")
                        val nextSize = minOf(limit + 1, maxOf(buf.size * 2, 4096))
                        val grown = buf.copyOf(nextSize)
                        buf.fill(0)
                        buf = grown
                    }
                    val count = input.read(buf, n, buf.size - n)
                    if (count < 0) return buf.copyOf(n)
                    if (count == 0) {
                        require(++zeroReads < 64) { "Stalled stream" }
                        continue
                    }
                    zeroReads = 0
                    n += count
                    if (n > limit) error("File too large")
                }
            } finally { buf.fill(0) }
        }
    }
}
