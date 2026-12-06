package app.shilex.android.call.engine

import app.shilex.android.call.model.CallSessionState
import app.shilex.android.call.model.CallTransport

/**
 * Deterministic state machine for call sessions. Enforces:
 * - Duplicate call prevention (same callId or rapid repeat within dedup window).
 * - Concurrent call protection (only one active call session at a time).
 * - Valid state transitions including verified takeover vs simulator denial.
 * - Safe shutdown recovery back to [CallSessionState.IDLE].
 */
class CallSessionStateMachine(private val dedupWindowMs: Long = 5_000L) {
    var activeCallId: String? = null
        private set
    var state: CallSessionState = CallSessionState.IDLE
        private set
    var transport: CallTransport? = null
        private set

    private val recentIds = linkedMapOf<String, Long>()
    private var lastEndedNumber: String = ""
    private var lastEndedAt: Long = 0L

    sealed interface Transition {
        data class Ok(val state: CallSessionState) : Transition
        data class Rejected(val reason: String) : Transition
    }

    @Synchronized
    fun beginIncoming(
        callId: String,
        callerNumber: String,
        transport: CallTransport,
        nowMillis: Long = System.currentTimeMillis(),
    ): Transition {
        pruneRecent(nowMillis)
        if (callId.isBlank()) return Transition.Rejected("Blank call ID.")
        if (!state.terminal) {
            return Transition.Rejected("Another call ($activeCallId) is already active in state $state.")
        }
        if (callId in recentIds) {
            return Transition.Rejected("Duplicate call event ignored ($callId).")
        }
        val norm = callerNumber.filter(Char::isDigit).takeLast(10)
        if (norm.length >= 6 && norm == lastEndedNumber && nowMillis - lastEndedAt < dedupWindowMs) {
            return Transition.Rejected("Duplicate call from same number within cooldown.")
        }
        activeCallId = callId
        this.transport = transport
        state = CallSessionState.RINGING
        recentIds[callId] = nowMillis
        return Transition.Ok(state)
    }

    @Synchronized
    fun advance(next: CallSessionState): Transition {
        val current = state
        if (current.terminal && next != CallSessionState.RINGING) {
            return Transition.Rejected("Cannot transition from terminal state $current to $next.")
        }
        if (next == CallSessionState.USER_TAKEOVER && transport?.supportsRealTakeover != true) {
            return Transition.Rejected("Takeover requires a real connected audio leg; simulator cannot bridge calls.")
        }
        if (!isValidStep(current, next)) {
            return Transition.Rejected("Invalid transition $current -> $next.")
        }
        state = next
        return Transition.Ok(state)
    }

    @Synchronized
    fun complete(callerNumber: String = "", failed: Boolean = false, nowMillis: Long = System.currentTimeMillis()): CallSessionState {
        lastEndedNumber = callerNumber.filter(Char::isDigit).takeLast(10)
        lastEndedAt = nowMillis
        state = if (failed) CallSessionState.FAILED else CallSessionState.COMPLETED
        return state
    }

    @Synchronized
    fun resetToIdle() {
        activeCallId = null
        transport = null
        state = CallSessionState.IDLE
    }

    private fun isValidStep(from: CallSessionState, to: CallSessionState): Boolean = when (from) {
        CallSessionState.RINGING -> to in setOf(
            CallSessionState.DELAY_WAITING,
            CallSessionState.ANSWERING,
            CallSessionState.CONSENT_DISCLOSURE,
            CallSessionState.ENDING,
            CallSessionState.FAILED,
        )
        CallSessionState.DELAY_WAITING -> to in setOf(
            CallSessionState.ANSWERING,
            CallSessionState.USER_TAKEOVER,
            CallSessionState.ENDING,
            CallSessionState.FAILED,
        )
        CallSessionState.ANSWERING -> to in setOf(
            CallSessionState.CONSENT_DISCLOSURE,
            CallSessionState.ACTIVE_AI,
            CallSessionState.USER_TAKEOVER,
            CallSessionState.ENDING,
            CallSessionState.FAILED,
        )
        CallSessionState.CONSENT_DISCLOSURE -> to in setOf(
            CallSessionState.ACTIVE_AI,
            CallSessionState.USER_TAKEOVER,
            CallSessionState.ENDING,
            CallSessionState.SUMMARIZING,
            CallSessionState.FAILED,
        )
        CallSessionState.ACTIVE_AI -> to in setOf(
            CallSessionState.USER_TAKEOVER,
            CallSessionState.ENDING,
            CallSessionState.SUMMARIZING,
            CallSessionState.FAILED,
        )
        CallSessionState.USER_TAKEOVER -> to in setOf(
            CallSessionState.ENDING,
            CallSessionState.SUMMARIZING,
            CallSessionState.COMPLETED,
            CallSessionState.FAILED,
        )
        CallSessionState.ENDING -> to in setOf(
            CallSessionState.SUMMARIZING,
            CallSessionState.COMPLETED,
            CallSessionState.FAILED,
        )
        CallSessionState.SUMMARIZING -> to in setOf(
            CallSessionState.COMPLETED,
            CallSessionState.FAILED,
        )
        CallSessionState.IDLE, CallSessionState.COMPLETED, CallSessionState.FAILED -> false
    }

    private fun pruneRecent(nowMillis: Long) {
        val iter = recentIds.entries.iterator()
        while (iter.hasNext()) {
            if (nowMillis - iter.next().value > dedupWindowMs * 6) iter.remove()
        }
    }
}
