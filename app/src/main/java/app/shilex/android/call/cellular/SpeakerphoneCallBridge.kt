package app.shilex.android.call.cellular

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import app.shilex.android.Diag
import app.shilex.android.audio.EchoCanceller
import app.shilex.android.audio.pcmLevel
import app.shilex.android.live.LiveProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Experimental zero-cost cellular call PoC using ONLY permitted public Android APIs:
 * 1. Answers incoming cellular ring via [TelecomManager.acceptRingingCall] (`ANSWER_PHONE_CALLS`).
 * 2. Routes audio to the loudspeaker via [AudioManager] (`MODIFY_AUDIO_SETTINGS`).
 * 3. Probes [AudioRecord] with selectable permitted source (`VOICE_RECOGNITION` / `MIC` / `VOICE_COMMUNICATION`)
 *    to detect whether Android 10+ concurrent capture / OEM HAL silences the mic during `MODE_IN_CALL`.
 * 4. Runs SpeexDSP [EchoCanceller] against our own playback reference ring so JARVIS's own output
 *    is suppressed before reaching Gemini Live.
 * 5. Plays Gemini audio via [AudioTrack] with selectable [AudioAttributes] usage to test whether
 *    acoustic coupling reaches the cellular uplink on Phone A.
 *
 * No root, no hidden APIs, no `CAPTURE_AUDIO_OUTPUT`, no security bypasses.
 */
