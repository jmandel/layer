package dev.mandel.layer.feedback

import dev.mandel.layer.feedback.FeedbackKeySetupActivity.Companion.parseKeyFromExtras
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class FeedbackKeySetupTest {
    private val age = "age1qqqqqqqqwwwwwwwweeeeeeee"
    private val pub: String = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val key = FeedbackMailboxKey(ageRecipient = age, replyPub = pub)
    private val token = "layer-feedback-key:v1:$age:$pub"

    @Test
    fun acceptsSeparateKeysTokenOrJson() {
        assertEquals(key, parseKeyFromExtras(" $age ", pub, null))
        assertEquals(key, parseKeyFromExtras(null, null, token))
        assertEquals(key, parseKeyFromExtras("", " ", key.toDescriptorJson()))
        assertEquals(key, parseKeyFromExtras(age, pub, token))
    }

    @Test
    fun rejectsMissingOrMalformedExtras() {
        assertNull(parseKeyFromExtras(null, null, null))
        assertNull(parseKeyFromExtras(age, null, null))
        assertNull(parseKeyFromExtras(null, pub, null))
        assertNull(parseKeyFromExtras(age, "not!base64", null))
        assertNull(parseKeyFromExtras(null, null, "hello"))
    }

    @Test
    fun neverGuessesBetweenConflictingExtras() {
        assertNull(parseKeyFromExtras("age1different", pub, token))
        assertNull(parseKeyFromExtras(age, null, token))
        assertNull(parseKeyFromExtras(age, pub, "hello"))
    }
}
