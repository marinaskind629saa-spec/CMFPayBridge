package com.cmfpay.bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Minimal CMF Watch Pro (D395) command framing and cryptography.
 * Implements only the documented single-chunk authentication messages.
 */
internal object CmfProtocol {
    private val iv = byteArrayOf(
        0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57,
        0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5a
    )
    private const val HEADER: Byte = 0xF5.toByte()

    data class Packet(val command: Int, val payload: ByteArray)

    fun parseK1(hex: String): ByteArray {
        val normalized = hex.trim().removePrefix("0x").removePrefix("0X")
        require(normalized.matches(Regex("[0-9a-fA-F]{32}"))) {
            "K1 must contain exactly 32 hexadecimal characters"
        }
        return ByteArray(16) { i ->
            normalized.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun deriveSessionKey(nonce: ByteArray, k1: ByteArray): ByteArray {
        require(k1.size == 16) { "K1 must be 16 bytes" }
        return MessageDigest.getInstance("SHA-256").digest(nonce + k1).copyOf(16)
    }

    fun encode(command: Int, payload: ByteArray, key: ByteArray, mtu: Int): ByteArray {
        require(key.size == 16) { "K1 must be 16 bytes" }
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val plain = ByteBuffer.allocate(payload.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            .put(payload).putInt(crc).array()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain)
        require(encrypted.size + 11 <= mtu) { "Authentication packet exceeds negotiated MTU" }
        return ByteBuffer.allocate(11 + encrypted.size).order(ByteOrder.BIG_ENDIAN)
            .put(HEADER)
            .putShort(encrypted.size.toShort())
            .putShort(0xffff.toShort())
            .putShort(1)
            .putShort(1)
            .putShort(command.toShort())
            .put(encrypted)
            .array()
    }

    fun encodePlaintext(command: Int, payload: ByteArray, mtu: Int): ByteArray {
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val body = ByteBuffer.allocate(payload.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            .put(payload).putInt(crc).array()
        require(body.size + 11 <= mtu) { "Plaintext authentication packet exceeds negotiated MTU" }
        return ByteBuffer.allocate(11 + body.size).order(ByteOrder.BIG_ENDIAN)
            .put(HEADER).putShort(body.size.toShort()).putShort(0xffff.toShort())
            .putShort(1).putShort(1).putShort(command.toShort()).put(body).array()
    }

    fun decodePlaintextPairReply(frame: ByteArray): ByteArray {
        require(frame.size >= 11 + 48) { "AUTH_PAIR_REPLY frame is too short" }
        val header = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        require(header.get() == HEADER) { "Invalid CMF frame header" }
        val length = header.short.toInt() and 0xffff
        val cmd1 = header.short.toInt() and 0xffff
        val chunks = header.short.toInt() and 0xffff
        val index = header.short.toInt() and 0xffff
        val command = header.short.toInt() and 0xffff
        require(cmd1 == 0xffff && chunks == 1 && index == 1 && command == 0x0048) {
            "Unexpected plaintext pairing response"
        }
        require(length >= 48 && frame.size >= 11 + length) { "AUTH_PAIR_REPLY payload is truncated" }
        return frame.copyOfRange(11, 11 + 48)
    }

    fun decode(frame: ByteArray, key: ByteArray): Packet {
        require(frame.size >= 11 && frame[0] == HEADER) { "Invalid CMF frame header" }
        val header = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        header.position(1)
        val length = header.short.toInt() and 0xffff
        val cmd1 = header.short.toInt() and 0xffff
        val chunks = header.short.toInt() and 0xffff
        val index = header.short.toInt() and 0xffff
        val command = header.short.toInt() and 0xffff
        require(cmd1 == 0xffff && chunks == 1 && index == 1) { "Unexpected authentication frame" }
        require(length > 0 && frame.size >= 11 + length) { "Invalid CMF payload length" }
        val encrypted = frame.copyOfRange(11, 11 + length)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(encrypted)
        require(plain.size >= 4) { "CMF payload is too short" }
        val payload = plain.copyOfRange(0, plain.size - 4)
        val expected = ByteBuffer.wrap(plain, plain.size - 4, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int
        val actual = CRC32().apply { update(payload) }.value.toInt()
        require(actual == expected) { "CMF CRC check failed" }
        return Packet(command, payload)
    }
}
