package org.quell.browser.passwords

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Vault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "logins.v1"))
    private val alias = "quell.passwords.v1"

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
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        val bytes = file.openRead().use { bounded(it, Csv.MAX_BYTES + 28) }
        require(bytes.size >= 28)
        val c = cipher()
        c.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        c.updateAAD(alias.toByteArray(Charsets.UTF_8))
        val plain = c.doFinal(bytes, 12, bytes.size - 12)
        return try { Csv.decode(plain) } finally { plain.fill(0) }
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
    }

    companion object {
        fun bounded(input: InputStream, limit: Int = Csv.MAX_BYTES): ByteArray {
            val bytes = ByteArray(limit + 1)
            var n = 0
            var zeroReads = 0
            try {
                while (n <= limit) {
                    val count = input.read(bytes, n, bytes.size - n)
                    if (count < 0) return bytes.copyOf(n)
                    if (count == 0) {
                        require(++zeroReads < 64) { "Stalled stream" }
                        continue
                    }
                    zeroReads = 0
                    n += count
                }
                error("File too large")
            } finally { bytes.fill(0) }
        }
    }
}
