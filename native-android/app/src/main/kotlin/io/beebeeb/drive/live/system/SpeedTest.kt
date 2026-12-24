package io.beebeeb.drive.live.system

import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.SpeedResult
import io.beebeeb.drive.core.SpeedResult.Phase
import io.beebeeb.drive.core.SpeedSummary
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.beebeeb_uniffi.AuthHttpRequest
import java.security.SecureRandom
import java.time.Instant
import kotlin.math.abs
import kotlin.math.max

/**
 * The speed test: 5 pings, download samples of 1, 5 and 20 MB, the same for upload when allowed, then eight rounds
 * of encrypting and decrypting 1 MB in core. Every request goes through core's door, so no token is held here.
 */
internal class SpeedTest(
    private val c: LiveContext,
    private val network: LocalNetwork,
    private val save: suspend (SpeedSummary) -> Unit,
) {
    private class TestRejected : Exception()

    fun run(includeUpload: Boolean): Flow<SpeedResult> = flow {
        val onMobile = network.onMobileData.value
        try {
            emit(SpeedResult(Phase.Connecting, progress = 0.0))

            val pings = mutableListOf<Double>()
            for (i in 1..5) {
                currentCoroutineContext().ensureActive()
                val (seconds, _) = timed(AuthHttpRequest("GET", "/health", null, true, null))
                pings.add(seconds * 1000.0)
                emit(SpeedResult(Phase.Latency, value = pings.average(), progress = i / 25.0, detail = "Ping $i/5"))
            }

            var download = 0.0
            val samples = listOf(1_000_000 to "1 MB", 5_000_000 to "5 MB", 20_000_000 to "20 MB")
            for ((index, sample) in samples.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (sample.first == 20_000_000 && download < 25_000_000.0 / 8.0) break
                val (seconds, _) = timed(AuthHttpRequest("GET", "/api/v1/speedtest?size=${sample.first}", null, true, null))
                download = sample.first / max(seconds, 0.001)
                emit(
                    SpeedResult(
                        Phase.Download,
                        value = download,
                        progress = 0.2 + 0.3 * ((index + 1) / 3.0),
                        detail = "Downloading ${sample.second} sample (${index + 1}/3)",
                    )
                )
            }

            var upload: Double? = null
            if (includeUpload && !onMobile) {
                for ((index, sample) in samples.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val body = "0".repeat(sample.first)
                    val (seconds, _) = timed(AuthHttpRequest("POST", "/api/v1/speedtest", body, true, null))
                    upload = sample.first / max(seconds, 0.001)
                    emit(
                        SpeedResult(
                            Phase.Upload,
                            value = upload,
                            progress = 0.5 + 0.3 * ((index + 1) / 3.0),
                            detail = "Uploading ${sample.second} sample (${index + 1}/3)",
                        )
                    )
                }
            }

            val encryption = encryptRound { emit(it) }
            save(
                SpeedSummary(
                    date = Instant.now(),
                    onWifi = !onMobile,
                    latency = pings.average(),
                    latencyMin = pings.minOrNull() ?: 0.0,
                    latencyMax = pings.maxOrNull() ?: 0.0,
                    jitter = jitterOf(pings),
                    download = download,
                    upload = upload,
                    encryption = encryption,
                )
            )
            emit(SpeedResult(Phase.Done, progress = 1.0))
        } catch (e: CancellationException) {
            throw e
        } catch (_: TestRejected) {
            emit(SpeedResult(Phase.Connecting, error = "Beebeeb didn't take the test."))
        } catch (e: DriveError) {
            val text = when (e.kind) {
                DriveError.Kind.Offline, DriveError.Kind.Unreachable -> "Beebeeb couldn't be reached."
                else -> "The test stopped before it finished."
            }
            emit(SpeedResult(Phase.Connecting, error = text))
        } catch (_: Exception) {
            emit(SpeedResult(Phase.Connecting, error = "The test stopped before it finished."))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun timed(request: AuthHttpRequest): Pair<Double, Int> {
        val started = System.nanoTime()
        val answer = c.http.send(request)
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
        if (answer.status.toInt() !in 200..299) throw TestRejected()
        return seconds to answer.status.toInt()
    }

    private suspend fun encryptRound(report: suspend (SpeedResult) -> Unit): Double {
        val master = withContext(c.io) { c.account.session()?.masterKey }
            ?: throw DriveError(DriveError.Kind.Locked, "Unlock Beebeeb first.", "locked")
        try {
            val size = 1 shl 20
            val random = SecureRandom()
            val fileId = ByteArray(16).also { random.nextBytes(it) }
            val started = System.nanoTime()
            var speed = 0.0
            val fileKey = c.core { master.deriveFileKey(fileId) }
            try {
                for (i in 1..8) {
                    currentCoroutineContext().ensureActive()
                    val plain = ByteArray(size).also { random.nextBytes(it) }
                    val encrypted = c.core { fileKey.encryptChunk(plain) }
                    val back = c.core { fileKey.decryptChunk(encrypted.nonce, encrypted.ciphertext) }
                    if (back.size != plain.size) {
                        throw DriveError(DriveError.Kind.Unreadable, "This couldn't be decrypted on this phone.", "crypto")
                    }
                    val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                    speed = (i.toDouble() * size) / max(seconds, 0.001)
                    report(
                        SpeedResult(
                            Phase.Encryption,
                            value = speed,
                            progress = 0.8 + 0.2 * (i / 8.0),
                        )
                    )
                }
            } finally {
                runCatching { fileKey.close() }
            }
            val seconds = (System.nanoTime() - started) / 1_000_000_000.0
            return (8.0 * size) / max(seconds, 0.001)
        } finally {
            runCatching { master.close() }
        }
    }

    private fun jitterOf(pings: List<Double>): Double {
        if (pings.size < 2) return 0.0
        var total = 0.0
        for (i in 1 until pings.size) total += abs(pings[i] - pings[i - 1])
        return total / (pings.size - 1)
    }
}
