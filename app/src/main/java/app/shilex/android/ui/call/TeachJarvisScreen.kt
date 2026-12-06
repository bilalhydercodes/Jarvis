package app.shilex.android.ui.call

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.shilex.android.call.rules.CallInstruction
import app.shilex.android.call.rules.InstructionConflict
import app.shilex.android.ui.Accent
import app.shilex.android.ui.Muted
import app.shilex.android.ui.Pill
import app.shilex.android.ui.Section
import app.shilex.android.ui.Warning

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeachJarvisScreen(
    instructions: List<CallInstruction>,
    conflicts: List<InstructionConflict>,
    onAdd: (String) -> String?,
    onEdit: (CallInstruction, String) -> String?,
    onToggle: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onSeedPresets: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<CallInstruction?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if (spoken.isNotBlank()) draft = spoken
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Section("Teach JARVIS") {
            Text(
                "Type or dictate call instructions in plain English, Hindi, or Hinglish. Rules stay isolated on your phone; callers cannot read or change them.",
                style = MaterialTheme.typography.bodySmall,
                color = Muted,
                modifier = Modifier.padding(top = 4.dp),
            )
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(if (editing != null) "Edit instruction" else "New call instruction") },
                placeholder = { Text("e.g. If a recruiter calls, collect name, company, role, and callback.") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            errorMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val currentEdit = editing
                        errorMsg = if (currentEdit != null) onEdit(currentEdit, draft) else onAdd(draft)
                        if (errorMsg == null) {
                            draft = ""
                            editing = null
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text(if (editing != null) "Save Edit" else "Teach") }
                OutlinedButton(
                    onClick = {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your call instruction")
                        }
                        runCatching { speechLauncher.launch(intent) }
                            .onFailure { errorMsg = "Speech input unavailable on this device." }
                    },
                ) { Text("Speak") }
                if (editing != null) {
                    TextButton(onClick = { editing = null; draft = "" }) { Text("Cancel") }
                }
            }
            Text("Quick examples:", style = MaterialTheme.typography.labelMedium, color = Muted, modifier = Modifier.padding(top = 8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    "If my mother calls, ask whether everything is okay.",
                    "If my friend calls, tell them I will call back.",
                    "If a recruiter calls, collect their name, company, position, and callback details.",
                    "If a delivery person calls, collect the delivery details without revealing sensitive information.",
                    "If a salesperson calls, politely decline their offer.",
                    "If anyone mentions an emergency, immediately notify me.",
                    "Handle my calls for the next two hours.",
                    "Never answer calls from spam.",
                ).forEach { example ->
                    AssistChip(onClick = { draft = example }, label = { Text(example.take(38) + if (example.length > 38) "…" else "") })
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        if (conflicts.isNotEmpty()) {
            Section("Rule conflicts resolved by priority") {
                conflicts.forEach { c ->
                    Text(c.reason, style = MaterialTheme.typography.bodySmall, color = Warning, modifier = Modifier.padding(vertical = 4.dp))
                }
            }
        }

        Section("Saved instructions (${instructions.size})") {
            if (instructions.isEmpty()) {
                Text("No instructions yet.", style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 4.dp))
                TextButton(onClick = onSeedPresets) { Text("Load starter presets") }
            } else {
                instructions.forEach { rule ->
                    InstructionItemRow(
                        rule = rule,
                        onToggle = { onToggle(rule.id, it) },
                        onEdit = { editing = rule; draft = rule.instructionText },
                        onDelete = { onDelete(rule.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstructionItemRow(
    rule: CallInstruction,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val expired = rule.isExpired()
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill(rule.scope.label, if (expired) Muted else Accent, dot = false)
                    Pill("P${rule.priority}", Muted, dot = false)
                    if (rule.targetCategory != null) Pill(rule.targetCategory.label, Accent, dot = false)
                    if (rule.contextCondition.isNotBlank()) Pill("When ${rule.contextCondition}", Warning, dot = false)
                    if (expired) Pill("Expired", MaterialTheme.colorScheme.error, dot = false)
                }
                Text(rule.instructionText, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
                if (rule.targetContactName.isNotBlank() || rule.targetNumber.isNotBlank()) {
                    Text(
                        "Target: ${listOf(rule.targetContactName, rule.targetNumber).filter { it.isNotBlank() }.joinToString(" / ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = rule.enabled, onCheckedChange = onToggle)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onEdit) { Text("Edit") }
            TextButton(onClick = onDelete) { Text("Delete") }
        }
    }
}
