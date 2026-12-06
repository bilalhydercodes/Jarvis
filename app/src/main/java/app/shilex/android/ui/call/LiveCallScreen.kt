package app.shilex.android.ui.call

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.shilex.android.call.model.CallSpeaker
import app.shilex.android.call.model.CallTransport
import app.shilex.android.call.model.CallUrgency
import app.shilex.android.call.model.LiveCallSnapshot
import app.shilex.android.ui.Accent
import app.shilex.android.ui.Muted
import app.shilex.android.ui.Pill
import app.shilex.android.ui.Section
import app.shilex.android.ui.Surface
import app.shilex.android.ui.Warning
import kotlinx.coroutines.delay

/** Live Call Monitoring interface inspired by Equal AI with JARVIS controls. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveCallScreen(
    snapshot: LiveCallSnapshot,
    onTakeOver: () -> String?,
    onEndCall: () -> Unit,
    onToggleMute: () -> Unit,
    onSendInstruction: (String) -> String?,
    onSimulatedCallerSpeak: (String) -> Unit,
) {
    var ownerInput by remember { mutableStateOf("") }
    var simCallerInput by remember { mutableStateOf("") }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    val listState = rememberLazyListState()

    LaunchedEffect(snapshot.callId) {
        while (true) {
            elapsedSec = ((System.currentTimeMillis() - snapshot.startedAtMillis) / 1000L).coerceAtLeast(0L)
            delay(1_000)
        }
    }

    LaunchedEffect(snapshot.transcript.size) {
        if (snapshot.transcript.isNotEmpty()) listState.animateScrollToItem(snapshot.transcript.lastIndex)
    }

    val urgencyColor = when (snapshot.urgency) {
        CallUrgency.EMERGENCY -> MaterialTheme.colorScheme.error
        CallUrgency.HIGH -> Warning
        CallUrgency.MEDIUM -> Accent
        CallUrgency.LOW -> Muted
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Surface, MaterialTheme.shapes.medium)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        snapshot.callerName.ifBlank { snapshot.callerNumber.ifBlank { "Unknown Caller" } },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (snapshot.callerNumber.isNotBlank()) {
                        Text(snapshot.callerNumber, style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                }
                Text("%02d:%02d".format(elapsedSec / 60, elapsedSec % 60), style = MaterialTheme.typography.titleMedium, color = Accent)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill(snapshot.category.label, Accent)
                Pill("Urgency: ${snapshot.urgency.label}", urgencyColor)
                Pill(snapshot.transport.label, Muted, dot = false)
                Pill(snapshot.connectionStatus, if (snapshot.quotaExhausted) Warning else Accent, dot = false)
            }
            Text("Intention: ${snapshot.currentIntention}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "AI: ${snapshot.aiStatus} · Consent: ${if (snapshot.consentObtained) "Given" else "Pending"}",
                style = MaterialTheme.typography.bodySmall,
                color = Muted,
            )
            if (snapshot.capturedDetails.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    snapshot.capturedDetails.forEach { (k, v) -> Pill("$k: $v", Accent, dot = false) }
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Surface, MaterialTheme.shapes.medium)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(snapshot.transcript) { turn ->
                val (tag, color) = when (turn.speaker) {
                    CallSpeaker.CALLER -> "Caller" to MaterialTheme.colorScheme.onSurface
                    CallSpeaker.JARVIS -> "JARVIS" to Accent
                    CallSpeaker.OWNER_NOTE -> "Your instruction" to Warning
                    CallSpeaker.SYSTEM -> "System" to Muted
                }
                Column(Modifier.fillMaxWidth()) {
                    Text(tag, style = MaterialTheme.typography.labelMedium, color = color)
                    Text(turn.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        Section("Guide JARVIS live") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                listOf("Ask what the salary range is", "Ask them to call back in 1 hour").forEach { quick ->
                    AssistChip(onClick = { feedbackMsg = onSendInstruction(quick) }, label = { Text(quick) })
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = ownerInput,
                    onValueChange = { ownerInput = it },
                    placeholder = { Text("Ask JARVIS to ask something...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = {
                        feedbackMsg = onSendInstruction(ownerInput)
                        if (feedbackMsg == null) ownerInput = ""
                    },
                ) { Text("Send") }
            }
        }

        if (snapshot.transport == CallTransport.SIMULATOR) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = simCallerInput,
                    onValueChange = { simCallerInput = it },
                    placeholder = { Text("Type simulated caller speech...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        if (simCallerInput.isNotBlank()) {
                            onSimulatedCallerSpeak(simCallerInput)
                            simCallerInput = ""
                        }
                    },
                ) { Text("Speak") }
            }
        }

        feedbackMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Warning) }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { feedbackMsg = onTakeOver() },
                enabled = snapshot.transport.supportsRealTakeover,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (snapshot.transport.supportsRealTakeover) "Take Over" else "Take Over (N/A Sim)")
            }
            OutlinedButton(onClick = onToggleMute) { Text(if (snapshot.monitorMuted) "Unmute" else "Mute") }
            Button(
                onClick = onEndCall,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) { Text("End") }
        }
    }
}
