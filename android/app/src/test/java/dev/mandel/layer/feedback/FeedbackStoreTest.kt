package dev.mandel.layer.feedback

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64

private class FakeKeySource(var rawJson: String = "") : FeedbackKeySource {
    val writtenJsons = mutableListOf<String>()

    override fun readMailboxKeyJson(): String = rawJson

    override fun writeMailboxKeyJson(rawJson: String) {
        writtenJsons.add(rawJson)
        this.rawJson = rawJson
    }
}

private data class RecordedRequest(
    val method: String,
    val pathAndQuery: String,
    val body: ByteArray?,
)

private class FakeTransport(
    var handler: (RecordedRequest) -> FeedbackHttpResponse = { FeedbackHttpResponse(200, """{"items":[]}""") },
) : FeedbackTransport {
    val requests = mutableListOf<RecordedRequest>()

    override fun request(method: String, pathAndQuery: String, body: ByteArray?): FeedbackHttpResponse {
        val req = RecordedRequest(method, pathAndQuery, body?.copyOf())
        requests.add(req)
        return handler(req)
    }
}

/**
 * Deterministic reversible fake age + Ed25519 crypto for fast JVM unit tests.
 * Uses a tagged JSON wrapper so tests can inspect sealed plaintexts and verify recipients.
 */
private class FakeCrypto : FeedbackCrypto {
    var generateReplyKeyCalls = 0
    var sealCalls = 0
    var unsealCalls = 0
    var verifyCalls = 0
    var rejectRecipient: ((String) -> String?)? = null

    override fun generateReplyKey(): DeviceReplyKey {
        generateReplyKeyCalls++
        return DeviceReplyKey(
            identity = "AGE-SECRET-KEY-1FAKEIDENTITY$generateReplyKeyCalls",
            recipient = "age1fakerecipient$generateReplyKeyCalls",
        )
    }

    override fun seal(recipient: String, plaintext: ByteArray): ByteArray {
        rejectRecipient?.invoke(recipient)?.let { throw IllegalArgumentException(it) }
        sealCalls++
        // Include sealCalls nonce so re-sealing would produce different bytes — proves retries don't re-seal!
        val envelope = JSONObject()
            .put("recipient", recipient)
            .put("nonce", sealCalls)
            .put("plainB64", Base64.getEncoder().encodeToString(plaintext))
        return envelope.toString().toByteArray(StandardCharsets.UTF_8)
    }

    override fun unseal(identity: String, ciphertext: ByteArray): ByteArray {
        unsealCalls++
        val env = JSONObject(String(ciphertext, StandardCharsets.UTF_8))
        val expectedRecipient = identity.replace("AGE-SECRET-KEY-1FAKEIDENTITY", "age1fakerecipient")
        if (env.optString("recipient") != expectedRecipient) {
            throw IllegalArgumentException("wrong age identity")
        }
        return Base64.getDecoder().decode(env.getString("plainB64"))
    }

    override fun verifyReply(
        pubB64: String,
        id: String,
        status: String,
        repliedAt: Long,
        message: String,
        sigB64: String,
    ) {
        verifyCalls++
        val expected = expectedSig(pubB64, id, status, repliedAt, message)
        if (sigB64 != expected) {
            throw SecurityException("reply signature verification failed")
        }
    }

    fun signReply(pubB64: String, id: String, status: String, repliedAt: Long, message: String): String =
        expectedSig(pubB64, id, status, repliedAt, message)

    fun decryptFakeSealed(b64: String): JSONObject {
        val env = JSONObject(String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8))
        val plain = Base64.getDecoder().decode(env.getString("plainB64"))
        return JSONObject(String(plain, StandardCharsets.UTF_8))
    }

    private fun expectedSig(pubB64: String, id: String, status: String, repliedAt: Long, message: String): String =
        Base64.getEncoder().encodeToString(
            "sig|$pubB64|$id|$status|$repliedAt|$message".toByteArray(StandardCharsets.UTF_8),
        )
}

class FeedbackStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val defaultMailboxKeyJson = JSONObject()
        .put("version", 1)
        .put("ageRecipient", "age1woodearmailboxkey")
        .put("replyPub", "d29vZGVhci1yZXBseS1wdWI=")
        .toString()

    private fun fakeWebp(extraBytes: Int = 64): FeedbackScreenshot {
        val out = ByteArray(30 + extraBytes)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 8)
        "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 12)
        out[24] = 99 // 100px
        out[27] = 99 // 100px
        return FeedbackScreenshot(out, 100, 100)
    }

    private fun newEngine(
        rootDir: File = tmp.newFolder("mailbox"),
        keySource: FakeKeySource = FakeKeySource(defaultMailboxKeyJson),
        transport: FakeTransport = FakeTransport(),
        crypto: FakeCrypto = FakeCrypto(),
        clock: () -> Long = { 1797861912345L },
        maxLocalAttachmentsBytes: Long = FeedbackMailboxEngine.MAX_LOCAL_ATTACHMENTS_BYTES,
        logs: MutableList<String> = mutableListOf(),
    ): FeedbackMailboxEngine = FeedbackMailboxEngine(
        rootDir = rootDir,
        keySource = keySource,
        transport = transport,
        crypto = crypto,
        clock = clock,
        maxLocalAttachmentsBytes = maxLocalAttachmentsBytes,
        logger = { logs.add(it) },
    )

    private fun sampleItem(
        id: String = FeedbackStore.newId(1797861912345L),
        pkg: String = "dev.mandel.layer.pods",
        appName: String = "Pods",
        text: String = "Mini player scrub bar feels tight when folded.",
        createdAtMs: Long = 1797861912345L,
    ) = FeedbackItem(
        id = id,
        appName = appName,
        appPackage = pkg,
        appVersion = "0.1",
        screen = "Player",
        folded = true,
        dark = true,
        text = text,
        status = FeedbackItem.STATUS_OPEN,
        createdAtMs = createdAtMs,
    )

    // ---- Existing JSON & ID invariants ----

    @Test
    fun newIdMatchesAnchoredWave1Format() {
        val id = FeedbackStore.newId(1734830000000L)
        assertTrue("ID $id must match ^\\d{13}-[0-9a-f]{8}$", Regex("^[0-9]{13}-[0-9a-f]{8}$").matches(id))
        assertEquals(1734830000000L, FeedbackStore.parseIdTimestampMs(id))
    }

    @Test
    fun roundTripLocalItemJsonAndSortNewestFirst() {
        val original = sampleItem(id = "1734830000000-ab12cd34", createdAtMs = 1734830000000L).copy(
            att = FeedbackAttachmentSummary(shotWidth = 591, shotHeight = 1280, shotBytes = 71204),
        )
        val encoded = FeedbackStore.encodeJson(original)
        assertFalse(encoded.has("reply"))
        assertTrue(encoded.has("att"))
        val decoded = FeedbackStore.decodeJson(original.id, JSONObject(encoded.toString()))
        assertEquals(original, decoded)

        val older = sampleItem(id = "1734830000001-00000001", createdAtMs = 1000L)
        val newer = sampleItem(id = "1734830000002-00000002", createdAtMs = 2000L)
        val sameTs = sampleItem(id = "1734830000003-00000003", createdAtMs = 2000L)
        assertEquals(
            listOf(sameTs.id, newer.id, older.id),
            FeedbackStore.sortNewestFirst(listOf(older, newer, sameTs)).map { it.id },
        )
    }

    // ---- Wall 4 / Wall 5 vault refusal ----

    @Test
    fun wall4And5RefusesAttachmentsOutsideStrictAllowlist() {
        val transport = FakeTransport { req ->
            if (req.method == "POST") {
                val rawBody = requireNotNull(req.body)
                val body = JSONObject(String(rawBody, StandardCharsets.UTF_8))
                val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                FeedbackHttpResponse(201, JSONObject().put("id", body.getString("id")).put("sha256", sha).put("status", "open").toString())
            } else {
                FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val crypto = FakeCrypto()
        val engine = newEngine(transport = transport, crypto = crypto)
        val payload = FeedbackAttachmentPayload(
            screenshot = fakeWebp(),
            state = mapOf("k" to "v"),
            log = "12-21 14:04:58.201  1234  5678 W App: sensitive",
        )

        val disallowed = listOf(
            "dev.mandel.layer.reed",
            "dev.mandel.layer.debug", "dev.mandel.layer.helm.debug", "dev.mandel.layer.leaf.debug", " dev.mandel.layer", "dev.mandel.layer.leaf ",
            "dev.mandel.layer.scroll.debug",
            "dev.mandel.layer.pass",
            "dev.mandel.layer.totp",
            "dev.mandel.layer.pass.debug",
            "dev.mandel.layer.totp.staging",
            "com.example.unknown",
            "",
        )
        for (pkg in disallowed) {
            val item = sampleItem(
                id = FeedbackStore.newId(1797861912345L),
                pkg = pkg,
                appName = "Vault",
                text = "Vault report text",
            ).copy(att = FeedbackAttachmentSummary(stateBytes = 10))
            val saved = engine.submit(item, payload)
            assertNull("Disallowed package '$pkg' must strip att", saved.att)
            assertFalse("Disallowed package '$pkg' must not have local blob", saved.blobPresent)
            assertNull("Disallowed package '$pkg' must not write local attachment", engine.readLocalAttachment(item.id))
        }

        engine.drainAndRefresh(refreshInbox = false)
        val posts = transport.requests.filter { it.method == "POST" }
        assertEquals(disallowed.size, posts.size)
        for (post in posts) {
            val req = JSONObject(String(post.body!!, StandardCharsets.UTF_8))
            assertFalse("Disallowed package must have hasAttachments=false", req.getBoolean("hasAttachments"))
            assertFalse("Disallowed package must omit sealedAttachments", req.has("sealedAttachments"))
            assertFalse("Disallowed package must omit attMeta", req.has("attMeta"))
            val rep = crypto.decryptFakeSealed(req.getString("sealedReport"))
            assertFalse("Disallowed package must omit inner att", rep.has("att"))
        }

        // Allowed packages MUST succeed with attachments and wire DecryptedAttachments schema.
        val allowed = listOf("dev.mandel.layer", "dev.mandel.layer.pods", "dev.mandel.layer.scroll", "dev.mandel.layer.helm", "dev.mandel.layer.leaf")
        assertEquals(allowed.toSet(), FeedbackStore.ALLOWED_ATTACHMENT_PACKAGES)
        for ((idx, pkg) in allowed.withIndex()) {
            val ts = 1797861912400L + idx * 10L
            val item = sampleItem(id = FeedbackStore.newId(ts), pkg = pkg, createdAtMs = ts)
            val saved = engine.submit(item, payload)
            assertNotNull("Allowed package $pkg should keep att summary", saved.att)
            assertTrue("Allowed package $pkg should keep local attachment copy", saved.blobPresent)
            assertNotNull(engine.readLocalAttachment(item.id))
        }
        engine.drainAndRefresh(refreshInbox = false)
        val allowedPosts = transport.requests.filter { it.method == "POST" }.takeLast(allowed.size)
        for ((idx, post) in allowedPosts.withIndex()) {
            val req = JSONObject(String(post.body!!, StandardCharsets.UTF_8))
            assertTrue(req.getBoolean("hasAttachments"))
            assertTrue(req.has("attMeta"))
            assertTrue(req.getJSONObject("attMeta").getInt("shotBytes") > 0)
            assertTrue(req.getJSONObject("attMeta").getInt("stateBytes") > 0)
            assertTrue(req.getJSONObject("attMeta").getInt("logBytes") > 0)
            val decAtt = crypto.decryptFakeSealed(req.getString("sealedAttachments"))
            assertEquals(allowed[idx], decAtt.getString("appPackage"))
            assertTrue(decAtt.getString("screenshotB64").isNotEmpty())
            assertEquals(100, decAtt.getInt("shotWidth"))
            assertEquals(100, decAtt.getInt("shotHeight"))
            assertEquals("v", decAtt.getJSONObject("state").getString("k"))
            assertTrue(decAtt.getString("log").contains("sensitive"))
        }
        // Device reply key generated only ONCE and reused across all reports!
        assertEquals(1, crypto.generateReplyKeyCalls)
    }

    // ---- Outbox idempotency (Blocking #4) ----

    @Test
    fun outboxRetriesResendExactWireBytesAndRequireMatchingIdAndSha256() {
        var step = 0
        val postedBodies = mutableListOf<ByteArray>()
        val transport = FakeTransport { req ->
            if (req.method != "POST") return@FakeTransport FeedbackHttpResponse(200, """{"items":[]}""")
            val body = req.body!!
            postedBodies.add(body)
            val parsed = JSONObject(String(body, StandardCharsets.UTF_8))
            val id = parsed.getString("id")
            val sha = FeedbackMailboxEngine.sha256Hex(body)
            step++
            when (step) {
                1 -> throw IOException("offline")
                2 -> FeedbackHttpResponse(503, "unavailable")
                3 -> FeedbackHttpResponse(507, """{"error":"quota exceeded"}""")
                4 -> FeedbackHttpResponse(401, """{"error":"unauthorized"}""")
                5 -> FeedbackHttpResponse(404, "feedback mailbox not enabled")
                6 -> FeedbackHttpResponse(200, "<html>Captive Portal Login</html>") // spoofed 200!
                7 -> FeedbackHttpResponse(200, JSONObject().put("id", id).put("sha256", "0".repeat(64)).toString()) // wrong hash!
                8 -> FeedbackHttpResponse(200, JSONObject().put("id", "wrong-id").put("sha256", sha).toString()) // wrong id!
                9 -> FeedbackHttpResponse(200, JSONObject().put("id", id).put("sha256", sha.uppercase()).put("status", "open").put("duplicate", true).toString())
                else -> error("unexpected POST #$step")
            }
        }
        val crypto = FakeCrypto()
        val engine = newEngine(transport = transport, crypto = crypto)

        val item = sampleItem()
        engine.submit(item)
        val initialSealCalls = crypto.sealCalls
        assertEquals(1, initialSealCalls)

        // Steps 1..8 must all retain the outbox entry and request retry.
        for (attempt in 1..8) {
            val res = engine.drainAndRefresh(refreshInbox = false)
            assertTrue("Attempt $attempt must signal retry", res.shouldRetry)
            assertEquals("Attempt $attempt must NOT clear outbox", 0, res.uploadedCount)
            assertEquals(FeedbackDeliveryState.QUEUED_OFFLINE, engine.list().single().deliveryState)
        }

        // Step 9: matching id + case-insensitive sha256 clears outbox!
        val finalRes = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(finalRes.shouldRetry)
        assertEquals(1, finalRes.uploadedCount)
        assertEquals(FeedbackDeliveryState.SENT, engine.list().single().deliveryState)

        // Exact same wireBytes on every single retry — never re-sealed!
        assertEquals(9, postedBodies.size)
        assertEquals("Must seal report only ONCE", initialSealCalls, crypto.sealCalls)
        for (i in 1 until postedBodies.size) {
            assertArrayEquals("Retry #$i wireBytes differed from original", postedBodies[0], postedBodies[i])
        }
    }

    @Test
    fun outboxClearsOn410AndSurfacesPermanentErrors409_413_422WithoutInfiniteRetry() {
        val responsesById = mutableMapOf<String, FeedbackHttpResponse>()
        val postCounts = mutableMapOf<String, Int>()
        val transport = FakeTransport { req ->
            if (req.method != "POST") return@FakeTransport FeedbackHttpResponse(200, """{"items":[]}""")
            val id = JSONObject(String(req.body!!, StandardCharsets.UTF_8)).getString("id")
            postCounts[id] = (postCounts[id] ?: 0) + 1
            responsesById.getValue(id)
        }
        val engine = newEngine(transport = transport)

        val item410 = sampleItem(id = FeedbackStore.newId(1797861910001L), text = "deleted on server")
        val item409 = sampleItem(id = FeedbackStore.newId(1797861910002L), text = "conflict")
        val item413 = sampleItem(id = FeedbackStore.newId(1797861910003L), text = "too large")
        val item422 = sampleItem(id = FeedbackStore.newId(1797861910004L), text = "disallowed")

        responsesById[item410.id] = FeedbackHttpResponse(410, """{"id":"${item410.id}","status":"deleted"}""")
        responsesById[item409.id] = FeedbackHttpResponse(409, """{"error":"conflict"}""")
        responsesById[item413.id] = FeedbackHttpResponse(413, """{"error":"body too large"}""")
        responsesById[item422.id] = FeedbackHttpResponse(422, """{"error":"attachments disallowed"}""")

        listOf(item410, item409, item413, item422).forEach { engine.submit(it) }

        val first = engine.drainAndRefresh(refreshInbox = false)
        assertFalse("Permanent errors & 410 must not trigger retry loop", first.shouldRetry)
        assertEquals(3, first.permanentErrors)

        val listed = engine.list().associateBy { it.id }
        assertFalse("410 item must be removed from local view", item410.id in listed)
        for (failedId in listOf(item409.id, item413.id, item422.id)) {
            val it = listed.getValue(failedId)
            assertEquals(FeedbackDeliveryState.FAILED, it.deliveryState)
            assertNotNull("Permanent error must populate syncError", it.syncError)
        }

        // Second drain must NOT re-POST any of the 409/413/422 items!
        val second = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(second.shouldRetry)
        assertEquals(1, postCounts[item409.id])
        assertEquals(1, postCounts[item413.id])
        assertEquals(1, postCounts[item422.id])
    }

    // ---- Waiting-for-key flow ----

    @Test
    fun waitingForKeySubmitsOfflineThenSealsOnceAndUploadsWhenKeyArrives() {
        val keySource = FakeKeySource("") // Key NOT synced yet!
        val postedBodies = mutableListOf<ByteArray>()
        val transport = FakeTransport { req ->
            if (req.method == "POST") {
                val body = req.body!!
                postedBodies.add(body)
                val id = JSONObject(String(body, StandardCharsets.UTF_8)).getString("id")
                val sha = FeedbackMailboxEngine.sha256Hex(body)
                FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
            } else {
                FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val crypto = FakeCrypto()
        val engine = newEngine(keySource = keySource, transport = transport, crypto = crypto)

        val item = sampleItem()
        val payload = FeedbackAttachmentPayload(state = mapOf("screen" to "Player"))
        val saved = engine.submit(item, payload)
        assertEquals(FeedbackDeliveryState.WAITING_KEY, saved.deliveryState)
        assertTrue(saved.blobPresent)
        assertEquals(0, crypto.sealCalls)

        // Local copy & attachment are viewable immediately offline!
        val listedBefore = engine.list()
        assertEquals(1, listedBefore.size)
        assertEquals(FeedbackDeliveryState.WAITING_KEY, listedBefore[0].deliveryState)
        assertEquals("Player", engine.readLocalAttachment(item.id)?.state?.get("screen"))

        // Drain while still missing key -> waitingForKey=true, shouldRetry=true, zero POSTs.
        val res1 = engine.drainAndRefresh(refreshInbox = false)
        assertTrue(res1.waitingForKey)
        assertTrue(res1.shouldRetry)
        assertEquals(0, postedBodies.size)

        // Mailbox key arrives in Layer KV!
        keySource.rawJson = defaultMailboxKeyJson
        val res2 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(res2.waitingForKey)
        assertFalse(res2.shouldRetry)
        assertEquals(1, res2.uploadedCount)
        assertEquals(1, postedBodies.size)
        assertEquals(FeedbackDeliveryState.SENT, engine.list().single().deliveryState)

        // Verify sealedAttachments was included when sealed later.
        val reqJson = JSONObject(String(postedBodies[0], StandardCharsets.UTF_8))
        assertTrue(reqJson.getBoolean("hasAttachments"))
        val decAtt = crypto.decryptFakeSealed(reqJson.getString("sealedAttachments"))
        assertEquals("Player", decAtt.getJSONObject("state").getString("screen"))

        // Key is now cached in mailbox_key.json even if KV later returns empty!
        keySource.rawJson = ""
        assertTrue(engine.hasMailboxKey())
    }

    // ---- Queued delete & removeAttachments ops ----

    @Test
    fun deleteNeverUploadedSkipsServerOpWhileDeleteUploadedQueuesAndRetriesUntil204() {
        var deleteAttempts = 0
        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    val id = JSONObject(String(rawBody, StandardCharsets.UTF_8)).getString("id")
                    val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                    FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
                }
                req.method == "DELETE" && req.pathAndQuery.startsWith("/v1/feedback?id=") -> {
                    deleteAttempts++
                    if (deleteAttempts == 1) FeedbackHttpResponse(503, "busy")
                    else FeedbackHttpResponse(204, "")
                }
                else -> FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val engine = newEngine(transport = transport)

        // 1. Never-uploaded item -> deleting does NOT queue a DELETE op.
        val localOnly = sampleItem(id = FeedbackStore.newId(1797861910001L))
        engine.submit(localOnly)
        engine.delete(localOnly.id)
        assertTrue(engine.list().isEmpty())
        assertFalse(engine.hasPendingWork())

        // 2. Uploaded item -> deleting hides immediately & retries DELETE until 204.
        val uploaded = sampleItem(id = FeedbackStore.newId(1797861910002L))
        engine.submit(uploaded)
        engine.drainAndRefresh(refreshInbox = false)
        assertEquals(1, engine.list().size)

        engine.delete(uploaded.id)
        assertTrue("Deleted item must vanish immediately from list()", engine.list().isEmpty())
        assertTrue(engine.hasPendingWork())

        // First drain gets 503 -> must retry.
        val r1 = engine.drainAndRefresh(refreshInbox = false)
        assertTrue(r1.shouldRetry)
        assertEquals(1, deleteAttempts)
        assertTrue(engine.hasPendingWork())

        // Second drain gets 204 -> clears op!
        val r2 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(r2.shouldRetry)
        assertEquals(1, r2.opsCompletedCount)
        assertEquals(2, deleteAttempts)
        assertFalse(engine.hasPendingWork())
    }

    @Test
    fun removeAttachmentsRebuildsUnattemptedOutboxAndQueuesServerOpForUploadedItem() {
        val rmAttCalls = mutableListOf<String>()
        val postBodies = mutableMapOf<String, JSONObject>()
        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    val obj = JSONObject(String(rawBody, StandardCharsets.UTF_8))
                    val id = obj.getString("id")
                    postBodies[id] = obj
                    val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                    FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
                }
                req.method == "DELETE" && req.pathAndQuery.startsWith("/v1/feedback/attachments?id=") -> {
                    rmAttCalls.add(req.pathAndQuery)
                    val reqId = req.pathAndQuery.substringAfter("id=")
                    if (rmAttCalls.size == 1) FeedbackHttpResponse(503, "retry me")
                    else FeedbackHttpResponse(200, JSONObject().put("id", reqId).put("hasAttachments", false).toString())
                }
                else -> FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val engine = newEngine(transport = transport)
        val payload = FeedbackAttachmentPayload(screenshot = fakeWebp(), state = mapOf("k" to "v"))

        // Case A: Remove attachments BEFORE upload attempted -> re-seals outbox without attachments.
        val unattempted = sampleItem(id = FeedbackStore.newId(1797861910001L))
        engine.submit(unattempted, payload)
        assertNotNull(engine.readLocalAttachment(unattempted.id))
        engine.removeAttachments(unattempted.id)
        assertNull(engine.readLocalAttachment(unattempted.id))
        assertFalse(engine.list().single { it.id == unattempted.id }.blobPresent)

        engine.drainAndRefresh(refreshInbox = false)
        assertFalse("Unattempted item must be uploaded without attachments", postBodies.getValue(unattempted.id).getBoolean("hasAttachments"))
        assertTrue("No server rmatt op needed when stripped before upload", rmAttCalls.isEmpty())

        // Case B: Remove attachments AFTER upload -> deletes local copy & retries DELETE /v1/feedback/attachments.
        val uploaded = sampleItem(id = FeedbackStore.newId(1797861910002L))
        engine.submit(uploaded, payload)
        engine.drainAndRefresh(refreshInbox = false)
        assertTrue(postBodies.getValue(uploaded.id).getBoolean("hasAttachments"))

        engine.removeAttachments(uploaded.id)
        assertNull(engine.readLocalAttachment(uploaded.id))
        assertTrue(engine.hasPendingWork())

        val r1 = engine.drainAndRefresh(refreshInbox = false)
        assertTrue(r1.shouldRetry)
        val r2 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(r2.shouldRetry)
        assertEquals(2, rmAttCalls.size)
        assertFalse(engine.hasPendingWork())
    }

    // ---- Inbox merge, verified vs forged reply, live SENDING state ----

    @Test
    fun inboxMergeServerOwnsStatusAndVerifiedReplyRejectsForgedReplyAndDerivesSendingLive() {
        val crypto = FakeCrypto()
        val keySource = FakeKeySource(defaultMailboxKeyJson)
        val pubB64 = JSONObject(defaultMailboxKeyJson).getString("replyPub")
        var serverItemsJson = JSONArray()
        var now = 1797861912345L

        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    val id = JSONObject(String(rawBody, StandardCharsets.UTF_8)).getString("id")
                    val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                    FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
                }
                req.method == "GET" && req.pathAndQuery == "/v1/feedback" -> {
                    FeedbackHttpResponse(200, JSONObject().put("items", serverItemsJson).toString())
                }
                else -> FeedbackHttpResponse(204, "")
            }
        }
        val logs = mutableListOf<String>()
        val rootDir = tmp.newFolder("merge_mailbox")
        val engine = newEngine(rootDir = rootDir, keySource = keySource, transport = transport, crypto = crypto, clock = { now }, logs = logs)

        val itemGood = sampleItem(id = FeedbackStore.newId(1797861910001L), text = "Fix player scrub bar")
        val itemForged = sampleItem(id = FeedbackStore.newId(1797861910002L), text = "Check forged reply")
        val itemPending = sampleItem(id = FeedbackStore.newId(1797861910003L), text = "Still in outbox")

        engine.submit(itemGood)
        engine.submit(itemForged)
        engine.drainAndRefresh(refreshInbox = false)

        // Submit itemPending offline and verify live SENDING derivation (never persisted!).
        engine.submit(itemPending)
        assertEquals(
            FeedbackDeliveryState.QUEUED_OFFLINE,
            engine.list(inFlightIds = emptySet()).single { it.id == itemPending.id }.deliveryState,
        )
        assertEquals(
            FeedbackDeliveryState.SENDING,
            engine.list(inFlightIds = setOf(itemPending.id)).single { it.id == itemPending.id }.deliveryState,
        )
        // Confirm SENDING was NOT persisted anywhere on disk:
        assertEquals(
            FeedbackDeliveryState.QUEUED_OFFLINE,
            engine.list(inFlightIds = emptySet()).single { it.id == itemPending.id }.deliveryState,
        )

        // Read the phone's replyRecipient from reply_key.json so woodear can seal replies to it.
        val replyRecipient = JSONObject(File(rootDir, "reply_key.json").readText()).getString("recipient")

        val validSig = crypto.signReply(pubB64, itemGood.id, "resolved", 1797862000000L, "Fixed in v0.4!")
        val validReplyPlain = JSONObject()
            .put("id", itemGood.id)
            .put("status", "resolved")
            .put("message", "Fixed in v0.4!")
            .put("repliedAt", 1797862000000L)
            .put("sig", validSig)
            .toString().toByteArray(StandardCharsets.UTF_8)
        val sealedValidReply = Base64.getEncoder().encodeToString(crypto.seal(replyRecipient, validReplyPlain))

        val forgedReplyPlain = JSONObject()
            .put("id", itemForged.id)
            .put("status", "resolved")
            .put("message", "MALICIOUS FORGED REPLY")
            .put("repliedAt", 1797862000000L)
            .put("sig", "Zm9yZ2VkLXNpZw==")
            .toString().toByteArray(StandardCharsets.UTF_8)
        val sealedForgedReply = Base64.getEncoder().encodeToString(crypto.seal(replyRecipient, forgedReplyPlain))

        serverItemsJson = JSONArray()
            .put(
                JSONObject()
                    .put("id", itemGood.id)
                    .put("appPackage", itemGood.appPackage)
                    .put("deviceId", "dev-phone-1")
                    .put("createdAt", itemGood.createdAtMs)
                    .put("receivedAt", 1797861913000L)
                    .put("updatedAt", 1797862000000L)
                    .put("status", "resolved")
                    .put("repliedAt", 1797862000000L)
                    .put("sealedReply", sealedValidReply)
                    .put("hasAttachments", false)
                    .put("attachmentsEvicted", true),
            )
            .put(
                JSONObject()
                    .put("id", itemForged.id)
                    .put("appPackage", itemForged.appPackage)
                    .put("deviceId", "dev-phone-1")
                    .put("createdAt", itemForged.createdAtMs)
                    .put("receivedAt", 1797861913000L)
                    .put("updatedAt", 1797862000000L)
                    .put("status", "open")
                    .put("repliedAt", 1797862000000L)
                    .put("sealedReply", sealedForgedReply)
                    .put("hasAttachments", false),
            )

        now = 1797862100000L
        val merged = engine.refreshFromServer(nowMs = now).associateBy { it.id }
        assertEquals(now, engine.inboxLastSyncedMs())

        // Verified reply merged with local text + server status/evicted flags.
        val good = merged.getValue(itemGood.id)
        assertEquals("Fix player scrub bar", good.text)
        assertEquals("Pods", good.appName)
        assertTrue(good.isResolved)
        assertEquals("Fixed in v0.4!", good.reply)
        assertEquals(1797862000000L, good.repliedAtMs)
        assertEquals(1797862000000L, good.resolvedAtMs)
        assertTrue(good.attachmentsEvicted)
        assertEquals(FeedbackDeliveryState.SENT, good.deliveryState)

        // Forged reply MUST be rejected and ignored!
        val forged = merged.getValue(itemForged.id)
        assertNull("Forged reply must be rejected", forged.reply)
        assertFalse(forged.isResolved)
        assertTrue("Warning should be logged for forged reply", logs.any { it.contains("forged", ignoreCase = true) })

        // Deleting an item with a pending delete op hides it immediately even when server still returns it!
        engine.delete(itemGood.id)
        val afterDelete = engine.list()
        assertFalse(afterDelete.any { it.id == itemGood.id })
        // Even if refreshFromServer runs before DELETE succeeds, pending delete op still hides it!
        val afterRefreshWhilePendingDelete = engine.refreshFromServer(nowMs = now + 1000L)
        assertFalse(afterRefreshWhilePendingDelete.any { it.id == itemGood.id })
    }

    // ---- Local attachment cache FIFO cap ----

    @Test
    fun localAttachmentCacheCapEvictsOldestWhilePreservingPendingSealAttachments() {
        val keySource = FakeKeySource(defaultMailboxKeyJson)
        val engine = newEngine(
            keySource = keySource,
            maxLocalAttachmentsBytes = 10_000L, // small cap to test FIFO eviction cleanly
        )
        val shot = fakeWebp(extraBytes = 3_000) // ~4 KB base64 JSON each
        val ids = mutableListOf<String>()

        for (i in 0 until 5) {
            val id = FeedbackStore.newId(1797861910000L + i * 1000L)
            ids.add(id)
            engine.submit(sampleItem(id = id, createdAtMs = 1797861910000L + i * 1000L), FeedbackAttachmentPayload(screenshot = shot))
        }

        // Oldest local attachments should have been evicted to stay under cap, newest preserved.
        assertNull("Oldest attachment should be evicted", engine.readLocalAttachment(ids.first()))
        assertNotNull("Newest attachment should remain", engine.readLocalAttachment(ids.last()))
    }

    @Test
    fun pendingSealAttachmentsAreProtectedFromLocalCacheEviction() {
        val keySource = FakeKeySource("") // offline, waiting for key
        val engine = newEngine(
            keySource = keySource,
            maxLocalAttachmentsBytes = 5_000L, // tiny cap
        )
        val shot = fakeWebp(extraBytes = 3_000)
        val ids = (0 until 3).map { i ->
            val ts = 1797861910000L + i * 1000L
            val item = sampleItem(id = FeedbackStore.newId(ts), createdAtMs = ts)
            engine.submit(item, FeedbackAttachmentPayload(screenshot = shot))
            item.id
        }
        // Every pendingSeal attachment must still exist so sealing later does not lose attachments!
        for (id in ids) {
            assertNotNull("pendingSeal attachment $id must not be evicted before sealing", engine.readLocalAttachment(id))
        }
    }

    @Test
    fun removeAttachmentsAfterAttemptedUploadPreservesWireBytesAndDeletesAfterPostConfirms() {
        val sequence = mutableListOf<String>()
        val postedBodies = mutableListOf<ByteArray>()
        var failFirstPost = true
        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    postedBodies.add(rawBody)
                    sequence.add("POST")
                    if (failFirstPost) {
                        failFirstPost = false
                        FeedbackHttpResponse(503, "temporary error")
                    } else {
                        val id = JSONObject(String(rawBody, StandardCharsets.UTF_8)).getString("id")
                        val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                        FeedbackHttpResponse(200, JSONObject().put("id", id).put("sha256", sha).put("status", "open").put("duplicate", true).toString())
                    }
                }
                req.method == "DELETE" && req.pathAndQuery.startsWith("/v1/feedback/attachments?id=") -> {
                    sequence.add("DELETE_ATT")
                    val reqId = req.pathAndQuery.substringAfter("id=")
                    FeedbackHttpResponse(200, JSONObject().put("id", reqId).put("hasAttachments", false).toString())
                }
                else -> FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val engine = newEngine(transport = transport)
        val item = sampleItem()
        engine.submit(item, FeedbackAttachmentPayload(screenshot = fakeWebp()))

        // First drain attempts POST and fails 503 (so attemptedUpload == true).
        assertTrue(engine.drainAndRefresh(refreshInbox = false).shouldRetry)
        assertEquals(listOf("POST"), sequence)

        // User taps "Remove attachments" while outbox retry is still pending:
        // must delete local copy immediately, NOT mutate wireBytes, and queue rmatt op!
        engine.removeAttachments(item.id)
        assertNull(engine.readLocalAttachment(item.id))

        // Second drain resends EXACT same wireBytes (gets 200 duplicate), then runs DELETE /v1/feedback/attachments!
        val res = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(res.shouldRetry)
        assertEquals(listOf("POST", "POST", "DELETE_ATT"), sequence)
        assertArrayEquals("Retried POST must send identical wireBytes", postedBodies[0], postedBodies[1])
    }

    // ---- A1: Strict response validation on rmatt and del drains ----

    @Test
    fun rmAttDrainDoesNotClearOnPlain404Html404WrongId200Or400AndClearsOnlyOnMatchingIdJson() {
        val responses = ArrayDeque<FeedbackHttpResponse>()
        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    val id = JSONObject(String(rawBody, StandardCharsets.UTF_8)).getString("id")
                    val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                    FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
                }
                req.method == "DELETE" && req.pathAndQuery.startsWith("/v1/feedback/attachments?id=") -> {
                    responses.removeFirst()
                }
                else -> FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val engine = newEngine(transport = transport)
        val payload = FeedbackAttachmentPayload(screenshot = fakeWebp(), state = mapOf("k" to "v"))

        // Item 1: test all non-confirming responses, then matching-ID 404.
        val item1 = sampleItem(id = FeedbackStore.newId(1797861920001L))
        engine.submit(item1, payload)
        engine.drainAndRefresh(refreshInbox = false)
        engine.removeAttachments(item1.id)
        assertTrue(engine.hasPendingWork())

        val mustNotClear = listOf(
            FeedbackHttpResponse(404, "not found\n"), // older layer serve
            FeedbackHttpResponse(404, "<html><body>404 Not Found - Captive Portal</body></html>"), // HTML captive portal
            FeedbackHttpResponse(404, "feedback mailbox not enabled\n"),
            FeedbackHttpResponse(404, """{"id":"1797861929999-deadbeef","error":"not found"}"""), // wrong ID 404
            FeedbackHttpResponse(200, """{"id":"1797861929999-deadbeef","hasAttachments":false}"""), // wrong ID 200
            FeedbackHttpResponse(200, "<html>Captive Portal OK</html>"), // HTML 200
            FeedbackHttpResponse(410, """{"id":"1797861929999-deadbeef","status":"deleted"}"""), // wrong ID 410
            FeedbackHttpResponse(400, """{"error":"bad request"}"""), // generic 400
            FeedbackHttpResponse(204, ""), // unexpected 204
        )
        responses.addAll(mustNotClear)
        for ((idx, _) in mustNotClear.withIndex()) {
            val r = engine.drainAndRefresh(refreshInbox = false)
            assertTrue("Response #$idx must signal retry", r.shouldRetry)
            assertEquals("Response #$idx must NOT clear rmatt", 0, r.opsCompletedCount)
            assertTrue("Response #$idx must preserve pending rmatt op", engine.hasPendingWork())
        }

        // Now matching-ID 404 clears rmatt!
        responses.add(FeedbackHttpResponse(404, JSONObject().put("id", item1.id).put("error", "not found").toString()))
        val cleared404 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(cleared404.shouldRetry)
        assertEquals(1, cleared404.opsCompletedCount)
        assertFalse(engine.hasPendingWork())

        // Item 2: matching-ID 410 clears rmatt!
        val item2 = sampleItem(id = FeedbackStore.newId(1797861920002L))
        engine.submit(item2, payload)
        engine.drainAndRefresh(refreshInbox = false)
        engine.removeAttachments(item2.id)
        responses.add(FeedbackHttpResponse(410, JSONObject().put("id", item2.id).put("status", "deleted").toString()))
        val cleared410 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(cleared410.shouldRetry)
        assertEquals(1, cleared410.opsCompletedCount)
        assertFalse(engine.hasPendingWork())

        // Item 3: matching-ID 200 clears rmatt!
        val item3 = sampleItem(id = FeedbackStore.newId(1797861920003L))
        engine.submit(item3, payload)
        engine.drainAndRefresh(refreshInbox = false)
        engine.removeAttachments(item3.id)
        responses.add(FeedbackHttpResponse(200, JSONObject().put("id", item3.id).put("hasAttachments", false).toString()))
        val cleared200 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(cleared200.shouldRetry)
        assertEquals(1, cleared200.opsCompletedCount)
        assertFalse(engine.hasPendingWork())
    }

    @Test
    fun delDrainNeverClearsOn400OrNonConfirmingResponsesAndClearsOnlyOn204OrMatching410() {
        val responses = ArrayDeque<FeedbackHttpResponse>()
        val transport = FakeTransport { req ->
            when {
                req.method == "POST" -> {
                    val rawBody = requireNotNull(req.body)
                    val id = JSONObject(String(rawBody, StandardCharsets.UTF_8)).getString("id")
                    val sha = FeedbackMailboxEngine.sha256Hex(rawBody)
                    FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
                }
                req.method == "DELETE" && req.pathAndQuery.startsWith("/v1/feedback?id=") -> {
                    responses.removeFirst()
                }
                else -> FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val engine = newEngine(transport = transport)

        val item1 = sampleItem(id = FeedbackStore.newId(1797861930001L))
        engine.submit(item1)
        engine.drainAndRefresh(refreshInbox = false)
        engine.delete(item1.id)
        assertTrue(engine.hasPendingWork())

        val mustNotClear = listOf(
            FeedbackHttpResponse(400, """{"error":"bad request"}"""), // captive portal / proxy 400
            FeedbackHttpResponse(400, "<html>Bad Request</html>"),
            FeedbackHttpResponse(404, "not found\n"),
            FeedbackHttpResponse(404, "<html>Not Found</html>"),
            FeedbackHttpResponse(200, """{"id":"${item1.id}"}"""),
            FeedbackHttpResponse(204, "<html>unexpected body</html>"),
            FeedbackHttpResponse(410, """{"id":"1797861939999-deadbeef","status":"deleted"}"""), // wrong ID 410
        )
        responses.addAll(mustNotClear)
        for ((idx, _) in mustNotClear.withIndex()) {
            val r = engine.drainAndRefresh(refreshInbox = false)
            assertTrue("del response #$idx must signal retry", r.shouldRetry)
            assertEquals("del response #$idx must NOT clear del op", 0, r.opsCompletedCount)
            assertTrue("del response #$idx must retain del op", engine.hasPendingWork())
        }

        // Matching 410 clears del op.
        responses.add(FeedbackHttpResponse(410, JSONObject().put("id", item1.id).put("status", "deleted").toString()))
        val cleared410 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(cleared410.shouldRetry)
        assertEquals(1, cleared410.opsCompletedCount)
        assertFalse(engine.hasPendingWork())

        // Empty-body 204 clears del op.
        val item2 = sampleItem(id = FeedbackStore.newId(1797861930002L))
        engine.submit(item2)
        engine.drainAndRefresh(refreshInbox = false)
        engine.delete(item2.id)
        responses.add(FeedbackHttpResponse(204, ""))
        val cleared204 = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(cleared204.shouldRetry)
        assertEquals(1, cleared204.opsCompletedCount)
        assertFalse(engine.hasPendingWork())
    }

    @Test
    fun isSafeIdEnforcesAnchoredCanonicalFormat() {
        assertTrue(FeedbackMailboxEngine.isSafeId("1734800000000-a1b2c3d4"))
        assertTrue(FeedbackMailboxEngine.isSafeId("0000000000000-00000000"))

        val invalid = listOf(
            "",
            "fb-1234",
            "173480000000-a1b2c3d4",
            "17348000000000-a1b2c3d4",
            "1734800000000-A1B2C3D4",
            "1734800000000-a1b2c3d",
            "../1734800000000-a1b2c3d4",
            "1734800000000-a1b2c3d4\n",
        )
        for (bad in invalid) {
            assertFalse("Expected invalid ID to be rejected: '$bad'", FeedbackMailboxEngine.isSafeId(bad))
        }
    }

    // ---- A2: PassiveSyncGate cooldown & mailbox-key transition ----

    @Test
    fun passiveSyncGateThrottles15sTicksAndFiresImmediatelyOnMailboxKeyTransition() {
        val gate = PassiveSyncGate(cooldownMs = 5L * 60_000L)

        // Initial drain ran with no mailbox key at t = 1_000.
        gate.recordDrainAttempt(hasMailboxKey = false, nowMs = 1_000L)

        // Repeated 15s Layer.watch() syncs while key is still missing -> throttled!
        assertFalse(gate.shouldTriggerImmediateDrain(hasMailboxKey = false, nowMs = 16_000L))
        assertFalse(gate.shouldTriggerImmediateDrain(hasMailboxKey = false, nowMs = 31_000L))

        // Mailbox key newly transitions false -> true at t = 46_000 -> fires IMMEDIATELY!
        assertTrue(gate.shouldTriggerImmediateDrain(hasMailboxKey = true, nowMs = 46_000L))

        // Subsequent 15s syncs while key stays true (e.g. server 507) -> throttled until 5-min cooldown!
        assertFalse(gate.shouldTriggerImmediateDrain(hasMailboxKey = true, nowMs = 61_000L))
        assertFalse(gate.shouldTriggerImmediateDrain(hasMailboxKey = true, nowMs = 46_000L + 4L * 60_000L))

        // Once 5 minutes have elapsed -> fires again!
        assertTrue(gate.shouldTriggerImmediateDrain(hasMailboxKey = true, nowMs = 46_000L + 5L * 60_000L))
    }

    // ---- Phone-side mailbox key parsing, validation, and KV publishing ----

    @Test
    fun parseDescriptorAcceptsInitJsonAndCompactV1TokenAndRejectsMalformedInputs() {
        val validAge = "age1ql3z7hjy54pw3hyww5ayyfg7zqgvc7w3j2elw8zmrj2kg5sfn9aqmcac8p"
        val pubBytes = ByteArray(32) { i -> (i + 7).toByte() }
        val validReplyPub = Base64.getEncoder().encodeToString(pubBytes)
        val unpaddedReplyPub = validReplyPub.trimEnd('=')

        // Full `layer feedback init` stdout JSON (with extra fields)
        val initStdout = JSONObject()
            .put("keyPath", "/home/jmandel/.config/layer/feedback.key")
            .put("created", true)
            .put("published", false)
            .put("version", 1)
            .put("ageRecipient", validAge)
            .put("replyPub", validReplyPub)
            .toString(2)
        val parsedInit = FeedbackMailboxKey.parseDescriptor(initStdout)
        assertNotNull(parsedInit)
        assertEquals(1, parsedInit!!.version)
        assertEquals(validAge, parsedInit.ageRecipient)
        assertEquals(validReplyPub, parsedInit.replyPub)

        // Minimal JSON without explicit version
        val minimalJson = """{"ageRecipient":"$validAge","replyPub":"$unpaddedReplyPub"}"""
        val parsedMinimal = FeedbackMailboxKey.parseDescriptor("  $minimalJson\n")
        assertNotNull(parsedMinimal)
        assertEquals(validAge, parsedMinimal!!.ageRecipient)
        assertEquals(validReplyPub, parsedMinimal.replyPub) // canonicalized with '=' padding

        // Compact token format: layer-feedback-key:v1:<ageRecipient>:<replyPub>
        val compact = "layer-feedback-key:v1:$validAge:$validReplyPub"
        val parsedCompact = FeedbackMailboxKey.parseDescriptor("  $compact \n")
        assertNotNull(parsedCompact)
        assertEquals(parsedInit, parsedCompact)

        // Fingerprints shorten long keys cleanly
        assertTrue(parsedInit.ageFingerprint().startsWith("age1ql3z7hjy"))
        assertTrue(parsedInit.ageFingerprint().contains("…"))
        assertTrue(parsedInit.ageFingerprint().endsWith("mcac8p"))
        assertTrue(parsedInit.replyPubFingerprint().contains("…"))

        // Malformed inputs must all return null
        val shortPub = Base64.getEncoder().encodeToString(ByteArray(31))
        val longPub = Base64.getEncoder().encodeToString(ByteArray(33))
        val invalid = listOf(
            "",
            "   ",
            "not a descriptor",
            "{}",
            """{"ageRecipient":"notage1abc","replyPub":"$validReplyPub"}""",
            """{"ageRecipient":"age1","replyPub":"$validReplyPub"}""",
            """{"ageRecipient":"age1has space","replyPub":"$validReplyPub"}""",
            """{"ageRecipient":"$validAge","replyPub":"not!base64!"}""",
            """{"ageRecipient":"$validAge","replyPub":"$shortPub"}""",
            """{"ageRecipient":"$validAge","replyPub":"$longPub"}""",
            """{"version":2,"ageRecipient":"$validAge","replyPub":"$validReplyPub"}""",
            "layer-feedback-key:v2:$validAge:$validReplyPub",
            "layer-feedback-key:v1:$validAge",
            "layer-feedback-key:v1::$validReplyPub",
            "layer-feedback-key:v1:$validAge:$validReplyPub:extra",
            "layer-feedback-key:v1:badprefix:$validReplyPub",
            "layer-feedback-key:v1:$validAge:$shortPub",
        )
        for (bad in invalid) {
            assertNull("Expected malformed descriptor to return null: '$bad'", FeedbackMailboxKey.parseDescriptor(bad))
        }
    }

    @Test
    fun publishMailboxKeyValidatesSmokeTestsWritesKvAndCacheAndUnblocksWaitingReports() {
        val validAge = "age1ql3z7hjy54pw3hyww5ayyfg7zqgvc7w3j2elw8zmrj2kg5sfn9aqmcac8p"
        val validReplyPub = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

        val keySource = FakeKeySource("")
        val postedBodies = mutableListOf<ByteArray>()
        val transport = FakeTransport { req ->
            if (req.method == "POST") {
                val raw = requireNotNull(req.body)
                postedBodies.add(raw)
                val id = JSONObject(String(raw, StandardCharsets.UTF_8)).getString("id")
                val sha = FeedbackMailboxEngine.sha256Hex(raw)
                FeedbackHttpResponse(201, JSONObject().put("id", id).put("sha256", sha).put("status", "open").toString())
            } else {
                FeedbackHttpResponse(200, """{"items":[]}""")
            }
        }
        val crypto = FakeCrypto()
        val rootDir = tmp.newFolder("publish_mailbox")
        val engine = newEngine(rootDir = rootDir, keySource = keySource, transport = transport, crypto = crypto)

        // 1. Submit a report while no mailbox key exists -> WAITING_KEY.
        val item = sampleItem()
        val saved = engine.submit(item)
        assertEquals(FeedbackDeliveryState.WAITING_KEY, saved.deliveryState)
        assertFalse(engine.hasMailboxKey())

        // 2. Reject invalid inputs without touching KV or local cache.
        val badCalls = listOf(
            "" to validReplyPub,
            "notage1foo" to validReplyPub,
            validAge to "",
            validAge to "!!!not-base64!!!",
            validAge to Base64.getEncoder().encodeToString(ByteArray(31)),
            validAge to Base64.getEncoder().encodeToString(ByteArray(33)),
        )
        for ((age, pub) in badCalls) {
            val failed = runCatching { engine.publishMailboxKey(age, pub) }
            assertTrue("Expected failure for ($age, $pub)", failed.isFailure)
        }
        assertTrue("KV must not be written on validation failure", keySource.writtenJsons.isEmpty())
        assertFalse("mailbox_key.json must not exist on validation failure", File(rootDir, "mailbox_key.json").exists())

        // 3. Reject an age1 string that fails crypto.seal smoke test.
        crypto.rejectRecipient = { r -> if (r == "age1badchecksum") "invalid bech32 checksum" else null }
        val smokeFail = runCatching { engine.publishMailboxKey("age1badchecksum", validReplyPub) }
        assertTrue("Expected failure when crypto.seal smoke test throws", smokeFail.isFailure)
        assertTrue(keySource.writtenJsons.isEmpty())
        assertFalse(File(rootDir, "mailbox_key.json").exists())
        crypto.rejectRecipient = null

        // 4. Publish valid key -> runs smoke test, writes KV, and writes local mailbox_key.json cache!
        val published = engine.publishMailboxKey("  $validAge  ", "  $validReplyPub  ")
        assertEquals(1, published.version)
        assertEquals(validAge, published.ageRecipient)
        assertEquals(validReplyPub, published.replyPub)
        assertEquals("Expected 1 smoke-test seal call", 1, crypto.sealCalls)
        assertEquals(1, keySource.writtenJsons.size)

        val kvObj = JSONObject(keySource.writtenJsons.single())
        assertEquals(1, kvObj.getInt("version"))
        assertEquals(validAge, kvObj.getString("ageRecipient"))
        assertEquals(validReplyPub, kvObj.getString("replyPub"))

        val cacheFile = File(rootDir, "mailbox_key.json")
        assertTrue("mailbox_key.json must be written immediately", cacheFile.isFile)
        val cacheObj = JSONObject(cacheFile.readText(StandardCharsets.UTF_8))
        assertEquals(kvObj.toString(), cacheObj.toString())

        // Even if KV later returns empty, cached key is immediately active!
        keySource.rawJson = ""
        assertTrue(engine.hasMailboxKey())

        // 5. Draining now seals the WAITING_KEY report to the newly published recipient and uploads it!
        val drain = engine.drainAndRefresh(refreshInbox = false)
        assertFalse(drain.waitingForKey)
        assertFalse(drain.shouldRetry)
        assertEquals(1, drain.uploadedCount)
        assertEquals(1, postedBodies.size)
        assertEquals(FeedbackDeliveryState.SENT, engine.list().single().deliveryState)

        val reqObj = JSONObject(String(postedBodies.single(), StandardCharsets.UTF_8))
        val sealedEnv = JSONObject(String(Base64.getDecoder().decode(reqObj.getString("sealedReport")), StandardCharsets.UTF_8))
        assertEquals(validAge, sealedEnv.getString("recipient"))
    }
}
