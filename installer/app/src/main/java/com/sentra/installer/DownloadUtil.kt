package com.sentra.installer

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Streams an APK over HTTPS into `filesDir/apk/child.apk` and verifies its
 * SHA-256 (hex) digest BEFORE the caller is allowed to install it.
 *
 * Mirrors the Pinardin installer pipeline: validate the digest up front,
 * download to a `.part` file, hash while streaming, compare, then atomically
 * promote to `child.apk`.
 */
object DownloadUtil {
    const val APK_DIR = "apk"
    const val APK_FILE = "child.apk"
    private const val PART_FILE = "child.apk.part"
    private const val BUFFER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 60_000
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

    /** True when [value] is a well-formed 64-character hex SHA-256 digest. */
    fun isValidSha256Hex(value: String?): Boolean = value != null && SHA256_HEX.matches(value)

    /** The canonical install location: `filesDir/apk/child.apk`. */
    fun apkFile(context: Context): File = File(File(context.filesDir, APK_DIR), APK_FILE)

    /** Computes the lowercase hex SHA-256 of [file] (reads it from disk). */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    /** Re-verifies an already downloaded file against [expectedSha256Hex]. */
    fun verify(file: File, expectedSha256Hex: String): Boolean {
        if (!file.isFile || !isValidSha256Hex(expectedSha256Hex)) return false
        return sha256Hex(file).equals(expectedSha256Hex, ignoreCase = true)
    }

    /**
     * Downloads [url] to `filesDir/apk/child.apk`, verifying [expectedSha256Hex]
     * before returning. A mismatch deletes the partial file and throws
     * [SecurityException] - the caller must never install on failure.
     */
    @Throws(Exception::class)
    fun download(
        context: Context,
        url: String,
        expectedSha256Hex: String,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        if (!isValidSha256Hex(expectedSha256Hex)) {
            throw IllegalArgumentException("Expected SHA-256 must be 64 hex characters")
        }

        val directory = File(context.filesDir, APK_DIR).apply { mkdirs() }
        val part = File(directory, PART_FILE)
        if (part.exists()) part.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true

        var bytesRead = 0L
        try {
            connection.connect()
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IllegalStateException("Download failed: HTTP $responseCode")
            }
            val totalBytes = connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        bytesRead += read
                        onProgress(bytesRead, totalBytes)
                    }
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }

        val actual = digest.digest().toLowerHex()
        if (!actual.equals(expectedSha256Hex, ignoreCase = true)) {
            part.delete()
            throw SecurityException("SHA-256 mismatch: expected $expectedSha256Hex, got $actual")
        }

        val target = File(directory, APK_FILE)
        if (target.exists() && !target.delete()) {
            throw IllegalStateException("Could not replace $target")
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target
    }

    private fun ByteArray.toLowerHex(): String = joinToString(separator = "") { byte ->
        val value = byte.toInt() and 0xff
        val hex = Integer.toHexString(value)
        if (hex.length == 1) "0$hex" else hex
    }
}