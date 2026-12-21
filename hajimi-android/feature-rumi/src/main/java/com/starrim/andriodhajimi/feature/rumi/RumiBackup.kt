package com.starrim.andriodhajimi.feature.rumi

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-protected, portable snapshots. Each archive uses a new salt and key.
 * Authenticate the frame type and sequence, including an explicit end marker.
 * One frame in memory at a time, even with a large photo collection.
 */
internal object RumiBackup {
    enum class Kind { END, NOTE, PHOTO, LOG, REVIEW, TASK, IDEA }
    private val magic = "HJRM1".toByteArray()
    private const val MAX_FRAME = 768 * 1024
    private const val TAG_BYTES = 16
    private const val MAX_RECORDS = 200_000
    private const val MAX_BYTES = 512L * 1024 * 1024

    // Unlike the on-demand photo table, the timeline observes all textual rows.
    // Apply identical limits on export and import so our own archives stay restorable.
    private class TextBudget {
        private var remaining = 16 * 1024 * 1024
        fun check(kind: Kind, size: Int) {
            if (kind == Kind.PHOTO || kind == Kind.END) return
            require(size in 1..(512 * 1024) && size <= remaining)
            remaining -= size
        }
    }

    private fun key(passphrase: CharArray, salt: ByteArray): SecretKey {
        require(passphrase.size in 10..128)
        val spec = PBEKeySpec(passphrase, salt, 600_000, 256)
        return try {
            val material = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                SecretKeySpec(material, "AES")
            } finally {
                material.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun cipher(mode: Int, key: SecretKey, index: Int): Cipher {
        val iv = ByteBuffer.allocate(12).putLong(0L).putInt(index).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(magic)
        }
    }

    suspend fun write(
        stream: OutputStream,
        passphrase: CharArray,
        produce: suspend ((Kind, ByteArray) -> Unit) -> Unit,
    ) {
        val output = DataOutputStream(stream)
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val key = key(passphrase, salt)
        output.write(magic)
        output.write(salt)
        val budget = TextBudget()
        var index = 0
        var total = 0L
        fun write(kind: Kind, plain: ByteArray) {
            budget.check(kind, plain.size)
            total += plain.size
            require(index <= MAX_RECORDS && total <= MAX_BYTES && plain.size <= MAX_FRAME)
            val frame = byteArrayOf(kind.ordinal.toByte()) + plain
            val bytes = cipher(Cipher.ENCRYPT_MODE, key, index++).doFinal(frame)
            output.writeInt(bytes.size)
            output.write(bytes)
        }
        produce { kind, bytes ->
            require(kind != Kind.END)
            write(kind, bytes)
        }
        write(Kind.END, ByteArray(0))
        output.flush()
    }

    // Callers must roll back all writes unless the final tag and EOF have been validated.
    suspend fun read(
        stream: InputStream,
        passphrase: CharArray,
        consume: suspend (Kind, ByteArray) -> Unit,
    ) {
        val input = DataInputStream(stream)
        require(ByteArray(magic.size).also(input::readFully).contentEquals(magic))
        val key = key(passphrase, ByteArray(16).also(input::readFully))
        val budget = TextBudget()
        var index = 0
        var total = 0L
        while (true) {
            val size = input.readInt()
            require(index <= MAX_RECORDS && size in (TAG_BYTES + 1)..(MAX_FRAME + TAG_BYTES + 1))
            total += size - TAG_BYTES - 1
            require(total <= MAX_BYTES)
            val bytes = ByteArray(size).also(input::readFully)
            val frame = cipher(Cipher.DECRYPT_MODE, key, index++).doFinal(bytes)
            val kind = Kind.entries[frame[0].toInt()]
            budget.check(kind, frame.size - 1)
            if (kind == Kind.END) {
                require(frame.size == 1 && input.read() == -1)
                return
            }
            consume(kind, frame.copyOfRange(1, frame.size))
        }
    }
}
