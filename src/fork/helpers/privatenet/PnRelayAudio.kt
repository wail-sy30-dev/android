package desu.inugram.helpers.privatenet

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import org.telegram.messenger.voip.VoIPService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Group voice chat audio over the private server socket (no native Telegram engine).
 * Capture: 16 kHz mono, 40 ms blocks, IMA ADPCM, one binary frame per block [0x41][channel u32][seq u16][payload].
 * Playback: frames [0x42][channel u32][sender u32][seq u16][payload], one small jitter queue per sender, mixed every 40 ms.
 * Hooks in VoIPService: begin (instead of the native instance), start (call joined), setMute, stop.
 */
object PnRelayAudio {
    private const val RATE = 16000
    private const val BLOCK = 640            // 40 ms
    private const val PREBUFFER = 2
    private const val MAX_QUEUE = 6

    @Volatile private var service: VoIPService? = null
    @Volatile private var sess: PnSession? = null
    @Volatile private var channel = 0
    @Volatile private var active = false
    @Volatile private var muted = true
    private val running = AtomicBoolean(false)
    private var seq = 0
    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var capThread: Thread? = null
    private var playThread: Thread? = null
    private var sent = 0
    @Volatile private var joined = false
    @Volatile private var remoteLevel = 0f
    @Volatile private var lastDrop = ""
    private var pitch: PnPitch? = null
    private var pitchPreset = -1
    private var recvd = 0
    private var lastToast = 0L

    private class Sender { val q = ConcurrentLinkedQueue<ShortArray>(); @Volatile var playing = false; @Volatile var level = 0f; @Volatile var lastSeq = -1; @Volatile var lastAt = 0L }
    private val senders = ConcurrentHashMap<Int, Sender>()

    // ---- 1:1 private call (voice only): same relay, frames 0x43/0x44, payload AES-256-GCM keyed from SHA-256(DH auth key) ----
    @Volatile private var p2p = false
    private var p2pKey: javax.crypto.spec.SecretKeySpec? = null
    private var p2pRole = 1                     // 1 = caller, 2 = callee (part of the nonce, so the two directions never share a nonce)
    private var p2pCounter = 0L
    @Volatile private var p2pPeerCounter = -1L
    private val p2pRnd = java.security.SecureRandom()

    @JvmStatic fun wants1(account: Int): Boolean = try { PnVirtualAccount.isVirtual(account) } catch (_: Throwable) { false }
    @JvmStatic fun isP2p(): Boolean = p2p && active

    @JvmStatic fun begin1(s: VoIPService, callId: Long, authKey: ByteArray, outgoing: Boolean, micMuted: Boolean) {
        service = s; sess = PnCtx.cur; channel = callId.toInt(); muted = micMuted; active = true; p2p = true
        p2pKey = javax.crypto.spec.SecretKeySpec(java.security.MessageDigest.getInstance("SHA-256").digest(authKey), "AES")
        p2pRole = if (outgoing) 1 else 2
        p2pCounter = 0L; p2pPeerCounter = -1L
    }

    private fun nonce(role: Int, ctr: Long): ByteArray {
        val n = ByteArray(12); n[0] = role.toByte()
        n[4] = (ctr shr 24).toByte(); n[5] = (ctr shr 16).toByte(); n[6] = (ctr shr 8).toByte(); n[7] = ctr.toByte()
        return n
    }

