package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTest {
    @Test fun questionsDependOnWindowIndependentOfAccount() {
        for (account in listOf(ModelChoice.ON_PHONE, "cloud", null)) {
            val model = ModelChoice("model", account, if (account == null) null else "test")
            for (size in listOf(null, -1, 0, 4096, 15999, 16000, 32768)) {
                val limits = if (size == null) emptyMap() else mapOf((model.accountId to model.modelId) to size)
                assertEquals("$account $size", size == null || size <= 0 || size >= 16000, hasContextForQuestions(model, limits))
            }
        }
    }
}
