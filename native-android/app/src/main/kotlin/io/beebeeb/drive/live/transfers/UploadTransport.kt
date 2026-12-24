package io.beebeeb.drive.live.transfers

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import uniffi.beebeeb_uniffi.ChunkTransport

/**
 * Sends the encrypted chunks core prepared with OkHttp, at the address and with the headers core gives, each line of
 * the headers as `Name: value`. A failed request answers 0, which core reads as a failed chunk.
 */
internal class UploadTransport(private val base: String) : ChunkTransport {
    override fun uploadFile(location: String, headers: List<String>, bodyPath: String): UShort {
        val body = File(bodyPath)
        if (!body.isFile) return 0u
        val request = try {
            Request.Builder()
                .url(address(location))
                .put(body.asRequestBody(octets))
                .apply {
                    for (line in headers) {
                        val colon = line.indexOf(':')
                        if (colon <= 0) continue
                        val name = line.substring(0, colon).trim()
                        val value = line.substring(colon + 1).trim()
                        if (name.isNotEmpty()) addHeader(name, value)
                    }
                }
                .build()
        } catch (_: IllegalArgumentException) {
            return 0u
        }
        return try {
            client.newCall(request).execute().use { answer -> answer.code.toUShort() }
        } catch (_: IOException) {
            0u
        }
    }

    override fun downloadRange(location: String, start: ULong?, end: ULong?, maxBytes: ULong): ByteArray? = null

    override fun cancelBackground(tickets: List<String>): Boolean = false

    /** Stops what is on the wire now, for instance when the account signs out. */
    fun cancelAll() {
        client.dispatcher.cancelAll()
    }

    private fun address(location: String): String {
        if (location.startsWith("http://") || location.startsWith("https://")) return location
        return base.trimEnd('/') + "/" + location.trimStart('/')
    }

    companion object {
        private val octets = "application/octet-stream".toMediaType()

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