    private fun seal(plain: ByteArray): ByteArray? = try {
        val ctr = p2pCounter++
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, p2pKey, javax.crypto.spec.GCMParameterSpec(128, nonce(p2pRole, ctr)))
        val ct = c.doFinal(plain)
        val o = ByteArray(4 + ct.size)
        o[0] = (ctr shr 24).toByte(); o[1] = (ctr shr 16).toByte(); o[2] = (ctr shr 8).toByte(); o[3] = ctr.toByte()
        System.arraycopy(ct, 0, o, 4, ct.size); o
    } catch (_: Throwable) { null }

    private fun open(b: ByteArray, off: Int): ByteArray? = try {
        val ctr = ((b[off].toLong() and 255) shl 24) or ((b[off + 1].toLong() and 255) shl 16) or ((b[off + 2].toLong() and 255) shl 8) or (b[off + 3].toLong() and 255)
        if (ctr <= p2pPeerCounter) null   // replay or reorder: drop
        else {
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.DECRYPT_MODE, p2pKey, javax.crypto.spec.GCMParameterSpec(128, nonce(if (p2pRole == 1) 2 else 1, ctr)))
            val r = c.doFinal(b, off + 4, b.size - off - 4)
            p2pPeerCounter = ctr; r
        }
    } catch (_: Throwable) { null }

    @JvmStatic fun wants(account: Int, callId: Long): Boolean = callId > 0 && try { PnVirtualAccount.isVirtual(account) } catch (_: Throwable) { false }

    @JvmStatic fun isActive(): Boolean = active

    private val gains = ConcurrentHashMap<Int, Float>()
    /** Per-participant volume from the stock slider (1.0 = normal, 0 = muted for me, up to 2.0). Source id = server user id. */
    @JvmStatic fun setVolume(source: Int, vol: Double) { gains[source] = vol.toFloat().coerceIn(0f, 2f) }

    /** Own source id in the call: the server user id, so frames and participant rows agree. */
    @JvmStatic fun selfSource(account: Int): Int = PnGroupCall.selfId().toInt()

    @JvmStatic fun begin(s: VoIPService, ch: Int, micMuted: Boolean) {
        service = s; sess = PnCtx.cur; channel = ch; muted = micMuted; active = true
        PnGroupCall.dbg("relay begin ch=$ch")
    }

    @JvmStatic fun setMute(m: Boolean) { muted = m; pushSelfMute() }

    private fun pushSelfMute() {
        val ch = channel; val sn = sess
        if (!active || p2p || ch <= 0 || sn == null) return
        try { sn.request("gcall.self_mute", mapOf("channel" to ch, "on" to muted)) { } } catch (_: Throwable) {}
    }

    @JvmStatic fun start(micMuted: Boolean) {
        if (!active || !running.compareAndSet(false, true)) return
        muted = micMuted
        if (!micMuted) pushSelfMute()
        seq = 0; sent = 0; recvd = 0; joined = true; remoteLevel = 0f; lastDrop = ""
        if (!p2p) PnGroupCall.dbg("relay start muted=$micMuted")
        playThread = Thread({ playLoop() }, "pn-relay-play").also { it.priority = Thread.MAX_PRIORITY; it.start() }
        capThread = Thread({ capLoop() }, "pn-relay-cap").also { it.priority = Thread.MAX_PRIORITY; it.start() }
    }

    /** Local stop (call hang up path: the stock code sends the leave request itself). */
    @JvmStatic fun stop() { stop0(false) }

    /** Service destroyed without a hang up (app closed, service killed): tell the server we left. */
    @JvmStatic fun stopAndLeave() { stop0(true) }

    private fun stop0(leave: Boolean) {
        if (!active && !running.get()) return
        val wasJoined = joined
        val ch = channel
        val sn = sess
        active = false
        joined = false
        running.set(false)
        try { capThread?.join(400) } catch (_: Throwable) {}
        try { playThread?.join(400) } catch (_: Throwable) {}
        capThread = null; playThread = null
        try { rec?.stop() } catch (_: Throwable) {}
        try { rec?.release() } catch (_: Throwable) {}
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { track?.stop() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        rec = null; track = null; aec = null; ns = null; pitch = null; pitchPreset = -1
        senders.clear()
        val wasP2p = p2p
        p2p = false; p2pKey = null
        service = null; sess = null
        if (leave && !wasP2p && wasJoined && sn != null && ch > 0) {
            try { sn.request("gcall.leave", mapOf("channel" to ch)) { } } catch (_: Throwable) {}
        }
    }

    /** The socket came back after a drop: the server removed us from the call when the socket closed, so join again. */
    @JvmStatic fun onResumed(s: PnSession) {
        if (!active || !joined || sess !== s) return
        val ch = channel
        if (p2p) {
            s.request("call.state", mapOf("call_id" to ch)) { res ->
                val st = if (PnClient.ok(res)) res.get("call")?.takeIf { it.isJsonObject }?.asJsonObject?.get("state")?.asString else "ended"
                if (st == "ended" || st == null) onEnded(ch.toLong())
            }
            return
        }
        s.request("gcall.join", mapOf("channel" to ch, "relay" to true)) { res ->
            if (PnClient.ok(res)) { PnGroupCall.dbg("relay rejoined") }
            else if (PnClient.errorCode(res) == "no_call" || PnClient.errorCode(res) == "not_member") onEnded(ch.toLong())
        }
    }

    /** The call was ended (by a moderator) or does not exist any more: leave the call screen. */
    @JvmStatic fun onEnded(ch: Long) {
        if (!active || channel.toLong() != ch) return
        val s = service ?: return
        org.telegram.messenger.AndroidUtilities.runOnUIThread { try { s.hangUp(2) } catch (_: Throwable) {} }
    }

    @JvmStatic fun onDrop(reason: String) { lastDrop = reason; PnGroupCall.dbg("relay dropped: $reason") }

    /** Binary frame from the server (called on the socket thread). */
    @JvmStatic fun onFrame(b: ByteArray) {
        if (p2p && running.get() && b.size >= 12 + 20 && b[0] == 0x44.toByte()) { onFrame1(b); return }
        if (p2p) return
        if (!running.get() || b.size < 14 || b[0] != 0x42.toByte()) return
        val ch = ((b[1].toInt() and 255) shl 24) or ((b[2].toInt() and 255) shl 16) or ((b[3].toInt() and 255) shl 8) or (b[4].toInt() and 255)
        if (ch != channel) return
        val sender = ((b[5].toInt() and 255) shl 24) or ((b[6].toInt() and 255) shl 16) or ((b[7].toInt() and 255) shl 8) or (b[8].toInt() and 255)
        val pcm = PnAdpcm.decode(b, 11, b.size - 11) ?: return
        val s = senders.getOrPut(sender) { Sender() }
        val sq = ((b[9].toInt() and 255) shl 8) or (b[10].toInt() and 255)
        val nowMs = System.currentTimeMillis()
        if (nowMs - s.lastAt > 1000) s.lastSeq = -1   // the sender was silent (or rejoined): its counter restarts
        s.lastAt = nowMs
        if (s.lastSeq >= 0) {
            val d = (sq - s.lastSeq) and 0xFFFF
            if (d == 0 || d > 0x8000) return      // same frame twice (two sockets) or an old one
        }
        s.lastSeq = sq
        s.q.add(pcm)
        while (s.q.size > MAX_QUEUE) s.q.poll()
        recvd++
    }

    private fun onFrame1(b: ByteArray) {
        val ch = ((b[1].toInt() and 255) shl 24) or ((b[2].toInt() and 255) shl 16) or ((b[3].toInt() and 255) shl 8) or (b[4].toInt() and 255)
        if (ch != channel) return
        val sender = ((b[5].toInt() and 255) shl 24) or ((b[6].toInt() and 255) shl 16) or ((b[7].toInt() and 255) shl 8) or (b[8].toInt() and 255)
        val plain = open(b, 11) ?: return
        val pcm = PnAdpcm.decode(plain, 0, plain.size) ?: return
        val s = senders.getOrPut(sender) { Sender() }
        s.lastAt = System.currentTimeMillis()
        s.q.add(pcm)
        while (s.q.size > MAX_QUEUE) s.q.poll()
        recvd++
    }

    private fun capLoop() {
        try {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, BLOCK * 8))
            if (r.state != AudioRecord.STATE_INITIALIZED) { PnGroupCall.dbg("relay mic init failed"); return }
            rec = r
            try { if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(r.audioSessionId)?.also { it.enabled = true } } catch (_: Throwable) {}
            try { if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(r.audioSessionId)?.also { it.enabled = true } } catch (_: Throwable) {}
            r.startRecording()
            val buf = ShortArray(BLOCK)
            while (running.get()) {
                var got = 0
                while (got < BLOCK && running.get()) {
                    val n = r.read(buf, got, BLOCK - got)
                    if (n <= 0) { Thread.sleep(5); continue }
                    got += n
                }
                if (got < BLOCK) break
                var peak = 0
                for (v in buf) { val a = if (v < 0) -v.toInt() else v.toInt(); if (a > peak) peak = a }
                selfLevel = if (muted) 0f else minOf(1f, peak / 12000f)
                if (muted) continue
                val lvNow = minOf(1f, peak / 12000f)
                // echo gate: while others are heard, only send a mic signal clearly louder than what the speaker can leak into it
                if (lvNow < 0.5f * remoteLevel + 0.03f) continue
                val pp = PnVoiceFx.callPreset()
                if (pp != pitchPreset) { pitchPreset = pp; pitch = if (pp == 1) PnPitch(0.84f) else if (pp == 2) PnPitch(0.79f) else null }
                pitch?.process(buf, BLOCK)
                val enc0 = PnAdpcm.encode(buf, 0, BLOCK)
                val enc = if (p2p) (seal(enc0) ?: continue) else enc0
                val f = ByteArray(7 + enc.size)
                f[0] = if (p2p) 0x43 else 0x41
                f[1] = (channel shr 24).toByte(); f[2] = (channel shr 16).toByte(); f[3] = (channel shr 8).toByte(); f[4] = channel.toByte()
                f[5] = (seq shr 8).toByte(); f[6] = seq.toByte()
                seq = (seq + 1) and 0xFFFF
                System.arraycopy(enc, 0, f, 7, enc.size)
                if (sess?.sendBinary(f) == true) sent++ else if (!p2p && sent == 0 && seq % 50 == 1) PnGroupCall.dbg("relay socket not ready")
            }
        } catch (t: Throwable) {
            PnGroupCall.dbg("relay mic err " + t.javaClass.simpleName)
        }
    }

    @Volatile private var selfLevel = 0f

    private fun playLoop() {
        try {
            val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                maxOf(minBuf, BLOCK * 2 * 4), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            track = t
            t.play()
            val mix = IntArray(BLOCK)
            val out = ShortArray(BLOCK)
            var tick = 0
            while (running.get()) {
                java.util.Arrays.fill(mix, 0)
                val ids = ArrayList<Int>(); val lv = ArrayList<Float>(); val vo = ArrayList<Boolean>()
                for ((id, s) in senders) {
                    if (!s.playing && s.q.size >= PREBUFFER) s.playing = true
                    var level = 0f
                    if (s.playing) {
                        val f = s.q.poll()
                        if (f == null) s.playing = false
                        else {
                            val g = gains[id] ?: 1f
                            var peak = 0
                            for (i in 0 until minOf(BLOCK, f.size)) { mix[i] += (f[i] * g).toInt(); val a = if (f[i] < 0) -f[i].toInt() else f[i].toInt(); if (a > peak) peak = a }
                            level = minOf(1f, peak / 12000f)
                        }
                    }
                    s.level = level
                    ids.add(id); lv.add(level); vo.add(level > 0.08f)
                }
                var mp = 0
                for (i in 0 until BLOCK) { val a = if (mix[i] < 0) -mix[i] else mix[i]; if (a > mp) mp = a }
                val ml = minOf(1f, mp / 12000f)
                remoteLevel = if (ml > remoteLevel) ml else remoteLevel * 0.9f
                for (i in 0 until BLOCK) { val v = mix[i]; out[i] = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort() }
                t.write(out, 0, BLOCK)   // blocking write paces the loop at 40 ms
                tick++
                if (tick % 2 == 0) {
                    ids.add(0); lv.add(selfLevel); vo.add(selfLevel > 0.08f)
                    val s = service
                    if (s != null && !p2p) {
                        val ua = IntArray(ids.size) { ids[it] }; val la = FloatArray(ids.size) { lv[it] }; val va = BooleanArray(ids.size) { vo[it] }
                        org.telegram.messenger.AndroidUtilities.runOnUIThread { try { s.pnVoice(ua, la, va) } catch (_: Throwable) {} }
                    }
                }
                if (tick % 125 == 0) {   // every 5 s
                    val now = System.currentTimeMillis()
                    if (!p2p && now - lastToast > 4000) { lastToast = now; PnGroupCall.dbg("relay sent=$sent recv=$recvd" + (if (lastDrop.isEmpty()) "" else " drop=$lastDrop")) }
                }
            }
        } catch (t: Throwable) {
            PnGroupCall.dbg("relay play err " + t.javaClass.simpleName)
        }
    }
}
