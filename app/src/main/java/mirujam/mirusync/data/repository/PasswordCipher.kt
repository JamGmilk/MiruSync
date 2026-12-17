package mirujam.mirusync.data.repository

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import mirujam.mirusync.domain.model.ServerSettings
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Callers own and clear both the input and returned password arrays. */
internal object PasswordCipher {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "mirujam.mirusync.password.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREFIX = "v1:"
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16

    // v1: Base64(IV || ciphertext || tag). Passwords preserve exact UTF-16 code units.
    fun encrypt(settings: ServerSettings, password: CharArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        bindAccount(cipher, settings)

        val plaintext = ByteArray(Math.multiplyExact(password.size, Char.SIZE_BYTES))
        val ciphertext = try {
            ByteBuffer.wrap(plaintext).asCharBuffer().put(password)
            cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        check(ciphertext.size - TAG_BYTES == plaintext.size)
        return PREFIX + Base64.getEncoder().encodeToString(iv + ciphertext)
    }

    fun decrypt(settings: ServerSettings, encoded: String): CharArray {
        require(encoded.startsWith(PREFIX))
        val payload = encoded.substring(PREFIX.length)
        val bytes = Base64.getDecoder().decode(payload)
        require(bytes.size >= IV_BYTES + TAG_BYTES)
        require(Base64.getEncoder().encodeToString(bytes) == payload)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        val params = GCMParameterSpec(TAG_BYTES * 8, bytes, 0, IV_BYTES)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), params)
        bindAccount(cipher, settings)
        val plaintext = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        try {
            require(plaintext.size % Char.SIZE_BYTES == 0)
            val chars = ByteBuffer.wrap(plaintext).asCharBuffer()
            return CharArray(chars.remaining()).also { chars.get(it) }
        } finally {
            plaintext.fill(0)
        }
    }

    // Match ServerSettings.sameAccount. Prefix each field with its code-unit count.
    private fun bindAccount(cipher: Cipher, settings: ServerSettings) {
        val fields = listOf(settings.host.trim(), settings.port.ifBlank { "445" }, settings.username, settings.domain)
        val size = fields.sumOf { Int.SIZE_BYTES + it.length.toLong() * Char.SIZE_BYTES }
        val aad = ByteBuffer.allocate(Math.toIntExact(size))
        try {
            for (field in fields) {
                aad.putInt(field.length)
                for (char in field) aad.putChar(char)
            }
            cipher.updateAAD(aad.array())
        } finally {
            aad.array().fill(0)
        }
    }

    @Synchronized
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (store.containsAlias(ALIAS)) return store.getKey(ALIAS, null) as SecretKey
        check(create) { "Password key unavailable" }

        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(spec)
            generateKey()
        }
    }
}
