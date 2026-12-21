package com.starrim.wristlink

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Identical wire source in both Android projects. Bluetooth itself must also be bonded and secure.
internal object WristProtocol {
    val service: UUID = UUID.fromString("37de72c1-f7de-47df-9b2a-b15b30bb8ef3")
    private const val PREFIX = "HJM-W1:"
    fun newKey() = ByteArray(32).also { SecureRandom().nextBytes(it) }
    fun qr(bytes: ByteArray) = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun decode(text: String): ByteArray {
        require(text.startsWith(PREFIX) && text.length == PREFIX.length + 43)
        return Base64.getUrlDecoder().decode(text.substring(PREFIX.length)).also {
            require(it.size == 32 && qr(it) == text)
        }
    }
}

internal class WristChannel(
    private val key: SecretKey,
    input: InputStream,
    output: OutputStream,
    private val phone: Boolean,
) {
    private val reader = DataInputStream(input)
    private val writer = DataOutputStream(output)
    private var sent = 0L
    private var received = 0L
    private lateinit var session: ByteArray
    private val lock = Any()

    fun authenticate() {
        val local = WristProtocol.newKey()
        writer.write(local)
        writer.flush()
        val remote = ByteArray(32).also(reader::readFully)
        session = if (phone) local + remote else remote + local
        send("ready/1")
        require(read() == "ready/1")
    }

    private fun header(fromPhone: Boolean, seq: Long) = ByteBuffer.allocate(73)
        .put(session).put(if (fromPhone) 1.toByte() else 0.toByte()).putLong(seq).array()

    // One writer at a time, independent blocking reader. The Keystore generates each IV.
    fun send(text: String) = synchronized(lock) {
        val bytes = text.toByteArray()
        require(bytes.size in 1..12288)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(header(phone, sent++))
        val packet = cipher.iv + cipher.doFinal(bytes)
        check(packet.size == bytes.size + 28)
        writer.writeInt(packet.size)
        writer.write(packet)
        writer.flush()
    }

    fun read(): String {
        val n = reader.readInt()
        require(n in 29..12316)
        val packet = ByteArray(n).also(reader::readFully)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, packet, 0, 12))
        cipher.updateAAD(header(!phone, received++))
        return cipher.doFinal(packet, 12, n - 12).decodeToString(throwOnInvalidSequence = true)
    }
}
