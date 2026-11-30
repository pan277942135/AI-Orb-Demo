package com.example.waterworld.transition

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Packages one transition's runtime evidence without including a copy of the ZIP inside itself. */
internal object OrbGlyphEvidenceExporter {
    fun createSha256Manifest(directory: File): File {
        val manifest = File(directory, "orb_glyph_evidence_sha256.txt")
        val files = directory.walkTopDown()
            .filter { it.isFile && it != manifest && !it.name.endsWith(".zip", ignoreCase = true) }
            .sortedBy { it.relativeTo(directory).path }
        manifest.bufferedWriter().use { writer ->
            files.forEach { file ->
                writer.append(sha256(file)).append("  ").append(file.relativeTo(directory).path).append('\n')
            }
        }
        return manifest
    }

    fun createZip(directory: File): File {
        require(directory.isDirectory) { "OrbGlyph evidence directory is missing: ${directory.path}" }
        createSha256Manifest(directory)
        val zip = File(directory.parentFile ?: directory, "${directory.name}_Evidence.zip")
        ZipOutputStream(FileOutputStream(zip)).use { output ->
            val buffer = ByteArray(16 * 1024)
            directory.walkTopDown()
                .filter { it.isFile && !it.name.endsWith(".zip", ignoreCase = true) }
                .sortedBy { it.relativeTo(directory).path }
                .forEach { file ->
                    output.putNextEntry(ZipEntry(file.relativeTo(directory).path.replace(File.separatorChar, '/')))
                    FileInputStream(file).use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                    output.closeEntry()
                }
        }
        return zip
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
