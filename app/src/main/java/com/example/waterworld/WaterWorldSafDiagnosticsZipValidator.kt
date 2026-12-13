package com.example.waterworld

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Reopens a saved SAF archive, verifies the full byte stream, then walks every ZIP entry. */
internal object WaterWorldSafDiagnosticsZipValidator {
    private val REQUIRED_ENTRIES = setOf(
        "manifest.json", "runtime/session.json", "runtime/runtime_events.jsonl",
        "device/gpu_info.json", "device/gles_info.json", "renderer/render_config.json",
        "renderer/render_pass_metrics.csv", "renderer/frame_metrics.csv", "screenshots/status.json",
    )

    fun validate(
        openInputStream: () -> InputStream,
        expectedSessionId: String,
        expectedSha256: String,
    ): Int {
        val digest = MessageDigest.getInstance("SHA-256")
        openInputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        val reopenedSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        check(reopenedSha == expectedSha256) { "SAF_ARCHIVE_REOPEN_SHA256_MISMATCH" }

        val names = linkedSetOf<String>()
        var manifest: JSONObject? = null
        openInputStream().use { source ->
            ZipInputStream(source).use { zip ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    names += entry.name
                    if (entry.name == "manifest.json") {
                        val bytes = ByteArrayOutputStream()
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            bytes.write(buffer, 0, read)
                        }
                        manifest = JSONObject(bytes.toString(Charsets.UTF_8.name()))
                    } else {
                        while (true) {
                            if (zip.read(buffer) < 0) break
                        }
                    }
                    zip.closeEntry()
                }
            }
        }
        check(names.containsAll(REQUIRED_ENTRIES)) { "SAF_ARCHIVE_MISSING_ENTRIES:${REQUIRED_ENTRIES - names}" }
        check(manifest?.optString("session_id") == expectedSessionId) { "SAF_ARCHIVE_SESSION_MISMATCH" }
        return names.size
    }
}
