package com.hotupdater

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Decodes the blocks of one bzip2 stream on several threads. Each block is
 * compressed on its own and checked by its own CRC, so a block copied into a
 * stream of its own decodes by itself. [open] returns null for a stream it
 * cannot split, and the caller then decodes it front to back.
 */
internal class ParallelBzip2InputStream private constructor(
    private val bytes: ByteArray,
    private val header: ByteArray,
    private val blocks: List<LongRange>,
    threads: Int,
) : InputStream() {
    private val executor: ExecutorService =
        Executors.newFixedThreadPool(threads) { task -> Thread(task, "hot-updater-bzip2").apply { isDaemon = true } }

    // Bounds how many decoded blocks wait in memory.
    private val window = threads * 2
    private val decoding = ArrayDeque<Future<ByteArray>>()
    private var nextBlock = 0
    private var current = ByteArray(0)
    private var position = 0

    override fun read(): Int = if (fill()) current[position++].toInt() and 0xFF else -1

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (!fill()) return -1
        val count = minOf(length, current.size - position)
        current.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun close() {
        executor.shutdownNow()
    }

    private fun fill(): Boolean {
        while (position == current.size) {
            while (nextBlock < blocks.size && decoding.size < window) {
                val block = blocks[nextBlock++]
                decoding.addLast(executor.submit<ByteArray> { decode(block) })
            }
            val next = decoding.removeFirstOrNull() ?: return false
            current =
                try {
                    next.get()
                } catch (error: ExecutionException) {
                    throw IOException("Failed to decode a bzip2 block", error.cause)
                }
            position = 0
        }
        return true
    }

    private fun decode(block: LongRange): ByteArray =
        BZip2CompressorInputStream(ByteArrayInputStream(singleBlockStream(block))).use { input ->
            val output = ByteArrayOutputStream(1024 * 1024)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }

    /** The block as a whole stream: header, its bits, the end magic, and its CRC. */
    private fun singleBlockStream(block: LongRange): ByteArray {
        val bitCount = block.last - block.first + 1
        val firstByte = (block.first / 8).toInt()
        val shift = (block.first % 8).toInt()
        val wholeBytes = (bitCount / 8).toInt()
        val restBits = (bitCount % 8).toInt()
        val result = ByteArray(header.size + wholeBytes + (restBits + MAGIC_BITS + CRC_BITS + 7) / 8)
        header.copyInto(result)
        if (shift == 0) {
            bytes.copyInto(result, header.size, firstByte, firstByte + wholeBytes)
        } else {
            for (index in 0 until wholeBytes) {
                val high = (bytes[firstByte + index].toInt() and 0xFF) shl shift
                val low = (bytes[firstByte + index + 1].toInt() and 0xFF) ushr (8 - shift)
                result[header.size + index] = (high or low).toByte()
            }
        }
        var bit = (header.size + wholeBytes) * 8

        fun append(
            value: Long,
            count: Int,
        ) {
            for (index in count - 1 downTo 0) {
                if ((value ushr index) and 1L != 0L) {
                    result[bit / 8] = (result[bit / 8].toInt() or (0x80 ushr (bit % 8))).toByte()
                }
                bit += 1
            }
        }
        append(bits(bytes, block.first + wholeBytes * 8L, restBits), restBits)
        append(END_MAGIC, MAGIC_BITS)
        append(bits(bytes, block.first + MAGIC_BITS, CRC_BITS), CRC_BITS)
        return result
    }

    companion object {
        private const val BLOCK_MAGIC = 0x314159265359L
        private const val END_MAGIC = 0x177245385090L
        private const val MAGIC_MASK = (1L shl 48) - 1
        private const val MAGIC_BITS = 48
        private const val CRC_BITS = 32
        private const val HEADER_SIZE = 4
        private const val MAX_THREADS = 4

        /**
         * The values a byte 16 bits above the scan position can have when a
         * magic ends in the scanned byte, at any of its 8 bit offsets.
         */
        private val MAGIC_BYTES =
            BooleanArray(256).also { table ->
                for (magic in longArrayOf(BLOCK_MAGIC, END_MAGIC)) {
                    for (shift in 0..7) table[((magic ushr (16 - shift)) and 0xFF).toInt()] = true
                }
            }

        /** The bzip2 stream in [bytes] from [offset], or null when it has to be decoded front to back. */
        fun open(
            bytes: ByteArray,
            offset: Int,
            threads: Int = minOf(MAX_THREADS, Runtime.getRuntime().availableProcessors() - 2),
        ): ParallelBzip2InputStream? {
            if (threads < 2 || bytes.size - offset < HEADER_SIZE + 10) return null
            val header = bytes.copyOfRange(offset, offset + HEADER_SIZE)
            if (header[0] != 'B'.code.toByte() || header[1] != 'Z'.code.toByte() || header[2] != 'h'.code.toByte() ||
                header[3] !in '1'.code.toByte()..'9'.code.toByte()
            ) {
                return null
            }
            val blocks = findBlocks(bytes, offset + HEADER_SIZE) ?: return null
            // One block gains nothing over the plain decoder.
            if (blocks.size < 2) return null
            return ParallelBzip2InputStream(bytes, header, blocks, minOf(threads, blocks.size))
        }

        /**
         * Blocks start at any bit, after a 48-bit magic. The same bits can
         * occur inside a block, however unlikely; the stream's CRC, combined
         * from the blocks', tells.
         */
        private fun findBlocks(
            bytes: ByteArray,
            start: Int,
        ): List<LongRange>? {
            val totalBits = bytes.size * 8L
            val starts = mutableListOf<Long>()
            var end = -1L
            var window = 0L
            var index = start
            while (index < bytes.size && end < 0) {
                window = (window shl 8) or (bytes[index].toLong() and 0xFF)
                index += 1
                if (index - start < 6 || !MAGIC_BYTES[((window ushr 16) and 0xFF).toInt()]) continue
                for (shift in 7 downTo 0) {
                    val endOfMagic = index * 8L - shift
                    if (endOfMagic - MAGIC_BITS < start * 8L) continue
                    val magic = (window ushr shift) and MAGIC_MASK
                    if (magic == BLOCK_MAGIC) {
                        starts += endOfMagic - MAGIC_BITS
                    } else if (magic == END_MAGIC && totalBits - (endOfMagic + CRC_BITS) in 0L..7L) {
                        end = endOfMagic - MAGIC_BITS
                        break
                    }
                }
            }
            if (end < 0 || starts.firstOrNull() != start * 8L) return null

            var combined = 0
            val blocks =
                starts.mapIndexed { block, first ->
                    val stop = starts.getOrElse(block + 1) { end }
                    if (stop < first + MAGIC_BITS + CRC_BITS) return null
                    combined = combined.rotateLeft(1) xor bits(bytes, first + MAGIC_BITS, CRC_BITS).toInt()
                    first until stop
                }
            return blocks.takeIf { combined == bits(bytes, end + MAGIC_BITS, CRC_BITS).toInt() }
        }

        private fun bits(
            bytes: ByteArray,
            bit: Long,
            count: Int,
        ): Long {
            var value = 0L
            for (position in bit until bit + count) {
                val byte = bytes[(position / 8).toInt()].toInt()
                value = (value shl 1) or ((byte ushr (7 - (position % 8).toInt())) and 1).toLong()
            }
            return value
        }
    }
}
