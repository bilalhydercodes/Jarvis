package app.shilex.android.ui.call

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.shilex.android.assistant.Languages
import app.shilex.android.call.model.CallHandlingMode
import app.shilex.android.call.summary.PostCallActions
import app.shilex.android.ui.Accent
import app.shilex.android.ui.InfoRow
import app.shilex.android.ui.Muted
import app.shilex.android.ui.Pill
import app.shilex.android.ui.Section
import app.shilex.android.ui.SwitchRow
import app.shilex.android.ui.Warning

private enum class CallSubTab(val label: String) {
    OVERVIEW("Dashboard"),
    TEACH("Teach JARVIS"),
    HISTORY("History"),
    TEST_LAB("Test & P2P"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CallDashboardScreen(vm: CallViewModel = viewModel()) {
    val liveCall by vm.liveCall.collectAsStateWithLifecycle()
    val summaries by vm.summaries.collectAsStateWithLifecycle()
    val alerts by vm.alerts.collectAsStateWithLifecycle()
    val hwReport by vm.lastHardwareReport.collectAsStateWithLifecycle()
    val health by vm.healthReport.collectAsStateWithLifecycle()
    val diagnostics by vm.diagnostics.collectAsStateWithLifecycle()
    val p2pStatus by vm.p2pStatus.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleResumeEffect(Unit) {
        vm.refreshInstructions()
        vm.syncCellularWatcherNow()
        onPauseOrDispose { }
    }

    // Automatically open Live Call Monitoring screen whenever a call is active.
    liveCall?.let { snap ->
        LiveCallScreen(
            snapshot = snap,
            onTakeOver = vm::takeOverCall,
            onEndCall = vm::endActiveCall,
            onToggleMute = vm::toggleMuteMonitor,
            onSendInstruction = vm::sendOwnerInstruction,
            onSimulatedCallerSpeak = vm::sendSimulatedCallerSpeech,
        )
        return
    }

    var subTab by rememberSaveable { mutableIntStateOf(0) }
    val quota = vm.quotaState()
    val now = System.currentTimeMillis()
    val pausedRemainingMin = ((vm.pausedUntilMillis - now) / 60_000L).coerceAtLeast(0L)
    val isPaused = vm.pausedUntilMillis > now

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.padding(top = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Call Intelligence", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Zero-cost AI call assistant · Free Gemini tier only",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
                Pill(
                    text = when {
                        !vm.assistantEnabled -> "OFF"
                        isPaused -> "Paused (${pausedRemainingMin}m)"
                        else -> "Active"
                    },
                    color = when {
                        !vm.assistantEnabled -> Muted
                        isPaused -> Warning
                        else -> Accent
                    },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp),
            ) {
                CallSubTab.entries.forEach { tab ->
                    FilterChip(
                        selected = subTab == tab.ordinal,
                        onClick = { subTab = tab.ordinal },
                        label = { Text(tab.label) },
                    )
                }
            }
        }

        // Unacknowledged emergency alerts always surface at the top.
        val openAlerts = alerts.filterNot { it.acknowledged }
        if (openAlerts.isNotEmpty()) {
            Section("Emergency Alerts") {
                openAlerts.forEach { alert ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text("${alert.callerLabel}: ${alert.reason}", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (alert.callerNumber.isNotBlank()) {
                                OutlinedButton(onClick = { PostCallActions.openDialer(context, alert.callerNumber) }) {
                                    Text("Call Back")
                                }
                            }
                            TextButton(onClick = { vm.acknowledgeEmergency(alert.id) }) { Text("Dismiss") }
                        }
                    }
                }
            }
        }

