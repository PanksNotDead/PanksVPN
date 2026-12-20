package com.panksvpn.admin.core

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A copy of the whole app (servers, keys, routing) protected by a password: PBKDF2-SHA256 and AES-256-GCM.
 * File: "PANKSBK1", iterations (4 bytes), salt (16), nonce (12), ciphertext with tag.
 */
object Backup {
    private val MAGIC = "PANKSBK1".toByteArray()
    private const val ITERATIONS = 210_000
    const val MIN_PASSWORD = 8

    class WrongPassword : Exception("Пароль не подходит или файл повреждён")

    fun encrypt(text: String, password: String, iterations: Int = ITERATIONS): ByteArray {
        require(password.length >= MIN_PASSWORD) { "Пароль не короче $MIN_PASSWORD символов" }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, nonce))
        cipher.updateAAD(MAGIC)
        val body = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return ByteBuffer.allocate(MAGIC.size + 4 + salt.size + nonce.size + body.size)
            .put(MAGIC).putInt(iterations).put(salt).put(nonce).put(body).array()
    }

    fun decrypt(data: ByteArray, password: String): String {
        if (data.size < MAGIC.size + 4 + 16 + 12 + 16 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw WrongPassword()
        val buffer = ByteBuffer.wrap(data, MAGIC.size, data.size - MAGIC.size)
        val iterations = buffer.int
        if (iterations !in 10_000..5_000_000) throw WrongPassword()
        val salt = ByteArray(16).also(buffer::get)
        val nonce = ByteArray(12).also(buffer::get)
        val body = ByteArray(buffer.remaining()).also(buffer::get)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, nonce))
        cipher.updateAAD(MAGIC)
        return try { String(cipher.doFinal(body), Charsets.UTF_8) } catch (e: AEADBadTagException) { throw WrongPassword() }
    }

    private fun key(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        try { return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }
}
