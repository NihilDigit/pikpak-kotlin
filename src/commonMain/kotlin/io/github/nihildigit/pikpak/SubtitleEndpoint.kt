package io.github.nihildigit.pikpak

import io.github.nihildigit.pikpak.internal.buildUrl
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.kotlincrypto.hash.sha1.SHA1

// The subsrelay AI subtitle protocol and /oracle/subtitle endpoint were first documented in
// tonyflux/pkp (https://github.com/tonyflux/pkp).

private const val ORACLE_SUBTITLE_PATH = "/oracle/subtitle"
private const val SUBSRELAY_NODE_PATH = "/subsrelay/v1/node"

/** Source values returned by `GET /oracle/subtitle`. */
object CloudSubtitleSource {
    const val UPLOADED = 0
    const val EXTRACTED = 1
    const val SPEECH = 2
}

/** One cloud subtitle entry returned by `GET /oracle/subtitle`. */
@Serializable
data class CloudSubtitle(
    val gcid: String = "",
    val url: String = "",
    /** Format extension without leading dot, e.g. `"srt"`, `"ass"`, `"ssa"`. */
    val ext: String = "",
    val name: String = "",
    /** Subtitle duration in milliseconds. */
    @SerialName("duration") val durationMs: Long = 0L,
    /** Language tags or track titles as reported by the server. */
    val languages: List<String> = emptyList(),
    /** One of [CloudSubtitleSource]. */
    val source: Int = 0,
    val score: Long = 0L,
)

/**
 * Queries PikPak's cloud subtitle index (`GET /oracle/subtitle`) for [gcid].
 *
 * When [durationSeconds] is positive it is sent as the `duration` query parameter.
 */
