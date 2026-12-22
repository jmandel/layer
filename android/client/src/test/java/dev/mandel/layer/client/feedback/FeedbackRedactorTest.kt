package dev.mandel.layer.client.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class FeedbackRedactorTest {
    private fun assertRedacted(input: String, secretSubstrings: List<String>, mustKeep: List<String> = emptyList()) {
        val out = FeedbackRedactor.redactLogs(input)
        for (secret in secretSubstrings) {
            assertFalse("Expected secret '$secret' to be removed from: $out", out.contains(secret))
        }
        for (keep in mustKeep) {
            assertTrue("Expected '$keep' to survive in: $out", out.contains(keep))
        }
        // Idempotency check on every vector.
        assertEquals("Redaction must be idempotent", out, FeedbackRedactor.redactLogs(out))
    }

    @Test
    fun redactsHeadersAndAuthSchemes() {
        val bearer = "abc" + ".def" + ".ghi123456"
        assertRedacted("Authorization: Bearer $bearer", listOf(bearer), listOf("Authorization: <redacted>"))
        val bareToken = "abcdefgh" + "12345678"
        assertRedacted("sending Bearer $bareToken ok", listOf(bareToken), listOf("sending Bearer <redacted> ok"))
        val basic = "dXNlcjp" + "wYXNz"
        assertRedacted("Proxy-Authorization: Basic $basic", listOf(basic), listOf("Proxy-Authorization: <redacted>"))
        assertRedacted("Cookie: auth_token=aa11bb; ct0=cc22dd", listOf("aa11bb", "cc22dd"), listOf("Cookie: <redacted>"))
        assertRedacted("Set-Cookie: sid=secret999; HttpOnly", listOf("secret999"), listOf("Set-Cookie: <redacted>"))
        assertRedacted("X-Api-Key: mykey12345", listOf("mykey12345"), listOf("X-Api-Key: <redacted>"))
        assertRedacted("X-Layer-Sig: sigdata999", listOf("sigdata999"), listOf("X-Layer-Sig: <redacted>"))
    }

    @Test
    fun redactsKnownTokenFormats() {
        val jwt3 = "eyJ" + "hbGciOiJIUzI1NiJ9." + "eyJzdWIiOiIxMjM0NTY3ODkwIn0." + "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        val jwtEmptySig = "eyJ" + "hbGciOiJub25lIn0." + "eyJzdWIiOiIxMjM0NTY3ODkwIn0."
        val openai = "sk-" + "proj-" + "abcdef1234567890ABCD"
        val openrouter = "sk-" + "or-v1-" + "1234567890abcdef1234"
        val anthropic = "sk-" + "ant-api03-" + "abcdef1234567890"
        val ghClassic = "ghp_" + "1234567890abcdefABCDEF1234"
        val ghFine = "github_pat_" + "11AABBCCDD_1234567890abcdef"
        val awsAkia = "AKIA" + "IOSFODNN7EXAMPLE"
        val awsAsia = "ASIA" + "IOSFODNN7EXAMPLE"
        val awsSecret = "wJalrXUtnFEMI/" + "K7MDENG/bPxRfiCYEXAMPLEKEY"
        val gApi = "AIza" + "SyDaGmWKa4JsXZ-HjGw7ISLn_3namBGewQe"
        val gOauth = "ya29." + "a0AfH6SMBx1234567890abcdef"
        val gRefresh = "1//" + "04abcdef1234567890GHIJKL"
        val slack = "xoxb-" + "1234567890-abcdef123456"
        val gitlab = "glpat-" + "abcdef1234567890xy"
        val tailscale = "tskey-" + "auth-k1234567890CNTRL"
        val ageKey = "AGE-SECRET-KEY-1" + "QQQQQQQQQQQQQQQQQQQQQQQQQQQQQQ"

        assertRedacted("jwt=$jwt3", listOf(jwt3), listOf("<redacted>"))
        assertRedacted("got $jwt3 ok", listOf(jwt3), listOf("got <token> ok"))
        assertRedacted("got $jwtEmptySig ok", listOf(jwtEmptySig), listOf("got <token> ok"))
        assertRedacted("k $openai $openrouter $anthropic", listOf(openai, openrouter, anthropic), listOf("<token>"))
        assertRedacted("gh $ghClassic $ghFine", listOf(ghClassic, ghFine), listOf("<token>"))
        assertRedacted("aws $awsAkia $awsAsia aws_secret_access_key=$awsSecret", listOf(awsAkia, awsAsia, awsSecret))
        assertRedacted("g $gApi $gOauth $gRefresh", listOf(gApi, gOauth, gRefresh), listOf("<token>"))
        assertRedacted("other $slack $gitlab $tailscale $ageKey", listOf(slack, gitlab, tailscale, ageKey), listOf("<token>"))
    }

    @Test
    fun redactsUrlsQueriesUserinfoAndPrivateFeedPaths() {
        val s3 = "https://bucket.s3.amazonaws.com/audio/ep1.mp3?X-Amz-Signature=deadbeef&X-Amz-Credential=abc&X-Amz-Security-Token=xyz"
        assertRedacted(s3, listOf("deadbeef", "X-Amz-Signature", "xyz"), listOf("https://bucket.s3.amazonaws.com/audio/ep1.mp3"))

        val gcs = "https://storage.googleapis.com/b/f.mp3?X-Goog-Signature=1234567890abcdef"
        assertRedacted(gcs, listOf("1234567890abcdef", "X-Goog-Signature"), listOf("https://storage.googleapis.com/b/f.mp3"))

        val azure = "https://acct.blob.core.windows.net/c/ep.mp3?sig=secret12345&se=2026"
        assertRedacted(azure, listOf("secret12345", "sig="), listOf("https://acct.blob.core.windows.net/c/ep.mp3"))

        assertRedacted("https://user:pw@host.example/feed.xml", listOf("user:pw"), listOf("https://host.example/feed.xml"))

        val feedTok = "a1b2c3d4e5f6g7h8i9j0k1l2"
        assertRedacted("https://host.example/rss/$feedTok/feed.xml", listOf(feedTok), listOf("https://host.example/rss/<id>/feed.xml"))

        val cb = "https://app.example/callback?code=oauthcode123&state=st456#access_token=fragsecret"
        assertRedacted(cb, listOf("oauthcode123", "fragsecret", "st456"), listOf("https://app.example/callback"))

        assertRedacted("otpauth://totp/Acme:me?secret=JBSWY3DPEHPK3PXP", listOf("JBSWY3DPEHPK3PXP"), listOf("otpauth://<redacted>"))
        assertRedacted("layer://join?pinned=abc&peers=https://x", listOf("pinned=abc"), listOf("layer://<redacted>"))
    }

    @Test
    fun redactsKeyValuesPemPiiAndOpaqueFallback() {
        assertRedacted(
            """{"access_token":"supersecret","expires_in":3600}""",
            listOf("supersecret"),
            listOf(""""access_token":"<redacted>"""", """"expires_in":3600"""),
        )
        assertRedacted("password=hunter2 ok", listOf("hunter2"), listOf("password=<redacted> ok"))
        assertRedacted("""passphrase: "two words" ok""", listOf("two words"), listOf("""passphrase: "<redacted>" ok"""))

        val pem = listOf(
            "-----BEGIN " + "PRIVATE KEY-----",
            "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQ",
            "-----END " + "PRIVATE KEY-----",
        ).joinToString("\n")
        assertRedacted("key:\n$pem\ndone", listOf("MIIEvQIBADAN"), listOf("<pem>", "done"))

        val pemCutoffBegin = listOf(
            "12-21 14:04:58.201  1234  5678 D KeyTag: MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQ",
            "12-21 14:04:58.202  1234  5678 D KeyTag: -----END " + "PRIVATE KEY-----",
        ).joinToString("\n")
        assertRedacted(pemCutoffBegin, listOf("MIIEvQIBADAN"), listOf("<pem>"))

        assertRedacted("user@example.com AA:BB:CC:DD:EE:FF 100.101.102.103", listOf("user@example.com", "AA:BB:CC:DD:EE:FF", "100.101.102.103"), listOf("<email>", "<mac>", "<ip>"))

        val b64url = "AbCdEf0123456789_GhIjKlMnOpQrStUvWxYz-01234"
        val hex64 = "0123456789abcdef".repeat(4)
        assertRedacted("tok=$b64url hex=$hex64", listOf(b64url, hex64), listOf("<opaque:${b64url.length}>", "<opaque:64>"))
    }

    @Test
    fun safeDiagnosticStringsSurviveUnchanged() {
        val safeLines = listOf(
            "at dev.mandel.layer.pods.Foo\$1.invokeSuspend(Foo.kt:634)",
            "HTTP 404",
            "error code: 404",
            "max_tokens=512",
            "127.0.0.1:7321",
            "ERROR_CODE_IO_FILE_NOT_FOUND",
            "skipping 12000-15000 -> 15000 ms",
        )
        for (line in safeLines) {
            assertEquals("Safe line altered: $line", line, FeedbackRedactor.redactLogs(line))
        }
    }

    @Test
    fun stateRedactionPreservesHighEntropyIdsWhileScrubbingTokens() {
        val opaqueId = "AbCdEf0123456789_GhIjKlMnOpQrStUvWxYz-01234"
        assertEquals(opaqueId, FeedbackRedactor.redactStateValue(opaqueId))
        val secret = "sk-" + "proj-" + "abcdef1234567890ABCD"
        assertEquals("<token>", FeedbackRedactor.redactStateValue(secret))
    }

    @Test
    fun pathologicalInputsFinishQuicklyWithoutBacktracking() {
        val inputs = listOf(
            "a".repeat(4096),
            "=".repeat(4096),
            "https://" + "a".repeat(4000) + "/path?" + "x=".repeat(500),
        )
        for (input in inputs) {
            val t0 = System.nanoTime()
            val out = FeedbackRedactor.redactLogs(input)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Expected < 50ms, took ${elapsedMs}ms", elapsedMs < 50L)
            assertEquals(out, FeedbackRedactor.redactLogs(out))
        }
    }

    @Test
    fun trimLogTailEnforcesByteAndLineCapsOnLineBoundariesAndPreservesExitHeader() {
        val sb = StringBuilder()
        sb.append("# last_exit=CRASH age=41s\n")
        for (i in 1..200) {
            sb.append("12-21 14:04:58.201  1234  5678 I Tag: line $i ").append("x".repeat(120)).append('\n')
        }
        val trimmed = FeedbackRedactor.trimLogTail(sb.toString(), maxLines = 100, maxBytes = 12 * 1024)
        val lines = trimmed.lines()
        assertTrue(lines.first() == "# last_exit=CRASH age=41s")
        assertTrue(lines.size <= 100)
        assertTrue(trimmed.toByteArray(StandardCharsets.UTF_8).size <= 12 * 1024)
        assertTrue(lines.last().contains("line 200"))
    }

    @Test
    fun summarizeLogsCountsBothWarnAndErrorSkipsStackFramesAndExtractsTop2Signatures() {
        val log = listOf(
            "# last_exit=CRASH age=41s",
            "12-21 14:04:58.200  1234  5678 I PodsApp: Normal info message",
            "12-21 14:04:58.201  1234  5678 W PodsPlaybackService: Player error: ERROR_CODE_IO_FILE_NOT_FOUND",
            "12-21 14:04:58.201  1234  5678 W PodsPlaybackService: \tat dev.mandel.layer.pods.Foo(Foo.kt:12)",
            "12-21 14:04:58.202  1234  5678 W PodsPlaybackService: Player error: ERROR_CODE_IO_FILE_NOT_FOUND",
            "12-21 14:04:58.203  1234  5678 E PodsPlaybackService: Episode <opaque:41> has no local file",
            "12-21 14:04:58.204  1234  5678 E OtherTag: Minor third error",
        ).joinToString("\n")

        val summary = FeedbackRedactor.summarizeLogs(log)
        assertEquals(7, summary.lines)
        assertEquals(4, summary.warnErrorCount)
        assertEquals(2, summary.topSignatures.size)
        assertTrue(summary.topSignatures[0].startsWith("2x PodsPlaybackService:"))
        assertTrue(summary.topSignatures[1].startsWith("1x PodsPlaybackService:"))
        assertTrue(summary.topSignatures.all { it.length <= FeedbackRedactor.MAX_SIGNATURE_CHARS })
    }
}
