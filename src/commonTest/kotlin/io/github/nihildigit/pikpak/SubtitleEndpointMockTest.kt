package io.github.nihildigit.pikpak

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleEndpointMockTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `getCloudSubtitles parses entries and sends gcid with optional duration`() = runBlocking {
        var seenPath = ""
        var seenGcid: String? = null
        var seenDuration: String? = null
        val client = clientWithAuth { req ->
            seenPath = req.url.encodedPath
            seenGcid = req.url.parameters["gcid"]
            seenDuration = req.url.parameters["duration"]
            respondJson(
                """{
                  "code": 0,
                  "result": "ok",
                  "data": [
                    {
                      "gcid": "SUB1",
                      "url": "https://cdn.example/sub1.srt",
                      "ext": "srt",
                      "name": "English",
                      "duration": 1440000,
                      "languages": ["eng"],
                      "source": 1,
                      "score": 95
                    }
                  ]
                }""",
            )
        }

        val subs = client.getCloudSubtitles("abcdef0123456789abcdef0123456789abcdef01", durationSeconds = 1440L)

        assertEquals("/oracle/subtitle", seenPath)
        assertEquals("ABCDEF0123456789ABCDEF0123456789ABCDEF01", seenGcid)
        assertEquals("1440", seenDuration)
        assertEquals(1, subs.size)
        val sub = subs.single()
        assertEquals("SUB1", sub.gcid)
        assertEquals("https://cdn.example/sub1.srt", sub.url)
        assertEquals("srt", sub.ext)
        assertEquals(1440000L, sub.durationMs)
        assertEquals(listOf("eng"), sub.languages)
        assertEquals(CloudSubtitleSource.EXTRACTED, sub.source)
        assertEquals(95L, sub.score)
        client.close()
    }

    @Test
    fun `getCloudSubtitles omits duration when zero and throws on non-zero code`() = runBlocking {
        var seenDuration: String? = "unset"
        val client = clientWithAuth { req ->
            seenDuration = req.url.parameters["duration"]
            respondJson("""{"code": 500, "result": "backend error", "data": []}""")
        }

        val ex = assertFailsWith<PikPakException> {
            client.getCloudSubtitles("ABCDEF0123456789ABCDEF0123456789ABCDEF01")
        }
        assertNull(seenDuration)
        assertEquals(500, ex.errorCode)
        client.close()
    }

    @Test
    fun `getAiSubtitleNode decodes node metadata and quota`() = runBlocking {
        var seenHost = ""
        var seenPath = ""
        var seenGcid: String? = null
        val client = clientWithAuth(domain = PikPakDomain.MYPIKPAK_NET) { req ->
            seenHost = req.url.host
            seenPath = req.url.encodedPath
            seenGcid = req.url.parameters["gcid"]
            respondJson(
                """{
                  "url": "wss://node-sg.subsrelay.example/ws",
                  "source_language": "ja",
                  "supported_languages": [
                    {"code": "zh", "name": "Chinese"},
                    {"code": "en", "name": "English"}
                  ],
                  "quota": {
                    "exceeded": false,
                    "limit": 3600,
                    "usage": 120,
                    "next_reset_time": "2026-12-01T00:00:00Z"
                  }
                }""",
            )
        }

        val node = client.getAiSubtitleNode("abcdef0123456789abcdef0123456789abcdef01")

        assertEquals("api-drive.mypikpak.net", seenHost)
        assertEquals("/subsrelay/v1/node", seenPath)
        assertEquals("ABCDEF0123456789ABCDEF0123456789ABCDEF01", seenGcid)
        assertEquals("wss://node-sg.subsrelay.example/ws", node.url)
        assertEquals("ja", node.sourceLanguage)
        assertEquals(2, node.supportedLanguages.size)
        assertEquals("zh", node.supportedLanguages[0].code)
        assertEquals(3600L, node.quota?.limitSeconds)
        assertEquals(120L, node.quota?.usageSeconds)
        assertEquals("2026-12-01T00:00:00Z", node.quota?.nextResetTime)
        client.close()
    }

    @Test
    fun `getAiSubtitleNode throws AiSubtitleQuotaExceededException when quota is exhausted`() = runBlocking {
        val client = clientWithAuth {
            respondJson(
                """{
                  "url": "wss://node-sg.subsrelay.example/ws",
                  "quota": {
                    "exceeded": true,
                    "limit": 3600,
                    "usage": 3600,
                    "next_reset_time": "2026-12-01T00:00:00Z"
                  }
                }""",
            )
        }

        val ex = assertFailsWith<AiSubtitleQuotaExceededException> {
            client.getAiSubtitleNode("ABCDEF0123456789ABCDEF0123456789ABCDEF01")
        }
        assertTrue(ex.node.quota?.exceeded == true)
        assertEquals("2026-12-01T00:00:00Z", ex.node.quota.nextResetTime)
        client.close()
    }

    @Test
    fun `validateSubsrelayNodeUrl enforces scheme and rejects credentials`() {
        assertEquals("wss://node.example/ws", validateSubsrelayNodeUrl("wss://node.example/ws"))
        assertEquals("https://node.example/ws", validateSubsrelayNodeUrl("https://node.example/ws"))
        assertEquals(
            "wss://subsrelay.mypikpak.com/v1/ws?token=abc",
            validateSubsrelayNodeUrl("wss://subsrelay.pikpakdrive.com/v1/ws?token=abc"),
        )
        assertEquals(
            "wss://subsrelay.mypikpak.com/v1/ws?token=abc",
            validateSubsrelayNodeUrl("wss://subsrelay.pikpak.me/v1/ws?token=abc"),
        )
        assertFailsWith<PikPakException> { validateSubsrelayNodeUrl("ws://node.example/ws") }
        assertFailsWith<PikPakException> { validateSubsrelayNodeUrl("wss://user:pass@node.example/ws") }
        assertFailsWith<PikPakException> { validateSubsrelayNodeUrl("ftp://node.example/ws") }
    }

    @Test
    fun `start frame, control frame and binary audio frame match subsrelay wire format`() {
        val startObj = json.parseToJsonElement(
            buildAiSubtitleStartJson(
                AiSubtitleStart(
                    gcid = "abcdef0123456789abcdef0123456789abcdef01",
                    mediaId = "M1",
                    fileId = "F1",
                    targetLanguage = "zh",
                ),
            ),
        ).jsonObject
        assertEquals("start", startObj["type"]?.jsonPrimitive?.content)
        assertEquals("ABCDEF0123456789ABCDEF0123456789ABCDEF01", startObj["gcid"]?.jsonPrimitive?.content)
        assertEquals("M1", startObj["media_id"]?.jsonPrimitive?.content)
        assertEquals("F1", startObj["file_id"]?.jsonPrimitive?.content)
        assertEquals("zh", startObj["target_language"]?.jsonPrimitive?.content)
        assertEquals("pcm_s16le", startObj["audio_format"]?.jsonPrimitive?.content)
        assertEquals(16_000, startObj["sample_rate"]?.jsonPrimitive?.int)
        assertEquals(1, startObj["num_channels"]?.jsonPrimitive?.int)

        assertEquals("""{"type":"seek"}""", encodeAiSubtitleControl(AiSubtitleControl.SEEK))
        assertEquals("""{"type":"stop"}""", encodeAiSubtitleControl(AiSubtitleControl.STOP))

        val pcm = byteArrayOf(1, 2, 3, 4)
        val frame = encodeAiSubtitleAudioFrame(12_345L, pcm)
        val expectedHeader = """{"position_ms":12345}""".encodeToByteArray()
        val headerLen = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
        assertEquals(expectedHeader.size, headerLen)
        assertContentEquals(expectedHeader, frame.copyOfRange(2, 2 + headerLen))
        assertContentEquals(pcm, frame.copyOfRange(2 + headerLen, frame.size))
    }

    @Test
    fun `parseAiSubtitleServerMessage handles tokens, quota, stop, error and ignores blanks`() {
        val cueEvent = assertIs<AiSubtitleEvent.Cue>(
            parseAiSubtitleServerMessage(
                """{"type":"tokens","tokens":[
                  {"text":"Hello ","start_ms":1000,"end_ms":1500,"language":"en"},
                  {"text":"world","start_ms":1500,"end_ms":2200,"language":"en"}
                ]}""",
                json,
            ),
        )
        assertEquals(1000L, cueEvent.cue.startMs)
        assertEquals(2200L, cueEvent.cue.endMs)
        assertEquals("Hello world", cueEvent.cue.text)
        assertEquals("en", cueEvent.cue.language)

        // Trailing punctuation token without end_ms must not collapse cue duration to 0
        val punctCue = assertIs<AiSubtitleEvent.Cue>(
            parseAiSubtitleServerMessage(
                """{"type":"tokens","tokens":[
                  {"text":"こんにちは","start_ms":3000,"end_ms":4500,"language":"ja"},
                  {"text":"。"}
                ]}""",
                json,
            ),
        )
        assertEquals(3000L, punctCue.cue.startMs)
        assertEquals(4500L, punctCue.cue.endMs)
        assertEquals("こんにちは。", punctCue.cue.text)

        assertNull(parseAiSubtitleServerMessage("""{"type":"tokens","tokens":[{"text":"   ","start_ms":1,"end_ms":2}]}""", json))

        val quotaEvent = assertIs<AiSubtitleEvent.Quota>(
            parseAiSubtitleServerMessage(
                """{"type":"quota","quota":{"exceeded":false,"limit":3600,"usage":600,"next_reset_time":"2026-12-01T00:00:00Z"}}""",
                json,
            ),
        )
        assertEquals(600L, quotaEvent.quota.usageSeconds)

        val stopEvent = assertIs<AiSubtitleEvent.Stop>(
            parseAiSubtitleServerMessage("""{"type":"stop","reason":"quota_exceeded"}""", json),
        )
        assertTrue(stopEvent.isQuotaExceeded)

        val recoverable = assertIs<AiSubtitleEvent.Error>(
            parseAiSubtitleServerMessage("""{"type":"error","error":"soniox_unavailable","error_description":"busy"}""", json),
        )
        assertTrue(recoverable.isRecoverable)

        val fatal = assertIs<AiSubtitleEvent.Error>(
            parseAiSubtitleServerMessage("""{"type":"error","error":"unauthorized","error_description":"bad token"}""", json),
        )
        assertFalse(fatal.isRecoverable)

        assertNull(parseAiSubtitleServerMessage("not-json", json))
    }

    @Test
    fun `aiSubtitleAudioTrackGcid derives distinct uppercase SHA-1 per stream`() {
        val base = "ABCDEF0123456789ABCDEF0123456789ABCDEF01"
        val track1 = aiSubtitleAudioTrackGcid(base, 1)
        val track2 = aiSubtitleAudioTrackGcid(base, 2)
        assertEquals(40, track1.length)
        assertEquals(track1, track1.uppercase())
        assertNotEquals(base, track1)
        assertNotEquals(track1, track2)
        assertEquals(track1, aiSubtitleAudioTrackGcid(base.lowercase(), 1))
    }

    private fun clientWithAuth(
        domain: PikPakDomain = PikPakDomain.MYPIKPAK_COM,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): PikPakClient {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/v1/shield/captcha/init") -> respondJson("""{"captcha_token":"CAP"}""")
                path.endsWith("/v1/auth/signin") -> respondJson(
                    """{"access_token":"AT","refresh_token":"RT","sub":"UID","expires_in":3600}""",
                )
                else -> handler(req)
            }
        }
        return PikPakClient(
            account = "mock@x",
            password = "pw",
            sessionStore = InMemorySessionStore(),
            rateLimiter = RateLimiter.unlimited(),
            httpClient = HttpClient(engine),
            domain = domain,
        )
    }

    private fun MockRequestHandleScope.respondJson(body: String) = respond(
        content = ByteReadChannel(body),
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )
}
