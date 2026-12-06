package app.shilex.android.call.rules

import app.shilex.android.call.model.CallCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeachRulesTest {
    @Test
    fun parsesAllCoreTeachExamples() {
        val now = 1_000_000L

        val mom = TeachParser.parse("If my mother calls, ask whether everything is okay.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(InstructionScope.CONTACT, mom.instruction.scope)
        assertEquals("Mother", mom.instruction.targetContactName)

        val friend = TeachParser.parse("If my friend calls, tell them I will call back.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(InstructionScope.CATEGORY, friend.instruction.scope)
        assertEquals(CallCategory.FRIENDS, friend.instruction.targetCategory)

        val recruiter = TeachParser.parse(
            "If a recruiter calls, collect their name, company, position, and callback details.",
            now,
        ) as TeachParser.ParseResult.Parsed
        assertEquals(CallCategory.RECRUITMENT, recruiter.instruction.targetCategory)

        val delivery = TeachParser.parse(
            "If a delivery person calls, collect the delivery details without revealing sensitive information.",
            now,
        ) as TeachParser.ParseResult.Parsed
        assertEquals(CallCategory.DELIVERY, delivery.instruction.targetCategory)

        val sales = TeachParser.parse("If a salesperson calls, politely decline their offer.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(CallCategory.PROMOTIONAL, sales.instruction.targetCategory)

        val emergency = TeachParser.parse("If anyone mentions an emergency, immediately notify me.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(InstructionScope.EMERGENCY_ESCALATE, emergency.instruction.scope)

        val temp = TeachParser.parse("Handle my calls for the next two hours.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(InstructionScope.TEMPORARY, temp.instruction.scope)
        assertNotNull(temp.instruction.expiresAtMillis)
        assertEquals(now + 2 * 3_600_000L, temp.instruction.expiresAtMillis)

        val never = TeachParser.parse("Never answer calls from Rahul.", now)
            as TeachParser.ParseResult.Parsed
        assertEquals(InstructionScope.NEVER_ANSWER, never.instruction.scope)
        assertEquals("Rahul", never.instruction.targetContactName)
    }

    @Test
    fun rejectsSecretsInInstructions() {
        val res = TeachParser.parse("If bank calls, tell them my UPI PIN is 1234.")
        assertTrue(res is TeachParser.ParseResult.Rejected)
    }

    @Test
    fun resolvesPriorityExpirationAndConflicts() {
        val now = 10_000L
        val contactRule = (TeachParser.parse("If Rahul calls, ask him to wait.", now) as TeachParser.ParseResult.Parsed).instruction
        val neverRule = (TeachParser.parse("Never answer calls from Rahul.", now + 10) as TeachParser.ParseResult.Parsed).instruction
        val expiredRule = (TeachParser.parse("Handle my calls for the next 10 minutes.", now - 700_000L) as TeachParser.ParseResult.Parsed).instruction

        val resolved = InstructionResolver.resolve(
            all = listOf(contactRule, neverRule, expiredRule),
            callerName = "Rahul Sharma",
            callerNumber = "+919876543210",
            category = CallCategory.FRIENDS,
            userContext = "busy",
            nowMillis = now,
        )
        assertTrue(resolved.shouldNeverAnswer)
        assertFalse(resolved.forceHandleAll) // expired rule excluded
        assertTrue(resolved.conflicts.isNotEmpty())
        assertEquals(InstructionScope.NEVER_ANSWER, resolved.conflicts.first().primary.scope)
    }
}