suspend fun PikPakClient.getCloudSubtitles(
    gcid: String,
    durationSeconds: Long = 0L,
): List<CloudSubtitle> {
    val canonical = gcid.canonicalGcid()
    require(canonical.isNotEmpty()) { "gcid must not be blank" }
    val query = buildMap {
        put("gcid", canonical)
        if (durationSeconds > 0L) put("duration", durationSeconds.toString())
    }
    val response = http.request(
        method = HttpMethod.Get,
        url = buildUrl(PikPakConstants.DRIVE_BASE, ORACLE_SUBTITLE_PATH, query),
        captchaAction = "GET:$ORACLE_SUBTITLE_PATH",
    )
    val obj = response as? JsonObject
        ?: throw PikPakException(-1, "oracle/subtitle: unexpected response shape")
    val code = (obj["code"] as? JsonPrimitive)?.intOrNull ?: 0
    if (code != 0) {
        val result = (obj["result"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        throw PikPakException(code, "oracle/subtitle: $result")
    }
    val data = obj["data"] as? JsonArray ?: return emptyList()
    return data.map { json.decodeFromJsonElement(CloudSubtitle.serializer(), it) }
}

/** Audio wire format expected by PikPak's `subsrelay` real-time AI subtitle service. */
object AiSubtitleAudioFormat {
    const val ENCODING = "pcm_s16le"
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    /** Recommended audio duration per binary frame, in milliseconds. */
    const val RECOMMENDED_FRAME_MS = 100
    /** Recommended playback lead-in so sentences arrive before they are spoken. */
    const val RECOMMENDED_LEAD_MS = 10_000L
}

/** Account AI subtitle allowance reported by `subsrelay`. [limitSeconds] and [usageSeconds] are in seconds. */
@Serializable
data class AiSubtitleQuota(
    val exceeded: Boolean = false,
    @SerialName("limit") val limitSeconds: Long = 0L,
    @SerialName("usage") val usageSeconds: Long = 0L,
    /** RFC 3339 timestamp of the next quota reset. */
    @SerialName("next_reset_time") val nextResetTime: String = "",
)

/** One target translation language supported by a `subsrelay` node. */
@Serializable
data class AiSubtitleLanguage(
    val code: String = "",
    val name: String = "",
)

/** Node assignment and account quota returned by `GET /subsrelay/v1/node`. */
@Serializable
data class AiSubtitleNode(
    val url: String = "",
    @SerialName("source_language") val sourceLanguage: String = "",
    @SerialName("supported_languages") val supportedLanguages: List<AiSubtitleLanguage> = emptyList(),
    val quota: AiSubtitleQuota? = null,
)

/** Parameters sent in the initial `start` message when opening an [AiSubtitleSession]. */
data class AiSubtitleStart(
    val gcid: String,
    val mediaId: String,
    val fileId: String,
    /** Target language code from [AiSubtitleNode.supportedLanguages], or empty for original speech. */
    val targetLanguage: String = "",
)

/** One caption cue emitted by `subsrelay`, positioned on the video's own timeline. */
data class AiSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val language: String = "",
)

/** Control messages that can be sent during an active [AiSubtitleSession]. */
enum class AiSubtitleControl(val wireValue: String) {
    /** Sent before streaming audio from a new timeline position. */
    SEEK("seek"),
    /** Sent when playback pauses. */
    PAUSE("pause"),
    /** Sent before resuming audio after a pause. */
    RESUME("resume"),
    /** Sent after the final audio chunk of the video. */
    FINALIZE("finalize"),
    /** Sent to end the session gracefully so the server releases the account's session slot. */
    STOP("stop"),
}

/** One server message received on an [AiSubtitleSession]. */
sealed interface AiSubtitleEvent {
    data class Cue(val cue: AiSubtitleCue) : AiSubtitleEvent
    data class Quota(val quota: AiSubtitleQuota) : AiSubtitleEvent
    data class Error(val code: String, val description: String = "") : AiSubtitleEvent {
        /** `soniox_unavailable` leaves the session open so subsequent audio can retry. */
        val isRecoverable: Boolean get() = code == "soniox_unavailable"
    }
    data class Stop(val reason: String = "") : AiSubtitleEvent {
        val isQuotaExceeded: Boolean get() = reason == "quota_exceeded"
    }
}

/** Thrown by [getAiSubtitleNode] when the account's AI subtitle quota for the current period is exhausted. */
class AiSubtitleQuotaExceededException(
    val node: AiSubtitleNode,
) : PikPakException(
    errorCode = -1,
    errorMessage = "subsrelay: usage quota used up",
    errorDescription = node.quota?.nextResetTime?.takeIf { it.isNotBlank() },
)

/**
 * Derives a distinct GCID for a non-primary audio track (`streamIndex`) so multiple audio
 * tracks of the same file do not collide in `subsrelay`'s per-GCID caption cache.
 */
fun aiSubtitleAudioTrackGcid(fileGcid: String, streamIndex: Int): String {
    val canonical = fileGcid.canonicalGcid()
    require(canonical.isNotEmpty()) { "fileGcid must not be blank" }
    val digest = SHA1().digest("$canonical/audio/$streamIndex".encodeToByteArray())
    return digest.toHex().uppercase()
}

/**
 * Discovers the `subsrelay` WebSocket node and account quota for [gcid]
 * (`GET /subsrelay/v1/node?gcid=<gcid>`).
 *
 * Throws [AiSubtitleQuotaExceededException] when [AiSubtitleQuota.exceeded] is true.
 */
suspend fun PikPakClient.getAiSubtitleNode(gcid: String): AiSubtitleNode {
    val canonical = gcid.canonicalGcid()
    require(canonical.isNotEmpty()) { "gcid must not be blank" }
    val response = http.request(
        method = HttpMethod.Get,
        url = buildUrl(PikPakConstants.DRIVE_BASE, SUBSRELAY_NODE_PATH, mapOf("gcid" to canonical)),
        captchaAction = "GET:$SUBSRELAY_NODE_PATH",
    )
    val node = json.decodeFromJsonElement(AiSubtitleNode.serializer(), response)
    if (node.quota?.exceeded == true) {
        throw AiSubtitleQuotaExceededException(node)
    }
    if (node.url.isBlank()) {
        throw PikPakException(-1, "subsrelay: no node for this video")
    }
    return node
}

/**
 * Opens a live `subsrelay` AI subtitle WebSocket session on [nodeUrl] and sends the `start` frame.
 *
 * The server allows one concurrent session per account; call [AiSubtitleSession.closeGracefully]
 * when finished so the server releases the slot before opening a replacement session.
 */
suspend fun PikPakClient.openAiSubtitleSession(
    nodeUrl: String,
    start: AiSubtitleStart,
): AiSubtitleSession {
    val validatedUrl = validateSubsrelayNodeUrl(nodeUrl)
    val current = state.session
    val session = if (current != null && current.isUsable()) current else login()
    val ws = wsClient.value
    val wsSession = ws.webSocketSession(validatedUrl) {
        header(HttpHeaders.Authorization, "Bearer ${session.accessToken}")
    }
    try {
        val startPayload = buildAiSubtitleStartJson(start)
        wsSession.send(Frame.Text(startPayload))
    } catch (t: Throwable) {
        runCatching { wsSession.close() }
        throw t
    }
    return AiSubtitleSession(wsSession, json)
}

/**
 * Convenience overload that resolves the `subsrelay` node for [AiSubtitleStart.gcid] via
 * [getAiSubtitleNode] and immediately opens an [AiSubtitleSession] on it.
 */
suspend fun PikPakClient.openAiSubtitleSession(
    start: AiSubtitleStart,
): Pair<AiSubtitleNode, AiSubtitleSession> {
    val node = getAiSubtitleNode(start.gcid)
    val session = openAiSubtitleSession(node.url, start)
    return node to session
}

/**
 * Live WebSocket session with PikPak's `subsrelay` real-time AI subtitle service.
 *
 * Callers stream 16 kHz mono signed 16-bit PCM via [trySendAudio] / [sendAudio] and consume
 * captions, quota updates and lifecycle signals from [events].
 */
class AiSubtitleSession internal constructor(
    private val ws: DefaultClientWebSocketSession,
    private val json: Json,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outbound = Channel<Frame>(OUTBOUND_QUEUE_CAPACITY)
    private val incomingEvents = Channel<AiSubtitleEvent>(INCOMING_EVENT_CAPACITY)
    private val finished = CompletableDeferred<Throwable?>()

    @Volatile
    private var closing = false

    @Volatile
    private var closed = false

    @Volatile
    private var queuedOutbound = 0

    /** Server messages in arrival order; closed when the WebSocket disconnects. */
    val events: ReceiveChannel<AiSubtitleEvent> get() = incomingEvents

    /** True once the underlying connection has ended or [close] / [closeGracefully] has begun. */
    val isClosed: Boolean get() = closed || closing

    init {
        scope.launch { readLoop() }
        scope.launch { writeLoop() }
    }

    /**
     * Enqueues a PCM audio frame whose first sample sits at [positionMs] of media time.
     *
     * Returns `false` without enqueuing when the outbound queue is at least half full (leaving
     * headroom so control frames never stall behind audio) or once the session is closed.
     */
    fun trySendAudio(positionMs: Long, pcm: ByteArray): Boolean {
        if (isClosed) return false
        if (queuedOutbound >= OUTBOUND_QUEUE_CAPACITY / 2) return false
        return enqueueFrame(Frame.Binary(fin = true, data = encodeAiSubtitleAudioFrame(positionMs, pcm)))
    }

    /** Suspends until the PCM audio frame at [positionMs] is enqueued for sending. */
    suspend fun sendAudio(positionMs: Long, pcm: ByteArray) {
        if (isClosed) return
        val frame = Frame.Binary(fin = true, data = encodeAiSubtitleAudioFrame(positionMs, pcm))
        queuedOutbound++
        try {
            outbound.send(frame)
        } catch (t: Throwable) {
            queuedOutbound = (queuedOutbound - 1).coerceAtLeast(0)
            throw t
        }
    }

    /** Non-blocking send for a session control message (`seek`, `pause`, `resume`, `finalize`, `stop`). */
    fun trySendControl(control: AiSubtitleControl): Boolean {
        if (closed) return false
        return enqueueFrame(Frame.Text(encodeAiSubtitleControl(control)))
    }

    /** Suspends until [control] is enqueued for sending. */
    suspend fun sendControl(control: AiSubtitleControl) {
        if (closed) return
        val frame = Frame.Text(encodeAiSubtitleControl(control))
        queuedOutbound++
        try {
            outbound.send(frame)
        } catch (t: Throwable) {
            queuedOutbound = (queuedOutbound - 1).coerceAtLeast(0)
            throw t
        }
    }

    /**
     * Waits until the WebSocket connection ends and returns the transport failure, or `null`
     * after a normal close or server-initiated stop.
     */
    suspend fun awaitClose(): Throwable? = finished.await()

    /**
     * Ends the session as `subsrelay` expects: sends `{"type":"stop"}` behind queued audio and
     * waits up to [timeout] for the server to close (freeing the account's session slot) before
     * forcing the socket closed.
     */
    suspend fun closeGracefully(timeout: Duration = 3.seconds) {
        if (!closing) {
            closing = true
            trySendControl(AiSubtitleControl.STOP)
        }
        withTimeoutOrNull(timeout) { finished.await() }
        forceClose()
    }

    override fun close() {
        closing = true
        scope.launch { forceClose() }
    }

    private fun enqueueFrame(frame: Frame): Boolean {
        val result = outbound.trySend(frame)
        if (result.isSuccess) {
            queuedOutbound++
            return true
        }
        return false
    }

    private suspend fun readLoop() {
        var failure: Throwable? = null
        try {
            for (frame in ws.incoming) {
                if (frame is Frame.Text) {
                    val event = parseAiSubtitleServerMessage(frame.readText(), json) ?: continue
                    incomingEvents.send(event)
                }
            }
        } catch (e: CancellationException) {
            if (!closing) failure = e
        } catch (t: Throwable) {
            if (!closing) failure = t
        } finally {
            closed = true
            outbound.close()
            incomingEvents.close()
            finished.complete(failure)
        }
    }

    private suspend fun writeLoop() {
        try {
            for (frame in outbound) {
                queuedOutbound = (queuedOutbound - 1).coerceAtLeast(0)
                withTimeout(WRITE_TIMEOUT) {
                    ws.send(frame)
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown.
        } catch (_: Throwable) {
            runCatching { ws.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "write failed")) }
        }
    }

    private suspend fun forceClose() {
        closed = true
        outbound.close()
        runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, "closed")) }
        finished.complete(null)
        incomingEvents.close()
        scope.cancel()
    }

    private companion object {
        const val OUTBOUND_QUEUE_CAPACITY = 256
        const val INCOMING_EVENT_CAPACITY = 64
        val WRITE_TIMEOUT: Duration = 10.seconds
    }
}

