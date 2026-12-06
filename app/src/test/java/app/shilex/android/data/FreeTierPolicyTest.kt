package app.shilex.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FreeTierPolicyTest {
    @Before
    fun resetBreaker() {
        QuotaCircuitBreaker.reset()
    }

    @Test
    fun allowsFreeTierFlashModelsAndBlocksPaidModels() {
        assertTrue(FreeTierPolicy.isFreeTierLiveModel("gemini-3.1-flash-live-preview"))
        assertTrue(FreeTierPolicy.isFreeTierLiveModel("gemini-live-2.5-flash"))
        assertTrue(FreeTierPolicy.isFreeTierLiveModel("gemini-4-live"))
        assertTrue(FreeTierPolicy.isFreeTierLiveModel("gemini-4-hydrogen"))

        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-4-pro"))
        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-4-argon"))
        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-4-neon"))
        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-4-carbon"))
        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-3.8-live-extended-thinking"))
        assertFalse(FreeTierPolicy.isFreeTierLiveModel("gemini-4-live-translate"))
    }

    @Test
    fun ranksFreeTierTextModels() {
        val json = """
            {"models":[
              {"name":"models/gemini-4-pro","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-2.5-flash-lite","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-4-hydrogen","supportedGenerationMethods":["generateContent"]}
            ]}
        """.trimIndent()
        val ranked = FreeTierPolicy.rankTextModels(json)
        assertFalse("gemini-4-pro" in ranked)
        assertEquals("gemini-4-hydrogen", ranked.first())
    }

    @Test
    fun quotaCircuitBreakerTripsAndRecoversAfterCooldown() {
        assertTrue(FreeTierPolicy.isQuotaOrBillingError(429, "Too many requests"))
        assertTrue(FreeTierPolicy.isQuotaOrBillingError(402, "Billing required"))
        assertTrue(FreeTierPolicy.isQuotaOrBillingError(-1, "Prepayment credits depleted"))
        assertFalse(FreeTierPolicy.isQuotaOrBillingError(500, "Internal error"))

        assertFalse(QuotaCircuitBreaker.isBlocked(1000L))
        QuotaCircuitBreaker.trip("Quota exceeded", cooldownMs = 60_000L, nowMillis = 1000L)
        assertTrue(QuotaCircuitBreaker.isBlocked(30_000L))
        assertFalse(QuotaCircuitBreaker.isBlocked(62_000L))
    }
}
