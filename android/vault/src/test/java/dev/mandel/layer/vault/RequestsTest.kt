package dev.mandel.layer.vault

import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The layer app's "Waiting for you" rows: devices asking to open any vault on the layer. */
class RequestsTest {
    private class MapRecords : Records {
        val data = mutableMapOf<String, MutableMap<String, JSONObject>>()
        override fun list(coll: String): Map<String, JSONObject> = data[coll].orEmpty()
        override fun set(coll: String, id: String, fields: JSONObject) {
            val cur = data.getOrPut(coll) { mutableMapOf() }.getOrPut(id) { JSONObject() }
            for (k in fields.keys()) cur.put(k, fields.get(k))
        }
        override fun delete(coll: String, id: String) { data[coll]?.remove(id) }
        override fun batch(writes: List<LayerClient.Write>) = writes.forEach { if (it.fields == null) delete(it.coll, it.id) else set(it.coll, it.id, it.fields!!) }
        val colls get() = data.keys
    }

    private val codes = VaultSpec("codes", "totp.", test = false)
    private val pass = VaultSpec("pass", "pass.", test = true)

    private fun member(id: String, name: String, kind: String = "phone", created: Long = 1) =
        Member(id, name, kind, "age1pq1$id", created)

    private fun wrap(spec: VaultSpec, r: MapRecords, m: Member, vault: String) =
        r.set(spec.wraps, m.id, Wrap(m.id, m.kind, vault, "blob", m.id, m.name, created = 1).toJson())

    private fun join(spec: VaultSpec, r: MapRecords, m: Member) = r.set(spec.members, m.id, m.toJson())

    private fun names(r: MapRecords) = Requests.pending(r, r.colls).map { it.prefix + it.member.name }

    @Test fun findsVaultsByRecordLayout() {
        val colls = listOf("totp.account", "totp.wrap", "totp.member", "pass.member", "pass.wrap", "voice.member", "antennapod.ep.x")
        // voice.member has no voice.wrap: not a vault.
        assertEquals(listOf("pass.", "totp."), Requests.prefixes(colls))
    }

    @Test fun pendingAcrossVaults() {
        val r = MapRecords()
        val pixel = member("p1", "Pixel")
        val fold = member("f1", "Fold", created = 2)
        val woodear = member("w1", "woodear", kind = "desktop", created = 3)
        join(codes, r, pixel); wrap(codes, r, pixel, "v1")
        join(codes, r, fold) // asking
        join(codes, r, woodear) // asking
        join(pass, r, pixel); wrap(pass, r, pixel, "pv")
        join(pass, r, fold); wrap(pass, r, fold, "pv") // allowed
        assertEquals(listOf("totp.Fold", "totp.woodear"), names(r))
        assertEquals("desktop", Requests.pending(r, r.colls).last().member.kind)
    }

    @Test fun removedAndWrappedAreNotPending() {
        val r = MapRecords()
        val pixel = member("p1", "Pixel")
        val fold = member("f1", "Fold")
        val old = member("o1", "Old phone")
        join(codes, r, pixel); wrap(codes, r, pixel, "v1")
        join(codes, r, fold); wrap(codes, r, fold, "v1")
        join(codes, r, old.copy(removed = true))
        assertEquals(emptyList<String>(), names(r))
        // Asking again (Join clears removed): pending again.
        join(codes, r, old)
        assertEquals(listOf("totp.Old phone"), names(r))
    }

    @Test fun wrapForAnotherVaultKeyIsStillPending() {
        // A wrap left over from a vault that lost (two made apart) doesn't count as access.
        val r = MapRecords()
        val a = member("a", "A"); val b = member("b", "B"); val c = member("c", "C")
        join(codes, r, a); join(codes, r, b); join(codes, r, c)
        wrap(codes, r, a, "current"); wrap(codes, r, b, "current"); wrap(codes, r, c, "stale")
        assertEquals(listOf("totp.C"), names(r))
    }

    @Test fun noVaultYetMeansNothingToAllow() {
        // Phones set up (member records) before anyone created the vault: nobody could allow them.
        val r = MapRecords()
        join(codes, r, member("p1", "Pixel"))
        r.data.getOrPut(codes.wraps) { mutableMapOf() }
        assertEquals(emptyList<String>(), names(r))
    }

    @Test fun matchesTheVaultAppsOwnCard() {
        // The same rule the vault app shows ("N devices asking"), minus the viewer itself.
        val r = MapRecords()
        val pixel = member("p1", "Pixel"); val fold = member("f1", "Fold", created = 2)
        join(codes, r, pixel); wrap(codes, r, pixel, "v1"); join(codes, r, fold)
        val onPixel = Access.load(r, codes, me = pixel.id).pending.map { it.id }
        assertEquals(onPixel, Requests.pending(r, r.colls).map { it.member.id })
    }

    @Test fun classifyWantedDistinguishesSelfWaitingFromAlreadyAnswered() {
        val r = MapRecords()
        val woodear = member("w1", "woodear", kind = "desktop")
        val fold = member("f1", "Pixel 11 Pro Fold", created = 2)
        val other = member("o1", "Pixel 9 Pro", created = 3)
        join(pass, r, woodear); wrap(pass, r, woodear, "v1")
        join(pass, r, fold)
        join(pass, r, other)

        // From Fold's perspective: Fold has no wrap yet, so asking for Fold's own memberId is SELF_WAITING,
        // NOT ALREADY_ANSWERED!
        val onFold = Access.load(r, pass, me = fold.id)
        assertEquals(WantedDecision.SELF_WAITING, classifyWanted(fold.id, fold.id, onFold, unlocked = false))
        // Asking for another pending phone while Fold isn't in the vault yet is NOT_IN_VAULT.
        assertEquals(WantedDecision.NOT_IN_VAULT, classifyWanted(other.id, fold.id, onFold, unlocked = false))
        // Asking for an already-wrapped or nonexistent member is ALREADY_ANSWERED.
        assertEquals(WantedDecision.ALREADY_ANSWERED, classifyWanted(woodear.id, fold.id, onFold, unlocked = false))
        assertEquals(WantedDecision.ALREADY_ANSWERED, classifyWanted("missing", fold.id, onFold, unlocked = false))

        // Once Fold is approved, asking for Fold's own id is SELF_ALLOWED, and asking for other prompts unlock / ready.
        wrap(pass, r, fold, "v1")
        val onFoldApproved = Access.load(r, pass, me = fold.id)
        assertEquals(WantedDecision.SELF_ALLOWED, classifyWanted(fold.id, fold.id, onFoldApproved, unlocked = false))
        assertEquals(WantedDecision.PROMPT_UNLOCK, classifyWanted(other.id, fold.id, onFoldApproved, unlocked = false))
        assertEquals(WantedDecision.READY, classifyWanted(other.id, fold.id, onFoldApproved, unlocked = true))
    }
}