        when (CallSubTab.entries[subTab]) {
            CallSubTab.OVERVIEW -> {
                Section("Assistant Control") {
                    SwitchRow(
                        "Call Assistant",
                        "When ON, JARVIS handles Direct P2P calls and (if enabled) Call Screening / Speakerphone PoC.",
                        vm.assistantEnabled,
                    ) { vm.setCallAssistantEnabled(it) }

                    Text("Pause assistant:", style = MaterialTheme.typography.labelMedium, color = Muted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(vertical = 6.dp),
                    ) {
                        listOf(15, 30, 60, 120).forEach { mins ->
                            AssistChip(
                                onClick = { vm.pauseForMinutes(mins) },
                                label = { Text(if (mins >= 60) "${mins / 60}h" else "${mins}m") },
                            )
                        }
                        if (isPaused) {
                            AssistChip(onClick = vm::clearPause, label = { Text("Resume now") })
                        }
                    }

                    Text("Your current context:", style = MaterialTheme.typography.labelMedium, color = Muted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(vertical = 6.dp),
                    ) {
                        listOf("busy", "meeting", "sleeping", "driving", "studying", "available").forEach { ctx ->
                            FilterChip(
                                selected = vm.userContext == ctx,
                                onClick = { vm.updateUserContext(ctx) },
                                label = { Text(ctx.replaceFirstChar { it.uppercase() }) },
                            )
                        }
                    }
                }

                Section("Zero-Cost & Free-Tier Guard") {
                    InfoRow(
                        "Active model",
                        if (vm.hasGeminiKey()) {
                            "${vm.currentFreeTierModel()} · Strict free-tier filter is ${if (vm.strictFreeTierOnly) "ON" else "OFF"}."
                        } else {
                            "No Gemini key saved yet; runs local offline fallback at ₹0."
                        },
                    )
                    if (quota.exhausted) {
                        InfoRow("Quota circuit breaker", "${quota.reason} Switched to offline fallback.") {
                            TextButton(onClick = vm::resetQuotaBreaker) { Text("Reset") }
                        }
                    }
                    SwitchRow(
                        "Strict free-tier models only",
                        "Never selects or upgrades to paid-only Gemini models (Pro, Ultra, Argon, Neon, Carbon).",
                        vm.strictFreeTierOnly,
                    ) { vm.setStrictFreeTier(it) }
                    InfoRow(
                        "Max call duration cap: ${vm.maxCallDurationSeconds}s",
                        "Bounds token usage on free-tier keys.",
                    )
                    Slider(
                        value = vm.maxCallDurationSeconds.toFloat(),
                        onValueChange = { vm.setMaxCallDuration(it.toInt()) },
                        valueRange = 30f..300f,
                    )
                }

                Section("Call Handling Preferences") {
                    CallHandlingMode.entries.forEach { mode ->
                        FilterChip(
                            selected = vm.handlingMode == mode,
                            onClick = { vm.updateHandlingMode(mode) },
                            label = { Text(mode.label) },
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    Text(vm.handlingMode.detail, style = MaterialTheme.typography.bodySmall, color = Muted)
                    InfoRow("Auto-answer delay: ${vm.answerDelaySeconds}s", "Delay before JARVIS answers incoming calls.")
                    Slider(
                        value = vm.answerDelaySeconds.toFloat(),
                        onValueChange = { vm.setAnswerDelay(it.toInt()) },
                        valueRange = 0f..25f,
                    )
                }

                Section("Voice & Languages") {
                    Text("Call voice:", style = MaterialTheme.typography.labelMedium, color = Muted, modifier = Modifier.padding(top = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                        listOf("Puck", "Aoede", "Charon", "Kore", "Fenrir").forEach { v ->
                            FilterChip(
                                selected = vm.callVoice == v,
                                onClick = { vm.setVoiceAndLanguage(v, vm.callLanguage) },
                                label = { Text(v) },
                            )
                        }
                    }
                    Text("Call language:", style = MaterialTheme.typography.labelMedium, color = Muted, modifier = Modifier.padding(top = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                        listOf(
                            Languages.AUTO to "Auto-detect",
                            "en" to "English",
                            "hi" to "Hindi",
                            Languages.HINGLISH to "Hinglish",
                            "kn" to "Kannada",
                            "ta" to "Tamil",
                        ).forEach { (code, label) ->
                            FilterChip(
                                selected = vm.callLanguage == code,
                                onClick = { vm.setVoiceAndLanguage(vm.callVoice, code) },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                Section("Privacy & Retention") {
                    SwitchRow(
                        "Retain call audio recordings",
                        "OFF by default. Audio stays strictly ephemeral during calls.",
                        vm.retainAudio,
                    ) { vm.setPrivacyRetention(it, vm.retainTranscript) }
                    SwitchRow(
                        "Retain full verbatim transcripts",
                        "OFF by default. Only structured summaries are stored unless you opt in.",
                        vm.retainTranscript,
                    ) { vm.setPrivacyRetention(vm.retainAudio, it) }
                }

                Section("Assistant Health Check") {
                    health?.checks?.forEach { item ->
                        InfoRow(
                            item.title,
                            item.detail,
                            trailing = {
                                Pill(if (item.ok) "OK" else "Check", if (item.ok) Accent else Warning, dot = false)
                            },
                        )
                    }
                    Button(
                        onClick = { vm.runHealthCheck() },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    ) { Text("Run Health Check") }
                }
            }

            CallSubTab.TEACH -> TeachJarvisScreen(
                instructions = vm.instructions,
                conflicts = vm.conflicts,
                onAdd = vm::addTeachInstruction,
                onEdit = vm::updateInstructionText,
                onToggle = vm::toggleInstruction,
                onDelete = vm::deleteInstruction,
                onSeedPresets = vm::seedStarterInstructions,
            )

            CallSubTab.HISTORY -> CallHistoryScreen(
                summaries = summaries,
                onDeleteSummary = vm::deleteSummary,
                onClearAll = vm::clearAllCallData,
            )

            CallSubTab.TEST_LAB -> CallTestLabScreen(
                p2pStatus = p2pStatus,
                speakerphonePocEnabled = vm.speakerphonePocEnabled,
                pocAudioSource = vm.pocAudioSource,
                pocAudioUsage = vm.pocAudioUsage,
                hardwareReport = hwReport,
                diagnostics = diagnostics,
                onTogglePoc = vm::setSpeakerphonePoc,
                onSetAudioProbe = vm::setAudioProbe,
                onPermissionsChanged = vm::syncCellularWatcherNow,
                onRemoteCallerHeardAi = vm::setRemoteCallerHeardAi,
                onStartP2pReceiver = vm::startP2pReceiver,
                onStopP2pReceiver = vm::stopP2pReceiver,
                onDiscoverPeers = vm::startP2pDiscovery,
                onPlaceP2pCall = vm::placeP2pCall,
                onHangUpP2pCaller = vm::hangUpP2pCaller,
                onRecordTwoPhoneCheck = vm::recordTwoPhoneCheck,
                onStartSimulator = vm::startSimulatedCall,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