internal fun validateSubsrelayNodeUrl(raw: String, requireSecure: Boolean = true): String {
    val trimmed = raw.trim()
    val parsed = try {
        Url(trimmed)
    } catch (e: Exception) {
        throw PikPakException(-1, "subsrelay: bad node URL", errorDescription = trimmed, cause = e)
    }
    val scheme = parsed.protocol.name.lowercase()
    if (parsed.host.isBlank() || parsed.user != null || parsed.password != null ||
        scheme !in setOf("ws", "wss", "http", "https")
    ) {
        throw PikPakException(-1, "subsrelay: bad node URL", errorDescription = trimmed)
    }
    if (requireSecure && scheme != "wss" && scheme != "https") {
        throw PikPakException(-1, "subsrelay: HTTPS deployment requires an encrypted node", errorDescription = trimmed)
    }
    // Mirror of UploadEndpoint.normalizeOssEndpoint: api-drive.pikpakdrive.com and api-drive.pikpak.me
    // reflect their root into subsrelay URLs even though subsrelay.{pikpakdrive.com,pikpak.me} are NXDOMAIN.
    val brokenSuffix = BROKEN_SUBSRELAY_DOMAIN_SUFFIXES.firstOrNull { parsed.host.endsWith(it, ignoreCase = true) }
    if (brokenSuffix != null) {
        val fixedHost = parsed.host.dropLast(brokenSuffix.length) + "." + PikPakDomain.MYPIKPAK_COM.root
        return io.ktor.http.URLBuilder(parsed).apply { host = fixedHost }.buildString()
    }
    return trimmed
}

