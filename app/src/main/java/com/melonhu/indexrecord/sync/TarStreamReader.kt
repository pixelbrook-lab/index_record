package com.melonhu.indexrecord.sync

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Minimal streaming POSIX/GNU tar reader for regular files emitted by toybox tar. */
internal class TarStreamReader(
    private val input: BufferedInputStream,
    private val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES
) {
    data class Entry(val name: String, val bytes: ByteArray)

    private val header = ByteArray(BLOCK_SIZE)
    private val skipBuffer = ByteArray(8192)
    private var pendingLongName: String? = null

    fun nextEntry(): Entry? {
        while (true) {
            readFully(header)
            if (isAllZero(header)) return null

            val size = parseOctal(header, 124, 12)
            if (size < 0 || size > maxEntryBytes) {
                throw IOException("Invalid tar entry size: $size")
            }
            val typeFlag = header[156].toInt().toChar()
            val padding = ((BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE).toInt()

            if (typeFlag == 'L') {
                val nameBytes = readExact(size.toInt())
                skipExact(padding.toLong())
                var len = nameBytes.size
                while (len > 0 && (nameBytes[len - 1] == 0.toByte() || nameBytes[len - 1] == '\n'.code.toByte())) {
                    len--
                }
                pendingLongName = String(nameBytes, 0, len, StandardCharsets.UTF_8)
                continue
            }

            val resolvedName = pendingLongName?.also { pendingLongName = null }
                ?: buildHeaderName(header)

            if (typeFlag == '0' || typeFlag == '\u0000') {
                val content = readExact(size.toInt())
                skipExact(padding.toLong())
                return Entry(resolvedName, content)
            }

            // Skip non-regular metadata/directory headers without failing the stream.
            skipExact(size + padding)
        }
    }

    /** After the first zero header block, skips remaining tar zero padding and reads the next ASCII sentinel line. */
    fun readSentinelLine(): String? {
        val out = ByteArrayOutputStream(32)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            if (out.size() == 0 && b == 0) continue
            if (b == '\n'.code) return out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            out.write(b)
            if (out.size() > MAX_LINE_BYTES) throw IOException("Sentinel line too long")
        }
    }

    private fun readFully(target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count == -1) throw EOFException("Unexpected end of tar stream")
            offset += count
        }
    }

    private fun readExact(length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count == -1) throw EOFException("Unexpected end of tar entry")
            offset += count
        }
        return buffer
    }

    private fun skipExact(length: Long) {
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(remaining, skipBuffer.size.toLong()).toInt()
            val count = input.read(skipBuffer, 0, toRead)
            if (count == -1) throw EOFException("Unexpected end of tar padding")
            remaining -= count
        }
    }

    companion object {
        internal const val BLOCK_SIZE = 512
        internal const val DEFAULT_MAX_ENTRY_BYTES = 64 * 1024 * 1024
        private const val MAX_LINE_BYTES = 4096

        private fun isAllZero(block: ByteArray): Boolean {
            for (b in block) {
                if (b != 0.toByte()) return false
            }
            return true
        }

        private fun buildHeaderName(header: ByteArray): String {
            val name = readCString(header, 0, 100)
            val magic = readCString(header, 257, 6)
            if (!magic.startsWith("ustar")) return name
            val prefix = readCString(header, 345, 155)
            return if (prefix.isNotEmpty()) "$prefix/$name" else name
        }

        private fun readCString(buffer: ByteArray, offset: Int, length: Int): String {
            var end = offset
            val limit = offset + length
            while (end < limit && buffer[end] != 0.toByte()) {
                end++
            }
            return String(buffer, offset, end - offset, StandardCharsets.UTF_8)
        }

        private fun parseOctal(buffer: ByteArray, offset: Int, length: Int): Long {
            var value = 0L
            var started = false
            val limit = offset + length
            for (i in offset until limit) {
                val b = buffer[i].toInt()
                if (b == 0) break
                if (b == ' '.code) {
                    if (started) break
                    continue
                }
                if (b !in '0'.code..'7'.code) {
                    throw IOException("Invalid octal byte in tar header: $b")
                }
                started = true
                value = (value shl 3) or (b - '0'.code).toLong()
            }
            return value
        }
    }
}
