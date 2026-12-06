package app.shilex.android.call.engine

import app.shilex.android.call.model.CallSessionState
import app.shilex.android.call.model.CallTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSessionStateMachineTest {
    @Test
    fun preventsDuplicateAndConcurrentCalls() {
        val sm = CallSessionStateMachine(dedupWindowMs = 5_000L)
        assertTrue(sm.beginIncoming("call-1", "+919876543210", CallTransport.DIRECT_P2P, 1_000L) is CallSessionStateMachine.Transition.Ok)
        assertTrue(sm.beginIncoming("call-2", "+919811112222", CallTransport.DIRECT_P2P, 2_000L) is CallSessionStateMachine.Transition.Rejected)

        sm.complete("+919876543210", failed = false, nowMillis = 2_500L)
        // Same call ID or same number inside cooldown rejected.
        assertTrue(sm.beginIncoming("call-1", "+919876543210", CallTransport.DIRECT_P2P, 3_000L) is CallSessionStateMachine.Transition.Rejected)
        assertTrue(sm.beginIncoming("call-3", "+919876543210", CallTransport.DIRECT_P2P, 4_000L) is CallSessionStateMachine.Transition.Rejected)

        // After dedup window passes, new call succeeds.
        assertTrue(sm.beginIncoming("call-4", "+919876543210", CallTransport.DIRECT_P2P, 10_000L) is CallSessionStateMachine.Transition.Ok)
    }

    @Test
    fun simulatorNeverAllowsFakeTakeoverWhileP2pDoes() {
        val sim = CallSessionStateMachine()
        sim.beginIncoming("s1", "100", CallTransport.SIMULATOR)
        sim.advance(CallSessionState.ANSWERING)
        sim.advance(CallSessionState.CONSENT_DISCLOSURE)
        sim.advance(CallSessionState.ACTIVE_AI)
        val simTakeover = sim.advance(CallSessionState.USER_TAKEOVER)
        assertTrue(simTakeover is CallSessionStateMachine.Transition.Rejected)

        val p2p = CallSessionStateMachine()
        p2p.beginIncoming("p1", "192.168.1.5", CallTransport.DIRECT_P2P)
        p2p.advance(CallSessionState.ANSWERING)
        p2p.advance(CallSessionState.CONSENT_DISCLOSURE)
        p2p.advance(CallSessionState.ACTIVE_AI)
        val p2pTakeover = p2p.advance(CallSessionState.USER_TAKEOVER)
        assertTrue(p2pTakeover is CallSessionStateMachine.Transition.Ok)
        assertEquals(CallSessionState.USER_TAKEOVER, p2p.state)
    }
}
