package com.music.spotui.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The refreshed ladder's identities, pinned against the table they were
 * taken from: yt-dlp's INNERTUBE_CLIENTS (yt_dlp/extractor/youtube/_base.py,
 * yt-dlp 2026.08.19) — client names, versions, user agents, context fields
 * and the X-YouTube-Client-Name header numbers. The v37/v38 ladder sent
 * January-2024 identities (ANDROID 19.09.37, IOS 19.09.3, WEB
 * 2.20240111.09.00, agents to match) and a phone's readout showed YouTube
 * refusing them with HTTP 400 — the request shape itself rejected. If
 * YouTube refuses a rung again, this test is what says the rung still
 * sends what the maintained clients send, so the refusal is YouTube's
 * posture and not another stale identity.
 */
class YoutubeLadderRefreshTest {

    private fun client(label: String): YoutubeInnertube.Client =
        YoutubeInnertube.clients().first { it.label == label }

    @Test fun theLadderKeepsItsOrderAndGainsTheNewRungsAfterIt() {
        assertEquals(
            listOf(
                "ANDROID", "ANDROID_VR", "IOS", "WEB_EMBEDDED_PLAYER", "WEB",
                "VISIONOS", "TVHTML5", "WEB_REMIX",
            ),
            YoutubeInnertube.clients().map { it.label },
        )
    }

    @Test fun clientVersionsAreYtDlpsCurrentOnes() {
        fun version(label: String) = client(label).clientJson.getString("clientVersion")
        assertEquals("21.26.364", version("ANDROID"))
        assertEquals("1.65.10", version("ANDROID_VR"))
        assertEquals("21.26.4", version("IOS"))
        assertEquals("2.20260708.00.00", version("WEB_EMBEDDED_PLAYER"))
        assertEquals("2.20260708.00.00", version("WEB"))
        assertEquals("1.02", version("VISIONOS"))
        assertEquals("7.20260707.07.00", version("TVHTML5"))
        assertEquals("1.20260707.12.00", version("WEB_REMIX"))
    }

    @Test fun clientNameHeaderNumbersAreYtDlps() {
        fun header(label: String) = client(label).clientNameHeader
        assertEquals("3", header("ANDROID"))
        assertEquals("28", header("ANDROID_VR"))
        assertEquals("5", header("IOS"))
        assertEquals("56", header("WEB_EMBEDDED_PLAYER"))
        assertEquals("1", header("WEB"))
        assertEquals("101", header("VISIONOS"))
        assertEquals("7", header("TVHTML5"))
        assertEquals("67", header("WEB_REMIX"))
    }

    @Test fun theMusicClientIsAskedOnTheMusicHost() {
        assertEquals("music.youtube.com", client("WEB_REMIX").host)
        assertTrue(YoutubeInnertube.clients().filter { it.label != "WEB_REMIX" }
            .all { it.host == "www.youtube.com" })
    }

    @Test fun androidContextCarriesWhatYtDlpSends() {
        val c = client("ANDROID")
        val ctx = c.clientJson
        assertEquals("ANDROID", ctx.getString("clientName"))
        // The agent travels inside the context as well as the header.
        assertEquals(c.ua, ctx.getString("userAgent"))
        assertTrue(c.ua.startsWith("com.google.android.youtube/21.26.364"))
        assertEquals(30, ctx.getInt("androidSdkVersion"))
        assertEquals("Android", ctx.getString("osName"))
        assertEquals("11", ctx.getString("osVersion"))
        // The tail yt-dlp enforces on every context.
        assertEquals("en", ctx.getString("hl"))
        assertEquals("UTC", ctx.getString("timeZone"))
        assertEquals(0, ctx.getInt("utcOffsetMinutes"))
    }

    @Test fun iosAndVisionContextsCarryTheirDevices() {
        val ios = client("IOS").clientJson
        assertEquals("Apple", ios.getString("deviceMake"))
        assertEquals("iPhone16,2", ios.getString("deviceModel"))
        assertEquals("iPhone", ios.getString("osName"))
        assertEquals("18.3.2.22D82", ios.getString("osVersion"))
        val vision = client("VISIONOS").clientJson
        assertEquals("Apple", vision.getString("deviceMake"))
        assertEquals("RealityDevice17,1", vision.getString("deviceModel"))
        assertEquals("visionOS", vision.getString("osName"))
    }

    @Test fun requestBodyShape() {
        val body = YoutubeInnertube.requestBody(client("ANDROID"), "jkd_EW-0IE0")
        assertEquals("jkd_EW-0IE0", body.getString("videoId"))
        assertTrue(body.getBoolean("racyCheckOk"))
        assertTrue(body.getBoolean("contentCheckOk"))
        assertEquals(
            "ANDROID",
            body.getJSONObject("context").getJSONObject("client").getString("clientName"),
        )
        // Only the embedded rung carries the third-party embed context.
        assertFalse(body.getJSONObject("context").has("thirdParty"))
        val embedded = YoutubeInnertube.requestBody(client("WEB_EMBEDDED_PLAYER"), "jkd_EW-0IE0")
        assertEquals(
            "https://www.youtube.com",
            embedded.getJSONObject("context").getJSONObject("thirdParty").getString("embedUrl"),
        )
    }

    @Test fun requestHeadersNameTheClient() {
        val headers = YoutubeInnertube.requestHeaders(client("TVHTML5"))
        assertEquals("7", headers["X-YouTube-Client-Name"])
        assertEquals("7.20260707.07.00", headers["X-YouTube-Client-Version"])
        assertEquals("https://www.youtube.com", headers["Origin"])
        assertEquals(client("TVHTML5").ua, headers["User-Agent"])
        val music = YoutubeInnertube.requestHeaders(client("WEB_REMIX"))
        assertEquals("https://music.youtube.com", music["Origin"])
    }

    /** A TV/VISIONOS-shaped answer: the audio sits in `formats`, not `adaptiveFormats`. */
    @Test fun aDirectAudioInPlainFormatsIsPicked() {
        val info = YoutubeInnertube.parsePlayer(
            JSONObject(
                """
                {"playabilityStatus": {"status": "OK"},
                 "videoDetails": {"title": "T", "author": "A", "lengthSeconds": "2127",
                   "shortDescription": "0:00 - cry | Cigarettes After Sex"},
                 "streamingData": {"formats": [
                   {"itag": 18, "mimeType": "video/mp4", "bitrate": 512000,
                    "url": "https://example.invalid/muxed"},
                   {"itag": 140, "mimeType": "audio/mp4", "bitrate": 128000,
                    "contentLength": "3400000", "url": "https://example.invalid/audio"}]}}
                """.trimIndent(),
            ),
        )
        assertEquals(140, info.audio?.itag)
        assertEquals("https://example.invalid/audio", info.audio?.url)
        assertFalse(info.cipherOnly)
    }
}