private val BROKEN_SUBSRELAY_DOMAIN_SUFFIXES = listOf(".pikpakdrive.com", ".pikpak.me")

internal fun buildAiSubtitleStartJson(start: AiSubtitleStart): String =
    buildJsonObject {
        put("type", "start")
        put("gcid", start.gcid.canonicalGcid())
        put("media_id", start.mediaId)
        put("file_id", start.fileId)
        put("target_language", start.targetLanguage)
        put("audio_format", AiSubtitleAudioFormat.ENCODING)
        put("sample_rate", AiSubtitleAudioFormat.SAMPLE_RATE)
        put("num_channels", AiSubtitleAudioFormat.CHANNELS)
    }.toString()

internal fun encodeAiSubtitleControl(control: AiSubtitleControl): String =
    """{"type":"${control.wireValue}"}"""

/**
 * Encodes one binary audio frame: 2-byte big-endian header length, UTF-8 JSON
 * `{"position_ms":<positionMs>}`, followed by raw PCM bytes.
 */
internal fun encodeAiSubtitleAudioFrame(positionMs: Long, pcm: ByteArray): ByteArray {
    val header = """{"position_ms":$positionMs}""".encodeToByteArray()
    require(header.size <= 0xFFFF) { "audio header too large: ${header.size}" }
    val frame = ByteArray(2 + header.size + pcm.size)
    frame[0] = ((header.size ushr 8) and 0xFF).toByte()
    frame[1] = (header.size and 0xFF).toByte()
    header.copyInto(frame, destinationOffset = 2)
    pcm.copyInto(frame, destinationOffset = 2 + header.size)
    return frame
}

