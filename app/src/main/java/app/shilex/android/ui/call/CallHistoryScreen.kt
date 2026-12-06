package app.shilex.android.ui.call

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallUrgency
import app.shilex.android.call.summary.CallSummary
import app.shilex.android.call.summary.PostCallActions
import app.shilex.android.ui.Accent
import app.shilex.android.ui.Muted
import app.shilex.android.ui.Pill
import app.shilex.android.ui.Section
import app.shilex.android.ui.Warning
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CallHistoryScreen(
    summaries: List<CallSummary>,
    onDeleteSummary: (String) -> Unit,
    onClearAll: () -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<CallCategory?>(null) }
    var actionNote by remember { mutableStateOf<String?>(null) }

    val filtered = remember(summaries, query, selectedCategory) {
        val q = query.trim().lowercase()
        summaries.filter { s ->
            (selectedCategory == null || s.category == selectedCategory) && (
                q.isEmpty() ||
                    s.callerName.lowercase().contains(q) ||
                    s.callerNumber.lowercase().contains(q) ||
                    s.reason.lowercase().contains(q) ||
                    s.conciseSummary.lowercase().contains(q) ||
                    s.importantDetails.values.any { it.lowercase().contains(q) }
                )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Section("Search call summaries") {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search caller, reason, company, deadline...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(vertical = 6.dp),
            ) {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { selectedCategory = null },
                    label = { Text("All") },
                )
                listOf(
                    CallCategory.EMERGENCY,
                    CallCategory.RECRUITMENT,
                    CallCategory.DELIVERY,
                    CallCategory.FAMILY,
                    CallCategory.PROMOTIONAL,
                    CallCategory.SUSPECTED_SCAM,
                ).forEach { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                        label = { Text(cat.label) },
                    )
                }
            }
            if (summaries.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClearAll) { Text("Delete all history") }
                }
            }
        }

        actionNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Accent) }

        if (filtered.isEmpty()) {
            Section("Call history") {
                Text(
                    "No call summaries yet. Run a test call or P2P call to see structured summaries here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        } else {
            filtered.forEach { summary ->
                CallSummaryCard(
                    summary = summary,
                    onCallBack = {
                        if (!PostCallActions.openDialer(context, summary.callerNumber)) {
                            actionNote = "No phone number available to dial."
                        }
                    },
                    onWhatsApp = {
                        if (!PostCallActions.draftWhatsApp(context, summary.callerNumber, summary)) {
                            actionNote = "WhatsApp draft requires a valid phone number."
                        }
                    },
                    onSms = {
                        if (!PostCallActions.draftSms(context, summary.callerNumber, summary)) {
                            actionNote = "SMS draft requires a valid phone number."
                        }
                    },
                    onRemind = { actionNote = PostCallActions.createReminder(context, summary) },
                    onCalendar = { PostCallActions.addCalendarEvent(context, summary) },
                    onSaveContact = { PostCallActions.saveContact(context, summary) },
                    onDelete = { onDeleteSummary(summary.id) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CallSummaryCard(
    summary: CallSummary,
    onCallBack: () -> Unit,
    onWhatsApp: () -> Unit,
    onSms: () -> Unit,
    onRemind: () -> Unit,
    onCalendar: () -> Unit,
    onSaveContact: () -> Unit,
    onDelete: () -> Unit,
) {
    val whenText = remember(summary.timestampMillis) {
        Instant.ofEpochMilli(summary.timestampMillis)
            .atZone(ZoneId.systemDefault())
            .format(TIME_FORMAT)
    }
    val urgencyColor = when (summary.urgency) {
        CallUrgency.EMERGENCY -> MaterialTheme.colorScheme.error
        CallUrgency.HIGH -> Warning
        else -> Accent
    }

    Section(null) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(summary.callerName.ifBlank { summary.callerNumber.ifBlank { "Unknown Caller" } }, style = MaterialTheme.typography.titleMedium)
                Text("$whenText · ${summary.durationSeconds}s · ${summary.transport.label}", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            TextButton(onClick = onDelete) { Text("Delete") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Pill(summary.category.label, Accent)
            Pill(summary.urgency.label, urgencyColor)
            if (summary.takenOverByOwner) Pill("Owner took over", Accent, dot = false)
            if (summary.quotaFallbackUsed) Pill("Offline fallback", Warning, dot = false)
        }
        Spacer(Modifier.height(6.dp))
        Text("Reason: ${summary.reason}", style = MaterialTheme.typography.bodyMedium)
        Text(summary.conciseSummary, style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 2.dp))

        if (summary.importantDetails.isNotEmpty()) {
            Text(
                "Details: ${summary.importantDetails.entries.joinToString { "${it.key}: ${it.value}" }}",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (summary.deadlines.isNotEmpty()) {
            Text("Deadlines: ${summary.deadlines.joinToString()}", style = MaterialTheme.typography.bodySmall, color = Warning)
        }
        if (summary.requestedActions.isNotEmpty()) {
            Text("Actions: ${summary.requestedActions.joinToString(" · ")}", style = MaterialTheme.typography.bodySmall)
        }
        Text("Callback: ${summary.callbackRecommendation}", style = MaterialTheme.typography.bodySmall, color = Accent)

        if (summary.retainedTranscript.isNotEmpty()) {
            Text("Retained transcript (${summary.retainedTranscript.size} turns):", style = MaterialTheme.typography.labelMedium, color = Muted, modifier = Modifier.padding(top = 6.dp))
            summary.retainedTranscript.take(6).forEach { turn ->
                Text("${turn.speaker.name}: ${turn.text}", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
        ) {
            AssistChip(onClick = onCallBack, label = { Text("Call back") })
            AssistChip(onClick = onWhatsApp, label = { Text("WhatsApp") })
            AssistChip(onClick = onSms, label = { Text("SMS") })
            AssistChip(onClick = onRemind, label = { Text("Remind") })
            AssistChip(onClick = onCalendar, label = { Text("Calendar") })
            AssistChip(onClick = onSaveContact, label = { Text("Save contact") })
        }
    }
}

private val TIME_FORMAT = DateTimeFormatter.ofPattern("d MMM, h:mm a")
