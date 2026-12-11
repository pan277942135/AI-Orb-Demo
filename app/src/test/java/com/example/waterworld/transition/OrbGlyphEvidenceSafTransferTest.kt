package com.example.waterworld.transition

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbGlyphEvidenceSafTransferTest {
    @Test
    fun writesAndReadsBackTheSameArchiveBytes() = withSource { source, bytes, sha ->
        val destination = ByteArrayOutputStream()
        val receipt = OrbGlyphEvidenceSafTransfer.transfer(
            source = source,
            expectedBytes = bytes.size.toLong(),
            expectedSha256 = sha,
            openOutput = { destination },
            openReadback = { ByteArrayInputStream(destination.toByteArray()) },
        )

        assertTrue(receipt.readbackVerified)
        assertEquals(bytes.size.toLong(), receipt.bytesWritten)
        assertEquals(sha, receipt.sha256)
        assertTrue(destination.toByteArray().contentEquals(bytes))
    }

    @Test
    fun writeFailureIsNotReportedAsSaved() = withSource { source, bytes, sha ->
        val failure = runCatching {
            OrbGlyphEvidenceSafTransfer.transfer(
                source = source,
                expectedBytes = bytes.size.toLong(),
                expectedSha256 = sha,
                openOutput = { throw IOException("provider rejected write") },
                openReadback = { null },
            )
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("provider rejected write", failure?.message)
    }

    @Test
    fun unreadableDestinationIsExplicitlyUnverified() = withSource { source, bytes, sha ->
        val destination = ByteArrayOutputStream()
        val receipt = OrbGlyphEvidenceSafTransfer.transfer(
            source = source,
            expectedBytes = bytes.size.toLong(),
            expectedSha256 = sha,
            openOutput = { destination },
            openReadback = { throw SecurityException("readback permission unavailable") },
        )

        assertFalse(receipt.readbackVerified)
        assertTrue(receipt.readbackError.orEmpty().contains("permission"))
    }

    @Test
    fun readableButChangedDestinationFailsVerification() = withSource { source, bytes, sha ->
        val destination = ByteArrayOutputStream()
        val failure = runCatching {
            OrbGlyphEvidenceSafTransfer.transfer(
                source = source,
                expectedBytes = bytes.size.toLong(),
                expectedSha256 = sha,
                openOutput = { destination },
                openReadback = { ByteArrayInputStream("different bytes".toByteArray()) },
            )
        }.exceptionOrNull()

        assertEquals("SAF_READBACK_MISMATCH", failure?.message)
    }

    private inline fun withSource(block: (File, ByteArray, String) -> Unit) {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-saf-transfer-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        val bytes = ByteArray(8193) { index -> (index % 251).toByte() }
        val source = File(directory, "attempt-export.zip").apply { writeBytes(bytes) }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        try {
            block(source, bytes, sha)
        } finally {
            directory.deleteRecursively()
        }
    }
}
