package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex 16kHz capture / 24kHz playback PCM audio engine for Gemini Live WebSockets.
 * Explicitly attaches AcousticEchoCanceler and NoiseSuppressor to prevent speaker output
 * from triggering false self-interruptions.
 */
internal class GeminiAudioEngine(
    private val context: Context,
    private val onPcmCaptured: (base64Pcm: String) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {
    companion object {
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        private const val CAPTURE_CHUNK_BYTES = 640 // 20ms @ 16kHz 16-bit mono for low latency
    }

    private val running = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(256)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL

    private var recorder: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var player: AudioTrack? = null

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            previousAudioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION

            val minRecBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CAPTURE_CHUNK_BYTES * 4)

            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf
            )
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
            recorder = rec

            val sessionId = rec.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = true
                    Log.i("Joyride", "AcousticEchoCanceler enabled=$enabled")
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                    Log.i("Joyride", "NoiseSuppressor enabled=$enabled")
                }
            }

            val minPlayBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minPlayBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack init failed" }
            player = track

            rec.startRecording()
            track.play()

            captureThread = Thread({ captureLoop(rec) }, "Gemini-AudioIn").apply { start() }
            playbackThread = Thread({ playbackLoop(track) }, "Gemini-AudioOut").apply { start() }
        } catch (e: Exception) {
            Log.e("Joyride", "Audio engine start failed", e)
            close()
            onError("Microphone initialization failed")
        }
    }

    private fun captureLoop(rec: AudioRecord) {
        val buf = ByteArray(CAPTURE_CHUNK_BYTES)
        while (running.get()) {
            val read = rec.read(buf, 0, buf.size)
            if (read > 0 && running.get()) {
                val slice = if (read == buf.size) buf else buf.copyOf(read)
                val b64 = Base64.encodeToString(slice, Base64.NO_WRAP)
                onPcmCaptured(b64)
            } else if (read < 0) {
                break
            }
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        while (running.get()) {
            try {
                val chunk = playbackQueue.take()
                if (!running.get() || chunk.isEmpty()) continue
                var offset = 0
                while (offset < chunk.size && running.get()) {
                    val written = track.write(chunk, offset, chunk.size - offset)
                    if (written <= 0) break
                    offset += written
                }
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    fun enqueuePcmBase64(base64Pcm: String) {
        if (!running.get()) return
        val bytes = runCatching { Base64.decode(base64Pcm, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isNotEmpty() && !playbackQueue.offer(bytes)) {
            playbackQueue.poll()
            playbackQueue.offer(bytes)
        }
    }

    /** Immediately flush queued audio when Gemini reports user interruption. */
    fun interruptPlayback() {
        playbackQueue.clear()
        runCatching {
            player?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        playbackQueue.clear()
        captureThread?.interrupt()
        playbackThread?.interrupt()
        runCatching { recorder?.stop() }
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        runCatching { recorder?.release() }
        runCatching { player?.stop() }
        runCatching { player?.release() }
        recorder = null
        echoCanceler = null
        noiseSuppressor = null
        player = null
        runCatching { audioManager?.mode = previousAudioMode }
    }
}
