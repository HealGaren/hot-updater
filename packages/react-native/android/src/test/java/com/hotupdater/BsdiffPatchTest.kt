package com.hotupdater

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Random

class BsdiffPatchTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `applies bsdiff patch and verifies patched output hash`() {
        val base = "console.log(\"base bundle\");\n".toByteArray()
        val expected = "console.log(\"patched bundle\");\n".toByteArray()
        val patch = Base64.getDecoder().decode(BSDIFF_PATCH_FIXTURE_BASE64)
        val baseFile = temporaryFolder.newFile("base.bundle").apply { writeBytes(base) }
        val patchFile = temporaryFolder.newFile("patch.bsdiff").apply { writeBytes(patch) }
        val outputFile = temporaryFolder.newFile("output.bundle")

        BsdiffPatch.apply(baseFile, patchFile, outputFile)

        assertArrayEquals(expected, outputFile.readBytes())
        assertTrue(HashUtils.verifyHash(outputFile, HashUtils.calculateSHA256(outputFile)))
        assertFalse(HashUtils.verifyHash(outputFile, HashUtils.calculateSHA256(baseFile)))
    }

    @Test
    fun `applies a patch of many bzip2 blocks`() {
        // The patch copies `count` digits, skips 5 bytes of the base, and adds to the rest.
        val count = 300_000
        val base = ByteArray(count + 5) { (it % 11).toByte() }
        val expected =
            ByteArray(count) { ('0'.code + it % 10).toByte() } + ByteArray(count) { (it % 7 + (it + 5) % 11).toByte() }
        val patch = Base64.getDecoder().decode(MANY_BLOCK_PATCH_FIXTURE_BASE64)
        val baseFile = temporaryFolder.newFile("many-base.bundle").apply { writeBytes(base) }
        val patchFile = temporaryFolder.newFile("many-patch.bsdiff").apply { writeBytes(patch) }
        val outputFile = File(temporaryFolder.root, "many-output.bundle")

        BsdiffPatch.apply(baseFile, patchFile, outputFile)

        assertArrayEquals(expected, outputFile.readBytes())
        assertArrayEquals(expected, BsdiffPatch.apply(base, patch))

        outputFile.delete()
        patch[patch.size / 2] = (patch[patch.size / 2].toInt() xor 0x10).toByte()
        patchFile.writeBytes(patch)
        assertThrows(Exception::class.java) { BsdiffPatch.apply(baseFile, patchFile, outputFile) }
        assertFalse(outputFile.exists())
    }

    @Test
    fun `parallel bzip2 decoding matches the plain decoder`() {
        val random = Random(7)
        val content =
            ByteArrayOutputStream()
                .apply {
                    repeat(40) {
                        when (it % 3) {
                            0 -> write(ByteArray(random.nextInt(200_000)))
                            1 -> write(ByteArray(random.nextInt(90_000)).also(random::nextBytes))
                            else -> repeat(random.nextInt(9_000)) { line -> write("line $line\n".toByteArray()) }
                        }
                    }
                }.toByteArray()
        for (level in listOf(1, 3, 9)) {
            val compressed =
                ByteArrayOutputStream()
                    .also { output -> BZip2CompressorOutputStream(output, level).use { it.write(content) } }
                    .toByteArray()
            val prefix = ByteArray(24)
            val parallel = ParallelBzip2InputStream.open(prefix + compressed, prefix.size, threads = 3)
            assertNotNull(parallel)
            assertArrayEquals(content, parallel!!.use { it.readBytes() })
            // A stream cut short is left to the plain decoder, which reports it.
            assertNull(ParallelBzip2InputStream.open(compressed.copyOf(compressed.size - 5), 0, threads = 3))
        }
    }

    @Test
    fun `rejects invalid bsdiff patch`() {
        val base = "console.log(\"base bundle\");\n".toByteArray()
        val invalidPatch = "not-a-bsdiff-patch-with-header".toByteArray()

        assertThrows(IllegalArgumentException::class.java) {
            BsdiffPatch.apply(base, invalidPatch)
        }
    }

    companion object {
        const val MANY_BLOCK_PATCH_FIXTURE_BASE64 =
            "RU5EU0xFWS9CU0RJRkY0M8AnCQAAAAAAQlpoMTFBWSZTWQboghwAAAFIIW4Af+AIAEAAIACFBSqjGowTagUqowABprjSnnrbwoKj59lBUYKCo3KCo4KCo5KCo6KCo6KCo7KCo8KCozn+YoKyTKaysmZuHAB1KhAA/8BAAOCAGAUqhhM4qCo8VBUeqgqPqoKjCoKjKoKjSoKjaoKj9UFRxUFR0xQVkmU1kH9vDpAE4cCAB/4CAAcEAMApVDCZxUFR4qCo9VBUfKgqMVQVGVQVGlQVG1QVH6oKjioKjpigrJMprPwOHFOAYZb0EL+ACAA/8AQAIAAQADgphNNAaYgmqlGm1DQHqNsW8CCYxnlAgmwEE6AQTWQIJkCCdQIJvo7nB4NvJ6q91fKvtWqv3H8xQVkmU1lKRekZADfKwAB/ACAAUIYATVQNMJQJolAmyUCcJQJ0lAniUCYSgT5igrJMprKUi9IyAG+VgAD+AEAAoQwAmqgaYSgTRKBNkoE4SgTpKBPEoEwlAnzFBWSZTWR/cSjsAABPAAH8AIAAxDABSoGmE0TZOE6TxMJ8XckU4UJCBiJEJA=="
        const val BSDIFF_PATCH_FIXTURE_BASE64 =
            "RU5EU0xFWS9CU0RJRkY0Mx8AAAAAAAAAQlpoOTFBWSZTWb12MIEAAAB5gEQYAADQYQAIPsXOACAAIo0A0NAaNCgAGgZMgHAtYscVxxRtTt4nmaj70g4gQSF5+T4u5IpwoSF67GEC"
    }
}
