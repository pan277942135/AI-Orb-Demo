package com.example.waterworld.transition

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal data class OrbGlyphEvidenceSafTransferReceipt(
    val bytesWritten: Long,
    val sha256: String,
    val readbackVerified: Boolean,
    val readbackError: String? = null,
)

/** Performs the SAF byte transfer and optional destination readback. Call only from a worker thread. */
internal object OrbGlyphEvidenceSafTransfer {
    fun transfer(
        source: File,
        expectedBytes: Long,
        expectedSha256: String,
        openOutput: () -> OutputStream?,
        openReadback: () -> InputStream?,
    ): OrbGlyphEvidenceSafTransferReceipt {
        require(source.isFile) { "LOCAL_ARCHIVE_MISSING" }
        val actualSourceBytes = source.length()
        val actualSourceSha = sha256(source)
        require(expectedBytes <= 0L || actualSourceBytes == expectedBytes) { "LOCAL_ARCHIVE_SIZE_CHANGED" }
        require(expectedSha256.isBlank() || actualSourceSha == expectedSha256) { "LOCAL_ARCHIVE_SHA256_CHANGED" }

        val output = openOutput() ?: throw IllegalStateException("SAF_OUTPUT_STREAM_UNAVAILABLE")
        val copiedDigest = MessageDigest.getInstance("SHA-256")
        var copiedBytes = 0L
        output.use { out ->
            FileInputStream(source).use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    copiedDigest.update(buffer, 0, count)
                    copiedBytes += count
                }
            }
            out.flush()
        }
        val copiedSha = copiedDigest.digest().toHex()
        require(copiedBytes == actualSourceBytes && copiedSha == actualSourceSha) { "SAF_WRITE_COPY_MISMATCH" }

        val readbackResult = runCatching { openReadback() }
        val readback = readbackResult.getOrNull()
            ?: return OrbGlyphEvidenceSafTransferReceipt(
                bytesWritten = copiedBytes,
                sha256 = copiedSha,
                readbackVerified = false,
                readbackError = readbackResult.exceptionOrNull()?.message ?: "SAF_PROVIDER_NOT_READABLE",
            )
        val readbackDigest = MessageDigest.getInstance("SHA-256")
        var readbackBytes = 0L
        readback.use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                readbackDigest.update(buffer, 0, count)
                readbackBytes += count
            }
        }
        val readbackSha = readbackDigest.digest().toHex()
        require(readbackBytes == actualSourceBytes && readbackSha == actualSourceSha) { "SAF_READBACK_MISMATCH" }
        return OrbGlyphEvidenceSafTransferReceipt(
            bytesWritten = copiedBytes,
            sha256 = copiedSha,
            readbackVerified = true,
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
