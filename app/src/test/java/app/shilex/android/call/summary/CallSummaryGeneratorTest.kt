package app.shilex.android.call.summary

import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallSpeaker
import app.shilex.android.call.model.CallTransport
import app.shilex.android.call.model.CallTurn
import app.shilex.android.call.model.CallUrgency
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSummaryGeneratorTest {
    @Test
    fun generatesDeterministicSummaryWithPrivacyDefaults() = runBlocking {
        val summary = CallSummaryGenerator.generate(
            http = null,
            apiKey = null,
            strictFreeTierOnly = true,
            callId = "c-1",
            callerName = "Priya",
            callerNumber = "+919876543210",
            category = CallCategory.RECRUITMENT,
            urgency = CallUrgency.HIGH,
            intention = "Interview scheduling",
            details = mapOf("company" to "TechCorp", "otp" to "998877"),
            turns = listOf(
                CallTurn(CallSpeaker.CALLER, "Please confirm by tomorrow at 5 PM."),
                CallTurn(CallSpeaker.JARVIS, "I will pass that on."),
            ),
            durationSeconds = 42L,
            transport = CallTransport.DIRECT_P2P,
            consentObtained = true,
            takenOverByOwner = false,
            retainTranscript = false,
            quotaFallbackUsed = false,
        )

        assertEquals("TechCorp", summary.importantDetails["company"])
        assertFalse(summary.importantDetails.containsKey("otp"))
        assertTrue(summary.deadlines.any { "tomorrow" in it.lowercase() })
        assertTrue(summary.retainedTranscript.isEmpty())
        assertEquals(42L, summary.durationSeconds)
    }
}
