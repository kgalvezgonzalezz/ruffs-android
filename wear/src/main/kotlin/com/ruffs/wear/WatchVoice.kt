package com.ruffs.wear

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * La voz de las respuestas. Usa la voz del reloj; si el reloj no tiene una
 * instalada (o eliges «del teléfono»), el teléfono lee la respuesta y manda el
 * audio por Bluetooth/Wi-Fi, y el reloj lo reproduce por su altavoz.
 */
class WatchVoice(
    private val ctx: Context,
    /** Cambió el estado (motor listo, empezó/terminó de hablar, error). */
    private val onChange: (speaking: Boolean, error: String?) -> Unit,
) : TextToSpeech.OnInitListener {

    enum class Engine { STARTING, READY, MISSING }

    @Volatile var engine = Engine.STARTING; private set
    var engineInfo: String = ""; private set
    @Volatile var speaking = false; private set

    private val tts: TextToSpeech? = runCatching { TextToSpeech(ctx, this) }.getOrNull()
    private var queued: Pair<String, String>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var phoneJob: Job? = null
    @Volatile private var waitingAudio: String? = null
    @Volatile private var track: AudioTrack? = null
    private val channels = Wearable.getChannelClient(ctx)

    private val channelCallback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) {
            val id = channel.path.removePrefix(WatchLink.CHANNEL_AUDIO)
            if (!channel.path.startsWith(WatchLink.CHANNEL_AUDIO) || id != waitingAudio) {
                runCatching { channels.close(channel) }
                return
            }
            phoneJob?.cancel()
            phoneJob = scope.launch { playChannel(channel) }
        }
    }

    init {
        if (tts == null) engine = Engine.MISSING
        channels.registerChannelCallback(channelCallback)
    }

    override fun onInit(status: Int) {
        val t = tts
        if (status != TextToSpeech.SUCCESS || t == null) {
            engine = Engine.MISSING
            engineInfo = "no instalada"
        } else {
            val lang = t.setLanguage(Locale.getDefault())
            val ok = lang >= TextToSpeech.LANG_AVAILABLE || t.setLanguage(Locale("es")) >= TextToSpeech.LANG_AVAILABLE
            engine = if (ok) Engine.READY else Engine.MISSING
            engineInfo = if (ok) "lista (${t.voice?.locale?.toLanguageTag() ?: Locale.getDefault().toLanguageTag()})" else "sin español"
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(u: String?) { if (!speaking) post(true, null) }
                override fun onDone(u: String?) { if (u == "rend") post(false, null) }
                @Deprecated("Deprecated in Java")
                override fun onError(u: String?) { post(false, "La voz del reloj falló") }
                override fun onError(u: String?, code: Int) { post(false, "La voz del reloj falló ($code)") }
                override fun onStop(u: String?, interrupted: Boolean) { post(false, null) }
            })
        }
        scope.launch {
            onChange(speaking, null)
            queued?.let { (id, text) -> queued = null; speak(id, text) }
        }
    }

    private fun post(on: Boolean, err: String?) {
        scope.launch { speaking = on; onChange(on, err) }
    }

    /** ¿Se usará la voz del teléfono? */
    fun usesPhone(): Boolean = when (WatchLink.voiceMode(ctx)) {
        "phone" -> true
        "watch" -> false
        else -> engine == Engine.MISSING
    }

    fun speak(id: String, text: String) {
        stop()
        val clean = text.replace("•", ",").trim()
        if (clean.isEmpty()) return
        if (WatchLink.voiceMode(ctx) != "phone" && engine == Engine.STARTING) { queued = id to clean; return }
        if (usesPhone()) speakOnPhone(id, clean) else speakHere(clean)
    }

    private fun speakHere(text: String) {
        val t = tts
        if (t == null || engine != Engine.READY) { onChange(false, "El reloj no tiene voz instalada. Elige «Voz: del teléfono» en Ajustes."); return }
        t.setSpeechRate(WatchLink.speechRate(ctx))
        val max = runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(3900).coerceAtMost(3900)
        val parts = text.chunked(max)
        parts.forEachIndexed { i, p ->
            val uid = if (i == parts.lastIndex) "rend" else "r$i"
            t.speak(p, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, uid)
        }
    }

    private fun speakOnPhone(id: String, text: String) {
        val aid = "$id-${SystemClock.uptimeMillis() % 100000}"
        waitingAudio = aid
        speaking = true
        onChange(true, null)
        phoneJob = scope.launch {
            try {
                WatchLink.requestSpeech(ctx, aid, text)
            } catch (e: Exception) {
                finishPhone("No pude pedirle la voz al teléfono")
                return@launch
            }
            delay(30_000)   // si en 30 s no llegó el audio, se avisa
            if (waitingAudio == aid) finishPhone("El teléfono no mandó el audio")
        }
    }

    /** Mensaje /ruffs/voice_error del teléfono. */
    fun phoneVoiceFailed(text: String) {
        if (waitingAudio != null) finishPhone(text)
    }

    private fun finishPhone(err: String?) {
        waitingAudio = null
        speaking = false
        onChange(false, err)
    }

    /** Lee los trozos [largo][WAV] del canal y los va reproduciendo. */
    private suspend fun playChannel(channel: ChannelClient.Channel) {
        val queue = Channel<ByteArray>(Channel.UNLIMITED)
        val reader = scope.launch(Dispatchers.IO) {
            try {
                DataInputStream(Tasks.await(channels.getInputStream(channel)).buffered()).use { inp ->
                    while (isActive) {
                        val n = inp.readInt()
                        if (n <= 0 || n > 20_000_000) break
                        val b = ByteArray(n)
                        inp.readFully(b)
                        queue.send(b)
                    }
                }
            } catch (e: Exception) {
                Log.w("RUFFS-voice", "audio del teléfono: ${e.message}")
            } finally {
                queue.close()
                runCatching { channels.close(channel) }
            }
        }
        try {
            withContext(Dispatchers.IO) {
                for (wav in queue) {
                    if (waitingAudio == null) break
                    playWav(wav)
                }
                drain()
            }
            if (waitingAudio != null) finishPhone(null)
        } finally {
            reader.cancel()
            releaseTrack()
        }
    }

    private var trackRate = 0
    private var trackChannels = 0
    private var framesWritten = 0L

    private fun playWav(wav: ByteArray) {
        val w = parseWav(wav) ?: return
        if (track == null || trackRate != w.rate || trackChannels != w.channels) {
            drain(); releaseTrack()
            val mask = if (w.channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val min = AudioTrack.getMinBufferSize(w.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(w.rate).setChannelMask(mask).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, w.rate))
                .build()
            trackRate = w.rate; trackChannels = w.channels; framesWritten = 0
            track?.play()
        }
        val t = track ?: return
        var off = w.offset
        val end = w.offset + w.length
        while (off < end && waitingAudio != null) {
            val n = t.write(wav, off, minOf(8192, end - off))
            if (n <= 0) break
            off += n
        }
        framesWritten += (off - w.offset) / (2 * w.channels)
    }

    /** Espera a que suene lo que queda en el búfer. */
    private fun drain() {
        val t = track ?: return
        val until = SystemClock.uptimeMillis() + 10_000
        while (waitingAudio != null && t.playbackHeadPosition < framesWritten && SystemClock.uptimeMillis() < until) {
            Thread.sleep(40)
        }
    }

    private fun releaseTrack() {
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
        trackRate = 0
    }

    private class Wav(val rate: Int, val channels: Int, val offset: Int, val length: Int)

    /** WAV PCM de 16 bits (lo que entrega TextToSpeech.synthesizeToFile). */
    private fun parseWav(b: ByteArray): Wav? {
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        var rate = 0
        var ch = 1
        var bits = 16
        while (p + 8 <= b.size) {
            val id = String(b, p, 4)
            val size = bb.getInt(p + 4)
            val body = p + 8
            when (id) {
                "fmt " -> { ch = bb.getShort(body + 2).toInt(); rate = bb.getInt(body + 4); bits = bb.getShort(body + 14).toInt() }
                "data" -> {
                    if (rate <= 0 || bits != 16) return null
                    val len = if (size <= 0 || body + size > b.size) b.size - body else size
                    return Wav(rate, ch.coerceIn(1, 2), body, len - len % (2 * ch.coerceIn(1, 2)))
                }
            }
            if (size < 0) return null
            p = body + size + (size and 1)
        }
        return null
    }

    /** Solo compilaciones de prueba: reproducir un WAV como si llegara del teléfono. */
    fun debugPlay(wav: ByteArray) {
        if (!BuildConfig.DEBUG) return
        waitingAudio = "dbg"
        scope.launch(Dispatchers.IO) {
            playWav(wav)
            val written = framesWritten
            drain()
            Log.d("RUFFS-voice", "debug wav: ${wav.size} bytes, ${written} frames a ${trackRate} Hz, sonó hasta ${track?.playbackHeadPosition}")
            releaseTrack()
            waitingAudio = null
        }
    }

    fun stop() {
        queued = null
        tts?.stop()
        if (waitingAudio != null) {
            waitingAudio = null
            phoneJob?.cancel()
        }
        if (speaking) { speaking = false; onChange(false, null) }
    }

    fun shutdown() {
        stop()
        runCatching { channels.unregisterChannelCallback(channelCallback) }
        tts?.shutdown()
        scope.cancel()
        releaseTrack()
    }
}