internal fun parseAiSubtitleServerMessage(text: String, json: Json): AiSubtitleEvent? {
    val obj = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
    return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
        "tokens" -> {
            val tokens = (obj["tokens"] as? JsonArray) ?: return null
            if (tokens.isEmpty()) return null
            val sb = StringBuilder()
            var minStart = Long.MAX_VALUE
            var maxEnd = 0L
            var language = ""
            tokens.forEach { el ->
                val tok = el as? JsonObject ?: return@forEach
                sb.append(tok["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                val s = tok["start_ms"]?.jsonPrimitive?.longOrNull ?: 0L
                val e = tok["end_ms"]?.jsonPrimitive?.longOrNull ?: 0L
                if (s > 0L && s < minStart) minStart = s
                if (e > maxEnd) maxEnd = e
                if (language.isEmpty()) {
                    language = tok["language"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }
            }
            val firstStart = if (minStart == Long.MAX_VALUE) 0L else minStart
            val lastEnd = maxOf(maxEnd, firstStart)
            val combined = sb.toString().trim()
            if (combined.isEmpty()) return null
            AiSubtitleEvent.Cue(
                AiSubtitleCue(
                    startMs = firstStart,
                    endMs = lastEnd,
                    text = combined,
                    language = language,
                ),
            )
        }
        "quota" -> {
            val quotaObj = obj["quota"] as? JsonObject ?: return null
            AiSubtitleEvent.Quota(
                AiSubtitleQuota(
                    exceeded = quotaObj["exceeded"]?.jsonPrimitive?.booleanOrNull ?: false,
                    limitSeconds = quotaObj["limit"]?.jsonPrimitive?.longOrNull ?: 0L,
                    usageSeconds = quotaObj["usage"]?.jsonPrimitive?.longOrNull ?: 0L,
                    nextResetTime = quotaObj["next_reset_time"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                ),
            )
        }
        "stop" -> AiSubtitleEvent.Stop(
            reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
        "error" -> AiSubtitleEvent.Error(
            code = obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            description = obj["error_description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
        else -> null
    }
}
