package app.shilex.android.call.voip

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import app.shilex.android.Diag
import app.shilex.android.audio.EchoCanceller
import app.shilex.android.live.LiveProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Zero-cost serverless Peer-to-Peer VoIP transport between two Android devices.
 *
 * Uses Android's built-in NSD (mDNS `_jarviscall._tcp`) over Wi-Fi / mobile hotspot or direct IP:port
 * with optional zero-cost Google STUN (`stun.l.google.com:19302`) public-endpoint lookup.
 *
 * Unlike cellular SIM calls where Android blocks raw audio capture/injection, JARVIS owns the
 * VoIP audio stream here, enabling genuine two-phone testing of:
 * - Auto-answer after delay, AI disclosure & consent
 * - Full-duplex Gemini Live voice + SpeexDSP echo cancellation + barge-in
 * - Live Call Monitoring & verified Take Over (switching Phone B's live mic/speaker directly onto the call)
 */
class DirectP2pCallTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onIncomingCall: (callerName: String, peerIp: String) -> Unit,
    private val onRemoteAccepted: () -> Unit,
    private val onCallerPcm: (ByteArray) -> Unit,
    private val onPeerHangup: () -> Unit,
) {
    data class DiscoveredPeer(val name: String, val host: String, val port: Int)

    data class Status(
        val listening: Boolean = false,
        val localIp: String = "",
        val port: Int = 0,
        val publicEndpoint: String? = null,
        val connectedPeer: String? = null,
        val inCallerMode: Boolean = false,
        val takeoverBridgeActive: Boolean = false,
        val peers: List<DiscoveredPeer> = emptyList(),
        val error: String? = null,
    )

    private val nsd = context.getSystemService(NsdManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "p2p-write") }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var dataOut: DataOutputStream? = null
    @Volatile private var reading = false
    @Volatile private var ownerBridgeActive = false

    private var acceptJob: Job? = null
    private var readJob: Job? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var callerMicThread: Thread? = null
    @Volatile private var callerAudioActive = false
    private var localTrack: AudioTrack? = null

    fun startReceiverServer(deviceLabel: String = "JARVIS-PhoneB") {
        stopServer()
        acceptJob = scope.launch(Dispatchers.IO) {
            val server = runCatching { ServerSocket(0) }.getOrElse { e ->
                _status.value = _status.value.copy(error = "Could not bind P2P port: ${e.message}")
                return@launch
            }
            serverSocket = server
            val port = server.localPort
            val ip = localIpv4Address().orEmpty()
            _status.value = _status.value.copy(listening = true, localIp = ip, port = port, error = null)
            registerNsd(deviceLabel, port)
            launch { discoverStunEndpoint()?.let { pub -> _status.value = _status.value.copy(publicEndpoint = pub) } }

            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (activeSocket != null) {
                    runCatching {
                        DataOutputStream(client.getOutputStream()).apply {
                            writeByte(FRAME_HANGUP.toInt())
                            writeInt(0)
                            flush()
                        }
                        client.close()
                    }
                    continue
                }
                attachSocket(client, isCallerSide = false)
            }
        }
    }

    fun startDiscovery() {
        stopDiscovery()
        val found = Collections.synchronizedList(mutableListOf<DiscoveredPeer>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType != SERVICE_TYPE) return
                @Suppress("DEPRECATION")
                nsd?.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = info.host?.hostAddress ?: return
                            val peer = DiscoveredPeer(info.serviceName, host, info.port)
                            synchronized(found) {
                                found.removeAll { it.host == host && it.port == info.port }
                                found += peer
                                _status.value = _status.value.copy(peers = found.toList())
                            }
                        }
                    },
                )
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(found) {
                    found.removeAll { it.name == serviceInfo.serviceName }
                    _status.value = _status.value.copy(peers = found.toList())
                }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching { nsd?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopDiscovery() {
        discoveryListener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        discoveryListener = null
    }

    /** Phone A calls Phone B over Wi-Fi/Hotspot/Direct IP, streaming Phone A's mic <-> speaker. */
    fun placeCall(host: String, port: Int, callerName: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val sock = Socket(host.trim(), port)
                sock.tcpNoDelay = true
                _status.value = _status.value.copy(inCallerMode = true, connectedPeer = "$host:$port", error = null)
                attachSocket(sock, isCallerSide = true)
                sendFrame(FRAME_RING, callerName.toByteArray(Charsets.UTF_8))
                startLocalVoiceBridge(asTakeoverOnReceiver = false)
            }.onFailure { e ->
                _status.value = _status.value.copy(inCallerMode = false, error = "Call connect failed: ${e.message}")
            }
        }
    }

    /** Phone B sends AI-answered signal so Phone A updates state. */
    fun sendAnsweredSignal() {
        sendFrame(FRAME_ANSWERED, ByteArray(0))
    }

    /** Phone B sends AI 16 kHz PCM audio to Phone A. */
    fun sendAiAudio16k(pcm16k: ByteArray) {
        if (ownerBridgeActive) return
        sendFrame(FRAME_AUDIO, pcm16k)
    }

    /** Phone B tells Phone A to flush buffered AI audio immediately on barge-in. */
    fun sendClearAudio() {
        sendFrame(FRAME_CLEAR_AUDIO, ByteArray(0))
    }

    /**
     * Real verified Call Takeover on Phone B: stops forwarding audio to Gemini and instead
     * bridges Phone B's live microphone & earpiece/speaker directly to Phone A's socket.
     */
    fun activateVerifiedTakeover(): Boolean {
        if (activeSocket == null || activeSocket?.isClosed == true) return false
        ownerBridgeActive = true
        _status.value = _status.value.copy(takeoverBridgeActive = true)
        sendFrame(FRAME_TAKEOVER, ByteArray(0))
        startLocalVoiceBridge(asTakeoverOnReceiver = true)
        return true
    }

    fun hangUp() {
        sendFrame(FRAME_HANGUP, ByteArray(0))
        closeActiveCall()
    }

    fun stopServer() {
        closeActiveCall()
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        registrationListener?.let { runCatching { nsd?.unregisterService(it) } }
        registrationListener = null
        stopDiscovery()
        _status.value = Status()
    }

    private fun attachSocket(socket: Socket, isCallerSide: Boolean) {
        socket.tcpNoDelay = true
        activeSocket = socket
        dataOut = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        reading = true
        readJob = scope.launch(Dispatchers.IO) {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            while (reading && !socket.isClosed) {
                val type = runCatching { input.readByte() }.getOrNull() ?: break
                val len = runCatching { input.readInt() }.getOrNull() ?: break
                if (len < 0 || len > MAX_FRAME_BYTES) break
                val payload = ByteArray(len)
                if (len > 0) {
                    val ok = runCatching { input.readFully(payload) }.isSuccess
                    if (!ok) break
                }
                when (type) {
                    FRAME_RING -> {
                        val name = String(payload, Charsets.UTF_8).ifBlank { "P2P Caller" }
                        val peerIp = socket.inetAddress?.hostAddress.orEmpty()
                        _status.value = _status.value.copy(connectedPeer = peerIp)
                        onIncomingCall(name, peerIp)
                    }
                    FRAME_ANSWERED -> if (isCallerSide) onRemoteAccepted()
                    FRAME_AUDIO -> {
                        if (isCallerSide || ownerBridgeActive) {
                            playLocalAudio16k(payload)
                        } else {
                            onCallerPcm(payload)
                        }
                    }
                    FRAME_CLEAR_AUDIO -> flushLocalTrack()
                    FRAME_TAKEOVER -> {
                        // Caller side notified that owner took over.
                        flushLocalTrack()
                    }
                    FRAME_HANGUP -> {
                        closeActiveCall()
                        onPeerHangup()
                        break
                    }
                }
            }
            if (reading) {
                closeActiveCall()
                onPeerHangup()
            }
        }
    }

    private fun sendFrame(type: Byte, payload: ByteArray) {
        val out = dataOut ?: return
        writer.execute {
            runCatching {
                out.writeByte(type.toInt())
                out.writeInt(payload.size)
                if (payload.isNotEmpty()) out.write(payload)
                out.flush()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocalVoiceBridge(asTakeoverOnReceiver: Boolean) {
        if (callerAudioActive) return
        callerAudioActive = true
        runCatching { audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION }
        val rate = LiveProtocol.INPUT_SAMPLE_RATE
        val chunkBytes = rate / 25 * 2 // 40 ms frames = 1280 bytes
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, chunkBytes * 4),
            )
        }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            callerAudioActive = false
            Diag.w("p2p: AudioRecord unavailable for ${if (asTakeoverOnReceiver) "takeover" else "caller"}")
            return
        }
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null

        rec.startRecording()
        callerMicThread = Thread({
            val buf = ByteArray(chunkBytes)
            while (callerAudioActive) {
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) sendFrame(FRAME_AUDIO, if (read == buf.size) buf.copyOf() else buf.copyOf(read))
            }
            runCatching { rec.stop() }
            aec?.release()
            ns?.release()
            rec.release()
        }, "p2p-mic").apply { start() }
    }

    private fun playLocalAudio16k(pcm: ByteArray) {
        val track = localTrack ?: synchronized(this) {
            localTrack ?: createVoiceTrack16k().also { localTrack = it }
        } ?: return
        runCatching { track.write(pcm, 0, pcm.size) }
    }

    private fun flushLocalTrack() {
        runCatching {
            localTrack?.run {
                pause()
                flush()
                play()
            }
        }
    }

    private fun createVoiceTrack16k(): AudioTrack? {
        val rate = LiveProtocol.INPUT_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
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
                .setBufferSizeInBytes(maxOf(minBuf * 2, 3200))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().apply { play() }
        }.getOrNull()
    }

    private fun closeActiveCall() {
        reading = false
        ownerBridgeActive = false
        callerAudioActive = false
        callerMicThread?.join(300)
        callerMicThread = null
        readJob?.cancel()
        readJob = null
        runCatching { activeSocket?.close() }
        activeSocket = null
        dataOut = null
        runCatching {
            localTrack?.stop()
            localTrack?.release()
        }
        localTrack = null
        runCatching { audioManager?.mode = AudioManager.MODE_NORMAL }
        _status.value = _status.value.copy(connectedPeer = null, inCallerMode = false, takeoverBridgeActive = false)
    }

    private fun registerNsd(label: String, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = label
            serviceType = SERVICE_TYPE
            this.port = port
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching { nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun localIpv4Address(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { addr -> addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /** Minimal RFC 5389 STUN Binding Request against Google's free public STUN server. */
    private fun discoverStunEndpoint(): String? = runCatching {
        DatagramSocket().use { udp ->
            udp.soTimeout = 2000
            val tid = Random.nextBytes(12)
            val req = ByteBuffer.allocate(20).apply {
                putShort(0x0001) // Binding Request
                putShort(0) // Length
                putInt(0x2112A442) // Magic cookie
                put(tid)
            }.array()
            val addr = InetAddress.getByName("stun.l.google.com")
            udp.send(DatagramPacket(req, req.size, addr, 19302))
            val respBuf = ByteArray(256)
            val pkt = DatagramPacket(respBuf, respBuf.size)
            udp.receive(pkt)
            val buf = ByteBuffer.wrap(respBuf, 0, pkt.length)
            if (buf.short.toInt() != 0x0101) return null
            val msgLen = buf.short.toInt() and 0xFFFF
            buf.int // cookie
            buf.position(20)
            val end = minOf(pkt.length, 20 + msgLen)
            while (buf.position() + 4 <= end) {
                val attrType = buf.short.toInt() and 0xFFFF
                val attrLen = buf.short.toInt() and 0xFFFF
                if (attrType == 0x0020 && attrLen >= 8 && buf.position() + 8 <= end) { // XOR-MAPPED-ADDRESS
                    buf.get() // reserved
                    val family = buf.get().toInt() and 0xFF
                    val xPort = (buf.short.toInt() and 0xFFFF) xor 0x2112
                    if (family == 0x01) {
                        val xIp = buf.int xor 0x2112A442
                        val ip = "${(xIp ushr 24) and 0xFF}.${(xIp ushr 16) and 0xFF}.${(xIp ushr 8) and 0xFF}.${xIp and 0xFF}"
                        return "$ip:$xPort"
                    }
                } else {
                    buf.position(minOf(end, buf.position() + ((attrLen + 3) and 3.inv())))
                }
            }
            null
        }
    }.getOrNull()

    companion object {
        private const val SERVICE_TYPE = "_jarviscall._tcp."
        private const val MAX_FRAME_BYTES = 128 * 1024
        private const val FRAME_RING: Byte = 1
        private const val FRAME_ANSWERED: Byte = 2
        private const val FRAME_AUDIO: Byte = 3
        private const val FRAME_CLEAR_AUDIO: Byte = 4
        private const val FRAME_TAKEOVER: Byte = 5
        private const val FRAME_HANGUP: Byte = 6
    }
}
