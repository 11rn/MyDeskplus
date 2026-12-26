package com.rn.twindesk

import android.Manifest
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
import android.util.Base64
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mac microphone + Mac speaker route for a phone call (rn v3.73).
 *
 * Android does not give an ordinary app the cellular call PCM.
 * If the Mac itself is available as a Bluetooth communication
 * device, that real route is selected. Otherwise this bridge
 * keeps the phone on speaker: Mac voice is played on the phone
 * speaker so the phone microphone carries it into the call, and
 * the phone microphone capture (speaker output) is streamed to
 * the Mac speaker. Echo cancellation is enabled on both ends.
 */
class CallAudioBridge(private val ctx: Context) {
    companion object {
        private const val TAG = "MyDeskCallAudio"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 960 // 60 ms
    }

    private val running = AtomicBoolean(false)
    // Har start ki pehchan (rn repeat v3.79): purani thread
    // marte waqt nayi start ko band na kar de.
    @Volatile private var generation = 0
    @Volatile var route: String = ""
        private set
    @Volatile var error: String = ""
        private set
    @Volatile private var playbackLevel = 0.0
    @Volatile private var playbackAt = 0L
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    fun isRunning(): Boolean = running.get()

    fun start(
        isOngoing: () -> Boolean,
        ensureSpeakerAndMic: () -> Unit
    ) {
        if (!running.compareAndSet(false, true)) return
        val gen = ++generation
        route = "starting"
        error = ""
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            route = "permission-needed"
            error = "Allow Microphone permission for MyDesk on " +
                "the phone so call audio can use this Mac."
            running.set(false)
            // One silent status chunk so the Mac shows the reason.
            Thread {
                Hub.sendPhoneCallAudio(ctx, ByteArray(320),
                    route, error, 0.0)
            }.start()
            return
        }
        captureThread = Thread({
            runCapture(gen, isOngoing, ensureSpeakerAndMic)
        }, "mydesk-call-capture").apply {
            isDaemon = true; start()
        }
        playbackThread = Thread({
            runPlayback(gen, isOngoing, ensureSpeakerAndMic)
        }, "mydesk-call-playback").apply {
            isDaemon = true; start()
        }
    }

    fun stop() {
        generation++
        if (!running.getAndSet(false)) return
        route = ""
        try { record?.stop() } catch (_: Exception) {}
        try { track?.pause(); track?.flush(); track?.stop() }
            catch (_: Exception) {}
        captureThread?.interrupt()
        playbackThread?.interrupt()
        captureThread = null
        playbackThread = null
    }

    private fun tryBluetoothMacRoute(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE)
                as AudioManager
            val macName = Hub.prefs(ctx).getString("mac_name", "")
                ?.trim()?.lowercase().orEmpty()
            val device = audio.availableCommunicationDevices
                .firstOrNull { dev ->
                    (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                        macName.isNotBlank() &&
                        (dev.productName?.toString()?.lowercase()
                            ?.contains(macName) == true ||
                         macName.contains(
                            dev.productName?.toString()
                                ?.lowercase().orEmpty()) &&
                            dev.productName?.toString()
                                ?.isNotBlank() == true)
                }
            if (device != null && audio.setCommunicationDevice(device)) {
                route = "bluetooth-mac"
                error = ""
                true
            } else false
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth Mac route unavailable", e)
            false
        }
    }

    private fun waitForCall(isOngoing: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 180_000L
        while (running.get() && !isOngoing() &&
            System.currentTimeMillis() < deadline) {
            try { Thread.sleep(250) }
            catch (_: InterruptedException) { return false }
        }
        return running.get() && isOngoing()
    }

    private fun runCapture(
        gen: Int,
        isOngoing: () -> Boolean,
        ensureSpeakerAndMic: () -> Unit
    ) {
        // Capture mare to khud restart (rn repeat v3.79):
        // pehle ek thread marte hi poora bridge band ho
        // jata tha aur voice Mac par aati hi nahi thi.
        while (running.get() && gen == generation) {
            val keepGoing = captureOnce(gen, isOngoing,
                ensureSpeakerAndMic)
            if (!keepGoing) break
            try { Thread.sleep(1000) }
            catch (_: InterruptedException) { break }
        }
        if (gen == generation) running.set(false)
    }

    private fun captureOnce(
        gen: Int,
        isOngoing: () -> Boolean,
        ensureSpeakerAndMic: () -> Unit
    ): Boolean {
        try {
            if (!waitForCall(isOngoing)) return false
            ensureSpeakerAndMic()
            if (tryBluetoothMacRoute()) {
                while (running.get() && gen == generation &&
                    isOngoing()) {
                    Hub.sendPhoneCallAudio(ctx, ByteArray(320),
                        route, "", 0.0)
                    Thread.sleep(1000)
                }
                return false
            }
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            val bufferSize = max(minBuffer * 2, FRAME_SAMPLES * 4)
            // Repeat diagnose (rn): pehle AEC + NoiseSuppressor
            // lage the — woh phone speaker se aati far-end voice
            // ko hi echo/noise samajh kar daba dete hain, isiliye
            // Mac par voice nahi aa rahi thi. Ab koi effect nahi.
            // Source initialize hona kaafi nahi: call ke dauraan
            // kuch source sirf silence dete hain, isiliye shuru
            // mein silence mile to agla source khud try hoga.
            // MIC pehle (rn repeat v3.79): UNPROCESSED kai
            // phone par silence/bohot halka deta hai aur
            // kamre ki awaaz rotation bhi rok deti thi.
            val sources = listOf(
                MediaRecorder.AudioSource.MIC to "mic",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to
                    "voice-recognition",
                MediaRecorder.AudioSource.CAMCORDER to "camcorder",
                MediaRecorder.AudioSource.UNPROCESSED to "unprocessed",
                MediaRecorder.AudioSource.VOICE_COMMUNICATION to
                    "voice-communication")
            var sourceIndex = 0
            while (running.get() && gen == generation &&
                isOngoing()) {
                val (source, sourceName) = sources[sourceIndex]
                route = "mac-bridge:$sourceName"
                var rec: AudioRecord? = null
                try {
                    val candidate = AudioRecord(
                        source, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufferSize)
                    if (candidate.state ==
                        AudioRecord.STATE_INITIALIZED) rec = candidate
                    else candidate.release()
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord $sourceName failed", e)
                }
                if (rec == null) {
                    if (sourceIndex < sources.lastIndex) {
                        sourceIndex++; continue
                    }
                    throw IllegalStateException(
                        "Phone microphone could not start for Mac call audio.")
                }
                record = rec
                try {
                    val audio = ctx.getSystemService(
                        Context.AUDIO_SERVICE) as AudioManager
                    val mic = audio.getDevices(
                        AudioManager.GET_DEVICES_INPUTS)
                        .firstOrNull {
                            it.type ==
                                AudioDeviceInfo.TYPE_BUILTIN_MIC
                        }
                    if (mic != null) rec.preferredDevice = mic
                } catch (_: Exception) {}
                var rotate = false
                try {
                    rec.startRecording()
                    val samples = ShortArray(FRAME_SAMPLES)
                    var lastEnsureAt = 0L
                    val attemptStartedAt = System.currentTimeMillis()
                    var heardVoice = false
                    var silentFrames = 0
                    var readErrors = 0
                    while (running.get() && gen == generation &&
                        isOngoing()) {
                        val now = System.currentTimeMillis()
                        if (now - lastEnsureAt > 3000) {
                            lastEnsureAt = now
                            ensureSpeakerAndMic()
                        }
                        var filled = 0
                        while (filled < samples.size && running.get()) {
                            val n = rec.read(samples, filled,
                                samples.size - filled)
                            if (n <= 0) break
                            filled += n
                        }
                        if (filled <= 0) {
                            // Read error par atke na raho:
                            // agla source / restart try karo.
                            if (++readErrors > 100 &&
                                sourceIndex < sources.lastIndex) {
                                rotate = true; break
                            }
                            Thread.sleep(20)
                            continue
                        }
                        readErrors = 0
                        var sum = 0.0
                        for (i in 0 until filled) {
                            val v = samples[i] / 32768.0
                            sum += v * v
                        }
                        val level = sqrt(sum / filled)
                        if (level > 0.008) {
                            heardVoice = true; silentFrames = 0
                        } else silentFrames++
                        // Shuru ke 3 second bilkul silence aur
                        // agla source bacha ho to rotate karo.
                        if (!heardVoice &&
                            now - attemptStartedAt > 3000 &&
                            silentFrames > 30 &&
                            sourceIndex < sources.lastIndex) {
                            rotate = true
                            Log.w(TAG,
                                "Source $sourceName silent, rotating")
                            break
                        }
                        val echoLikely = now - playbackAt < 300 &&
                            playbackLevel > 0.06 &&
                            level < playbackLevel * 1.8
                        val gain = if (echoLikely) 0.85 else 3.6
                        val pcm = ByteArray(filled * 2)
                        for (i in 0 until filled) {
                            val v = (samples[i] * gain).toInt()
                                .coerceIn(-32768, 32767)
                            pcm[i * 2] = (v and 0xff).toByte()
                            pcm[i * 2 + 1] =
                                ((v shr 8) and 0xff).toByte()
                        }
                        if (!Hub.sendPhoneCallAudio(ctx, pcm, route,
                                "", min(1.0, level))) {
                            Thread.sleep(120)
                        }
                    }
                } finally {
                    try { rec.stop() } catch (_: Exception) {}
                    try { rec.release() } catch (_: Exception) {}
                    if (record === rec) record = null
                }
                if (!rotate) break
                sourceIndex++
            }
            return running.get() && gen == generation &&
                isOngoing()
        } catch (e: InterruptedException) {
            return false
        } catch (e: Exception) {
            error = e.message ?: "Mac call audio could not start."
            route = "error"
            Log.e(TAG, "Call audio capture failed", e)
            try {
                Hub.sendPhoneCallAudio(ctx, ByteArray(320),
                    route, error, 0.0)
            } catch (_: Exception) {}
            return running.get() && gen == generation &&
                isOngoing()
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            record = null
        }
    }

    private fun runPlayback(
        gen: Int,
        isOngoing: () -> Boolean,
        ensureSpeakerAndMic: () -> Unit
    ) {
        while (running.get() && gen == generation) {
            val keepGoing = playbackOnce(gen, isOngoing,
                ensureSpeakerAndMic)
            if (!keepGoing) break
            try { Thread.sleep(1000) }
            catch (_: InterruptedException) { break }
        }
    }

    private fun playbackOnce(
        gen: Int,
        isOngoing: () -> Boolean,
        ensureSpeakerAndMic: () -> Unit
    ): Boolean {
        try {
            if (!waitForCall(isOngoing)) return false
            ensureSpeakerAndMic()
            // Bluetooth Mac route is handled by capture heartbeat;
            // do not also play Mac mic through the phone.
            var waited = 0
            while (route == "starting" && waited < 2000 &&
                running.get()) {
                Thread.sleep(50); waited += 50
            }
            if (route == "bluetooth-mac") return false
            val minBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            val bufferSize = max(minBuffer * 2, FRAME_SAMPLES * 8)
            // v4.02: call ke dauraan USAGE_MEDIA duck/mute ho
            // jata tha — Mac mic phone par sunai hi nahi deta
            // tha. Voice-communication usage loudspeaker par
            // call ke saath chalega.
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = audioTrack
            try {
                val audio = ctx.getSystemService(
                    Context.AUDIO_SERVICE) as AudioManager
                val spk = audio.getDevices(
                    AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type ==
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (spk != null) audioTrack.preferredDevice = spk
            } catch (_: Exception) {}
            audioTrack.setVolume(1.0f)
            audioTrack.play()
            var since = 0L
            while (running.get() && gen == generation &&
                isOngoing()) {
                val obj = Hub.pollMacCallAudio(ctx, since)
                if (obj == null) {
                    Thread.sleep(120)
                    continue
                }
                // Mac route abhi start na hua ho to intezaar
                // karo, bridge band mat karo (rn v3.79):
                // pehle yahin break hokar capture bhi mar
                // jata tha.
                if (!obj.optBoolean("active", false)) {
                    Thread.sleep(300)
                    continue
                }
                val chunks = obj.optJSONArray("chunks")
                if (chunks == null || chunks.length() == 0) continue
                for (i in 0 until chunks.length()) {
                    if (!running.get()) break
                    val chunk = chunks.optJSONObject(i) ?: continue
                    val seq = chunk.optLong("seq", 0)
                    if (seq > since) since = seq
                    val pcm = try {
                        Base64.decode(chunk.optString("pcm"),
                            Base64.DEFAULT)
                    } catch (_: Exception) { ByteArray(0) }
                    if (pcm.isEmpty()) continue
                    var sum = 0.0
                    var count = 0
                    var j = 0
                    while (j + 1 < pcm.size) {
                        val v = ((pcm[j].toInt() and 0xff) or
                            (pcm[j + 1].toInt() shl 8)).toShort()
                        val f = v / 32768.0
                        sum += f * f; count++; j += 2
                    }
                    playbackLevel = if (count > 0)
                        sqrt(sum / count) else 0.0
                    playbackAt = System.currentTimeMillis()
                    var offset = 0
                    while (offset < pcm.size && running.get()) {
                        val written = audioTrack.write(
                            pcm, offset, pcm.size - offset)
                        if (written <= 0) break
                        offset += written
                    }
                }
            }
            return running.get() && gen == generation &&
                isOngoing()
        } catch (e: InterruptedException) {
            return false
        } catch (e: Exception) {
            error = e.message ?: "Mac microphone audio could not play on the phone."
            route = "error"
            Log.e(TAG, "Call audio playback failed", e)
            return running.get() && gen == generation &&
                isOngoing()
        } finally {
            try { track?.pause(); track?.flush(); track?.stop() }
                catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
            track = null
        }
    }
}
