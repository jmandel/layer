package dev.mandel.layer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessModelTest {
    private val labels = mapOf(
        "dev.mandel.layer.pods" to "Pods",
        "dev.mandel.layer.totp" to "Codes",
        "dev.mandel.antennapod" to "AntennaPod",
    )
    private val asked = mutableListOf<String>()
    private val meta: (String) -> AppMeta = { pkg ->
        asked += pkg
        labels[pkg]?.let { AppMeta(it, installed = true) } ?: AppMeta(pkg, installed = false)
    }

    private val snapshot = """
        {
          "namespaces": {
            "dev.mandel.layer.totp": ["totp.account/", "_meta.coll/totp.account/", "totp.wrap/"],
            "dev.mandel.layer.pods": ["pods."]
          },
          "grants": [
            {"principal": "dev.mandel.layer.pods", "prefix": "antennapod.", "write": true},
            {"principal": "helper:fetch-logos", "prefix": "totp.account/", "fields": ["issuer", "label"]},
            {"principal": "gone.app", "prefix": "notes/"}
          ],
          "requests": [
            {"principal": "dev.mandel.antennapod", "prefix": "pods.", "write": false, "reason": "import"}
          ],
          "log": [
            {"principal": "dev.mandel.layer.pods", "op": "read", "coll": "antennapod.feed", "records": 79, "at": 1000},
            {"principal": "dev.mandel.antennapod", "op": "write", "coll": "pods.x", "denied": true, "at": 2000},
            {"principal": "dev.mandel.layer.pods", "op": "read", "coll": "antennapod.feed", "records": 79, "at": 1000}
          ]
        }
    """.trimIndent()

    @Test fun parsesEverythingTheScreenShows() {
        val s = AccessModel.parse(snapshot, meta)

        assertEquals(1, s.requests.size)
        assertEquals("Allow AntennaPod to read pods?", s.requests[0].question)
        assertEquals("import", s.requests[0].reason)

        // Sorted by label, case-insensitively.
        assertEquals(listOf("Codes", "gone.app", "Helper fetch-logos", "Pods"), s.apps.map { it.label })
        val codes = s.apps.first { it.label == "Codes" }
        assertEquals("Owns totp.account, totp.wrap", codes.owns)
        assertTrue(codes.grants.isEmpty())
        val pods = s.apps.first { it.label == "Pods" }
        assertEquals(listOf("May read and write antennapod"), pods.grants.map { it.text })
        assertEquals(listOf("May read totp.account (only issuer, label)"), s.apps.first { it.principal == "helper:fetch-logos" }.grants.map { it.text })
        assertNull(s.apps.first { it.principal == "helper:fetch-logos" }.owns)

        assertTrue(s.apps.first { it.principal == "gone.app" }.notInstalled)
        assertFalse(s.apps.first { it.principal == "helper:fetch-logos" }.notInstalled)
        assertFalse(pods.notInstalled)
    }

    @Test fun recentIsNewestFirstWithUniqueStableKeys() {
        val s = AccessModel.parse(snapshot, meta)
        assertEquals(
            listOf("Pods read antennapod.feed (79)", "AntennaPod was refused pods.x", "Pods read antennapod.feed (79)"),
            s.recent.map { it.text },
        )
        assertTrue(s.recent[1].denied)
        // Identical log entries still get distinct keys.
        assertEquals(s.recent.size, s.recent.map { it.key }.toSet().size)
    }

    @Test fun allLazyColumnKeysAreUnique() {
        val s = AccessModel.parse(snapshot, meta)
        val keys = s.requests.map { it.key } + s.apps.map { it.key } + s.recent.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test fun asksThePackageManagerOncePerAppAndNeverForHelpers() {
        AccessModel.parse(snapshot, meta)
        assertEquals(asked.size, asked.toSet().size)
        assertFalse(asked.any { it.startsWith("helper:") })
    }

    @Test fun recentIsCappedAndEmptySnapshotIsEmpty() {
        val log = (0 until 100).joinToString(",") { """{"principal":"dev.mandel.layer.pods","op":"read","coll":"c$it","at":$it}""" }
        val s = AccessModel.parse("""{"log":[$log]}""", meta)
        assertEquals(AccessScreen.RECENT_LIMIT, s.recent.size)
        assertEquals("Pods read c99", s.recent.first().text)

        assertEquals(AccessScreen.EMPTY, AccessModel.parse("{}", meta))
    }
    @Test fun notificationPoliciesCannotCollideWithNamespaces() {
        val g = dev.mandel.layer.notifications.Grant("com.shop","RECENT","PENDING",2,"check","signed")
        val screen = AccessModel.merge(AccessScreen.EMPTY,Triple("ON",listOf(g,g.copy(scope="MATCH",state="ALLOWED")),emptyList()),meta)
        assertEquals(g,screen.requests.single().notification)
        assertTrue(screen.requests.single().question.contains("selected model"))
        assertEquals("MATCH",screen.apps.single().grants.single().notification!!.scope)
        assertEquals("ON",screen.notificationSystem)
    }
}