class SpeakerphoneCallBridge(
    private val context: Context,
    private val audioSourceName: String,
    private val audioUsageName: String,
    private val onCallerPcm: (ByteArray) -> Unit,
    private val onDiagnostic: (HardwareTestReport) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "poc-speaker") }

    @Volatile private var running = false
    private var captureThread: Thread? = null
    private var track: AudioTrack? = null
    private var trackRate = 0

    private val aec = EchoCanceller.create()
    private val micShorts = ShortArray(EchoCanceller.CHUNK)
    private val refShorts = ShortArray(EchoCanceller.CHUNK)
    private val refRing = ShortArray(REF_RING_SAMPLES)
    private var refWritten = 0L
    private var resamplePos = 0.0

    @Volatile private var previousSpeakerOn = false
    @Volatile private var answerAttempted = false
    @Volatile private var answerSucceeded = false
    @Volatile private var speakerActivated = false
    @Volatile private var recordInit = false
    @Volatile private var totalFrames = 0
    @Volatile private var nonZeroFrames = 0
    @Volatile private var maxRawRms = 0
    @Volatile private var maxCleanRms = 0
    @Volatile private var playedChunks = 0
    @Volatile private var blockerNote: String? = null

    data class AnswerResult(
        val invoked: Boolean,
        val method: String,
        val error: String? = null,
    )

    @SuppressLint("MissingPermission")
    fun invokeAnswerApi(): AnswerResult {
        answerAttempted = true
        val inCall = JarvisInCallService.instance
        if (inCall != null) {
            val ok = inCall.answerCurrentCall()
            answerSucceeded = ok
            if (ok) return AnswerResult(true, "InCallService.Call.answer()", null)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            blockerNote = "ANSWER_PHONE_CALLS permission missing."
            answerSucceeded = false
            return AnswerResult(false, "TelecomManager.acceptRingingCall()", blockerNote)
        }
        return try {
            @Suppress("DEPRECATION")
            val tm = telecom ?: return AnswerResult(false, "TelecomManager.acceptRingingCall()", "TelecomManager unavailable.")
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
            answerSucceeded = true
            AnswerResult(true, "TelecomManager.acceptRingingCall()", null)
        } catch (t: Throwable) {
            blockerNote = "acceptRingingCall failed: ${t.javaClass.simpleName}: ${t.message}"
            Diag.w("poc: acceptRingingCall failed (${t.javaClass.simpleName})")
            answerSucceeded = false
            AnswerResult(false, "TelecomManager.acceptRingingCall()", blockerNote)
        }
    }

    @SuppressLint("MissingPermission")
    fun hangUpCellularCall(): Boolean {
        JarvisInCallService.instance?.let {
            if (it.disconnectCurrentCall()) return true
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return runCatching {
            @Suppress("DEPRECATION")
            telecom?.endCall() ?: false
        }.getOrDefault(false)
    }

    fun enableSpeakerphone(): Boolean {
        previousSpeakerOn = isSpeakerCurrentlyOn()
        val inCallOk = JarvisInCallService.instance?.setSpeakerRoute(true) == true
        val amOk = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audioManager?.availableCommunicationDevices
                    ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    audioManager.setCommunicationDevice(speaker)
                } else {
                    @Suppress("DEPRECATION")
                    audioManager?.isSpeakerphoneOn = true
                    true
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager?.isSpeakerphoneOn = true
                true
            }
        }.getOrDefault(false)
        speakerActivated = inCallOk || amOk || isSpeakerCurrentlyOn()
        if (!speakerActivated) {
            blockerNote = blockerNote ?: "Could not route audio to built-in speakerphone during call."
        }
        return speakerActivated
    }

    @SuppressLint("MissingPermission")
    fun startAudioLoop(): Boolean {
        if (running) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            blockerNote = "RECORD_AUDIO permission missing."
            return false
        }
        val rate = LiveProtocol.INPUT_SAMPLE_RATE
        val chunkBytes = EchoCanceller.CHUNK * 2
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = resolveAudioSource(audioSourceName)
        val record = runCatching {
            AudioRecord(
                source,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, chunkBytes * 4),
            )
        }.getOrNull()

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            recordInit = false
            blockerNote = "AudioRecord failed to initialize with $audioSourceName during cellular call."
            emitSnapshot()
            return false
        }
        recordInit = true
        running = true
        runCatching { record.startRecording() }.onFailure {
            running = false
            record.release()
            blockerNote = "AudioRecord.startRecording rejected (${it.javaClass.simpleName})."
            emitSnapshot()
            return false
        }

        captureThread = Thread({
            val buf = ByteArray(chunkBytes)
            while (running) {
                val read = record.read(buf, 0, buf.size)
                if (read <= 0) continue
                totalFrames++
                val chunk = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                val rawLevel = pcmLevel(chunk)
                if (rawLevel > maxRawRms) maxRawRms = rawLevel
                if (hasNonZeroAudio(chunk)) nonZeroFrames++

                val cleaned = cleanWithAec(chunk)
                val cleanLevel = pcmLevel(cleaned)
                if (cleanLevel > maxCleanRms) maxCleanRms = cleanLevel

                if (totalFrames == 30 && nonZeroFrames == 0) {
                    blockerNote = "Android concurrent-capture policy / HAL returned all-zero PCM frames during MODE_IN_CALL."
                }
                onCallerPcm(cleaned)
            }
            runCatching { record.stop() }
            record.release()
        }, "poc-mic").apply { start() }
        return true
    }

    fun playAiAudio(pcm: ByteArray, sampleRate: Int) {
        if (!running) return
        writer.execute {
            if (!running) return@execute
            val out = ensureTrack(sampleRate) ?: return@execute
            appendReference(pcm, sampleRate)
            out.write(pcm, 0, pcm.size)
            playedChunks++
        }
    }

    fun interruptPlayback() {
        writer.execute {
            track?.run {
                runCatching {
                    pause()
                    flush()
                    play()
                }
            }
            synchronized(refRing) {
                refRing.fill(0)
                refWritten = 0L
            }
        }
    }

    fun stop(): HardwareTestReport {
        running = false
        captureThread?.join(500)
        captureThread = null
        writer.execute {
            runCatching {
                track?.stop()
                track?.release()
            }
            track = null
            trackRate = 0
        }
        restoreSpeakerphone()
        aec?.close()
        val report = currentReport()
        onDiagnostic(report)
        return report
    }

    fun currentReport(): HardwareTestReport {
        val detectedBlocker = blockerNote ?: when {
            answerAttempted && !answerSucceeded -> "TelecomManager.acceptRingingCall did not answer call."
            !recordInit -> "Microphone capture unavailable during cellular call."
            totalFrames >= 10 && nonZeroFrames == 0 -> "Mic captured silence (zeroed by Android concurrent-capture / HAL)."
            else -> null
        }
        return HardwareTestReport(
            androidApiLevel = Build.VERSION.SDK_INT,
            deviceManufacturer = Build.MANUFACTURER.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            audioSourceUsed = audioSourceName,
            audioUsageUsed = audioUsageName,
            autoAnswerAttempted = answerAttempted,
            autoAnswerSucceeded = answerSucceeded,
            speakerphoneActivated = speakerActivated,
            audioRecordInitialized = recordInit,
            totalFramesRead = totalFrames,
            nonZeroFrames = nonZeroFrames,
            maxRawMicRms = maxRawRms,
            maxCleanedMicRms = maxCleanRms,
            speexAecActive = aec != null,
            audioTrackPlayedChunks = playedChunks,
            hardwareBlockerDetected = detectedBlocker,
        )
    }

    private fun emitSnapshot() = onDiagnostic(currentReport())

    private fun cleanWithAec(pcm: ByteArray): ByteArray {
        val canceller = aec ?: return pcm
        if (pcm.size != EchoCanceller.CHUNK * 2) return pcm
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(micShorts)
        readReferenceWindow(refShorts)
        canceller.process(micShorts, refShorts)
        return ByteArray(pcm.size).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(canceller.cleaned)
        }
    }

    private fun ensureTrack(rate: Int): AudioTrack? {
        track?.let { if (trackRate == rate) return it else it.release() }
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val usage = when (audioUsageName) {
            "ASSISTANT" -> AudioAttributes.USAGE_ASSISTANT
            "MEDIA" -> AudioAttributes.USAGE_MEDIA
            else -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, rate / 5 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().apply { play() }
        }.onFailure {
            blockerNote = "AudioTrack init failed ($audioUsageName): ${it.javaClass.simpleName}"
        }.getOrNull()
        track = created
        trackRate = rate
        return created
    }

    private fun appendReference(pcm: ByteArray, rate: Int) {
        val n = pcm.size / 2
        if (n <= 0) return
        val step = rate.toDouble() / EchoCanceller.RATE
        synchronized(refRing) {
            var pos = resamplePos
            while (pos < n - 1) {
                val i = pos.toInt()
                val frac = pos - i
                val s0 = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()
                val s1 = ((pcm[(i + 1) * 2 + 1].toInt() shl 8) or (pcm[(i + 1) * 2].toInt() and 0xFF)).toShort()
                val interp = (s0 + (s1 - s0) * frac).toInt().toShort()
                refRing[(refWritten % REF_RING_SAMPLES).toInt()] = interp
                refWritten++
                pos += step
            }
            resamplePos = pos - n
        }
    }

    private fun readReferenceWindow(out: ShortArray) {
        val t = track
        val rate = trackRate
        if (t == null || rate == 0) {
            out.fill(0)
            return
        }
        val playing = (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) * EchoCanceller.RATE / rate
        synchronized(refRing) {
            val start = playing - REF_BACK_SAMPLES - out.size
            for (i in out.indices) {
                val at = start + i
                out[i] = if (at >= 0 && at < refWritten && at >= refWritten - REF_RING_SAMPLES) {
                    refRing[(at % REF_RING_SAMPLES).toInt()]
                } else {
                    0
                }
            }
        }
    }

    private fun restoreSpeakerphone() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (!previousSpeakerOn) audioManager?.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager?.isSpeakerphoneOn = previousSpeakerOn
            }
        }
    }

    private fun isSpeakerCurrentlyOn(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager?.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else {
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn == true
        }

    private fun hasNonZeroAudio(pcm: ByteArray): Boolean {
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            if (abs(s) > 12) return true
            i += 2
        }
        return false
    }

    private fun resolveAudioSource(name: String): Int = when (name) {
        "MIC" -> MediaRecorder.AudioSource.MIC
        "VOICE_COMMUNICATION" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
    }

    private companion object {
        const val REF_RING_SAMPLES = EchoCanceller.RATE * 6
        const val REF_BACK_SAMPLES = EchoCanceller.RATE * 60 / 1000
    }
}
