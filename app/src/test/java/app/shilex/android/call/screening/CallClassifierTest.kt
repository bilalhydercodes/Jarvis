package app.shilex.android.call.screening

import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallUrgency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallClassifierTest {
    @Test
    fun classifiesContextualCallersAndProtectsImportantCalls() {
        val recruiter = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = "",
                isSavedContact = false,
                callerTranscript = "Hi, I am a recruiter calling about an interview opening.",
            ),
        )
        assertEquals(CallCategory.RECRUITMENT, recruiter.category)
        assertFalse(recruiter.canAutoReject)

        val emergency = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = "",
                isSavedContact = false,
                callerTranscript = "Please help, there is a medical emergency at the hospital!",
            ),
        )
        assertEquals(CallCategory.EMERGENCY, emergency.category)
        assertEquals(CallUrgency.EMERGENCY, emergency.urgency)
        assertFalse(emergency.canAutoReject)

        val scam = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = "",
                isSavedContact = false,
                callerTranscript = "Your bank KYC suspended, share OTP immediately.",
            ),
        )
        assertEquals(CallCategory.SUSPECTED_SCAM, scam.category)
        assertTrue(scam.canAutoReject)

        val savedFriend = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = "Rohan",
                isSavedContact = true,
                callerTranscript = "Hey bro free for credit card discussion?",
            ),
        )
        // Saved contacts are never auto-rejected by AI heuristic.
        assertFalse(savedFriend.canAutoReject)
    }
}
