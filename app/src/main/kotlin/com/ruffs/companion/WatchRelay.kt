package com.ruffs.companion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Puente reloj ↔ RUFFS. La app de Wear OS no puede llegar a tu PC (sin
 * Tailscale ni sesión): manda la pregunta al teléfono por la conexión
 * Bluetooth/Wi-Fi del reloj (Wearable Data Layer), el teléfono se la pasa a
 * RUFFS con tu sesión y le devuelve la respuesta.
 *
 * Mensajes (JSON en el cuerpo):
 *   reloj → teléfono  /ruffs/ask     {id, text}
 *                     /ruffs/fetch   {id}             (¿ya está mi respuesta?)
 *                     /ruffs/ping    {id}             (Ajustes → Sincronizar)
 *                     /ruffs/speak   {id, text, rate} (el reloj no tiene voz)
 *   teléfono → reloj  /ruffs/status  {id, text}   («Pensando…», «Buscando…»)
 *                     /ruffs/answer  {id, text}
 *                     /ruffs/error   {id, text}
 *                     /ruffs/pong    {id, checks…}
 *                     /ruffs/voice_error {id, text}
 *   canal /ruffs/audio/<id>: trozos [largo][WAV] con la respuesta leída.
 *
 * La pregunta se responde en un trabajo «urgente» de WorkManager: así Android
 * no congela la app del teléfono a mitad de la respuesta (pasaba con la app en
 * segundo plano: RUFFS respondía, pero el reloj nunca lo recibía). La
 * respuesta queda guardada y el reloj la vuelve a pedir si se perdió.
 */
object WatchRelay {
    private const val TAG = "RUFFS-watch"
    const val PATH_ASK = "/ruffs/ask"
    const val PATH_STATUS = "/ruffs/status"
    const val PATH_ANSWER = "/ruffs/answer"
    const val PATH_ERROR = "/ruffs/error"
    const val PATH_FETCH = "/ruffs/fetch"
    const val PATH_PING = "/ruffs/ping"
    const val PATH_PONG = "/ruffs/pong"
    const val PATH_SPEAK = "/ruffs/speak"
    const val PATH_VOICE_ERROR = "/ruffs/voice_error"
    const val CHANNEL_AUDIO = "/ruffs/audio/"
    private const val MAX_ANSWER = 4000
    private const val KEEP_RESULTS = 15
    private const val WORKING_MAX_MS = 10 * 60_000L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ruffs_watch", Context.MODE_PRIVATE)

    // ── Responder ─────────────────────────────────────────────────────────────
    /** Responde una pregunta; [reply] recibe (ruta, texto). */
    suspend fun answer(ctx: Context, question: String, reply: (String, String) -> Unit) {
        val text = question.trim()
        if (text.isEmpty()) { reply(PATH_ERROR, "No te escuché. Prueba otra vez."); return }
        if (!ServerConfig.isConfigured(ctx)) {
            reply(PATH_ERROR, "Configura tu RUFFS en la app del teléfono."); return
        }
        try {
            reply(PATH_STATUS, "Pensando…")
            var sid = prefs(ctx).getString("session", null) ?: newSession(ctx)
            var result = ask(ctx, sid, text, reply)
            if (result == null) {           // el chat «Reloj» ya no existe: crear otro
                sid = newSession(ctx)
                result = ask(ctx, sid, text, reply)
            }
            val clean = cleanAnswer(result ?: "")
            if (clean.isBlank()) reply(PATH_ERROR, "RUFFS no devolvió respuesta. Mira el chat «Reloj» en el teléfono.")
            else reply(PATH_ANSWER, clean.take(MAX_ANSWER))
        } catch (e: ServerApi.NotSignedIn) {
            reply(PATH_ERROR, "Inicia sesión en RUFFS en la app del teléfono.")
        } catch (e: Exception) {
            Log.w(TAG, "falló: ${e.message}")
            reply(PATH_ERROR, "No pude hablar con RUFFS: ${e.message ?: "sin conexión"}")
        }
    }

    private suspend fun newSession(ctx: Context): String {
        val j = ServerApi.postJson(ctx, "/api/companion/watch/session")
        val sid = j.getString("session_id")
        prefs(ctx).edit().putString("session", sid).apply()
        return sid
    }

    /** Envía al chat «Reloj» (modo agente: recordatorios, calendario, web…).
     *  Devuelve el texto de la respuesta final, o null si el chat no existe. */
    private suspend fun ask(ctx: Context, sid: String, text: String, reply: (String, String) -> Unit): String? {
        val sb = StringBuilder()
        var errorText: String? = null
        var lastStatus = ""
        val tz = java.util.TimeZone.getDefault()
        val code = ServerApi.postFormStream(
            ctx, "/api/chat_stream", mapOf("message" to text, "session" to sid, "mode" to "agent"),
            // Hora del teléfono (para «recuérdame mañana a las 8»), como la página.
            headers = mapOf("X-Tz-Offset" to (tz.getOffset(System.currentTimeMillis()) / 60000).toString(), "X-Tz-Name" to tz.id),
        ) { line ->
            if (!line.startsWith("data:")) return@postFormStream true
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") return@postFormStream false
            val j = runCatching { JSONObject(data) }.getOrNull() ?: return@postFormStream true
            when {
                j.has("error") -> errorText = j.optString("error")
                j.optString("type") == "tool_start" -> {
                    // Ronda con herramientas: lo dicho antes era un anuncio, no la respuesta.
                    sb.setLength(0)
                    val status = toolStatus(j.optString("tool"))
                    if (status != lastStatus) { lastStatus = status; reply(PATH_STATUS, status) }
                }
                j.has("delta") && !j.optBoolean("thinking") -> sb.append(j.optString("delta"))
            }
            true
        }
        if (code == 404) return null
        if (code !in 200..299) throw IllegalStateException(errorText ?: "HTTP $code")
        if (sb.isBlank() && errorText != null) throw IllegalStateException(errorText)
        return sb.toString()
    }

    private fun toolStatus(tool: String) = when {
        tool.contains("search") || tool.contains("fetch") -> "Buscando en la web…"
        tool.contains("calendar") -> "Revisando tu calendario…"
        tool.contains("note") || tool.contains("task") -> "Anotando…"
        tool.contains("email") -> "Revisando tu correo…"
        tool.contains("image") -> "Haciendo la imagen…"
        else -> "Trabajando en eso…"
    }

    /** Sin razonamiento ni Markdown: en la muñeca se lee texto plano. */
    fun cleanAnswer(s: String): String = s
        .replace(Regex("(?s)<think(?:ing)?>.*?</think(?:ing)?>"), "")
        .replace(Regex("(?s)```.*?```"), "[código: míralo en el teléfono]")
        .replace(Regex("!\\[[^]]*]\\([^)]*\\)"), "[imagen]")
        .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
        .replace(Regex("(?m)^#{1,6}\\s*"), "")
        .replace(Regex("(?m)^>\\s?"), "")
        .replace(Regex("(\\*\\*|__|`)"), "")
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "• ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    // ── Estado de cada pregunta (para reenviar respuestas perdidas) ───────────
    private fun results(ctx: Context): JSONObject =
        runCatching { JSONObject(prefs(ctx).getString("results", "{}")!!) }.getOrDefault(JSONObject())

    @Synchronized
    private fun putResult(ctx: Context, id: String, value: JSONObject) {
        val all = results(ctx)
        all.put(id, value.put("at", System.currentTimeMillis()))
        val keys = all.keys().asSequence().toList().sortedByDescending { all.optJSONObject(it)?.optLong("at") ?: 0L }
        for (k in keys.drop(KEEP_RESULTS)) all.remove(k)
        prefs(ctx).edit().putString("results", all.toString()).apply()
    }

    private fun markWorking(ctx: Context, id: String, status: String) =
        putResult(ctx, id, JSONObject().put("state", "working").put("status", status))

    private fun markDone(ctx: Context, id: String, path: String, text: String) =
        putResult(ctx, id, JSONObject().put("state", "done").put("path", path).put("text", text))

    private fun body(id: String, text: String) =
        JSONObject().put("id", id).put("text", text).toString().toByteArray(Charsets.UTF_8)

    /** Al reloj que preguntó; si ese nodo no responde, a los relojes conectados. */
    fun send(ctx: Context, nodeId: String, path: String, payload: ByteArray): Boolean {
        val msg = Wearable.getMessageClient(ctx)
        if (runCatching { Tasks.await(msg.sendMessage(nodeId, path, payload)) }.isSuccess) return true
        val nodes = runCatching { Tasks.await(Wearable.getNodeClient(ctx).connectedNodes) }.getOrDefault(emptyList())
        var ok = false
        for (n in nodes) if (n.id != nodeId && runCatching { Tasks.await(msg.sendMessage(n.id, path, payload)) }.isSuccess) ok = true
        if (!ok) Log.w(TAG, "no se pudo mandar $path al reloj (queda guardada)")
        return ok
    }

    // ── Mensajes del reloj ────────────────────────────────────────────────────
    /** Llamado en un hilo de fondo de Google Play Services. */
    fun handleFromWatch(ctx: Context, nodeId: String, path: String, payload: ByteArray) {
        val j = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
        val id = j.optString("id").ifBlank { return }
        when (path) {
            PATH_ASK -> {
                val prev = results(ctx).optJSONObject(id)
                if (prev?.optString("state") == "done") { resend(ctx, nodeId, id, prev); return }  // repetido
                markWorking(ctx, id, "Pensando…")
                enqueue(ctx, "watch-ask-$id", AskWorker::class.java, workDataOf("id" to id, "text" to j.optString("text"), "node" to nodeId))
            }
            PATH_FETCH -> {
                val r = results(ctx).optJSONObject(id)
                when {
                    r == null -> send(ctx, nodeId, PATH_ERROR, body(id, "El teléfono no recibió la pregunta. Vuelve a preguntar."))
                    r.optString("state") == "done" -> resend(ctx, nodeId, id, r)
                    System.currentTimeMillis() - r.optLong("at") > WORKING_MAX_MS ->
                        send(ctx, nodeId, PATH_ERROR, body(id, "Se cortó la respuesta. Vuelve a preguntar."))
                    else -> send(ctx, nodeId, PATH_STATUS, body(id, r.optString("status").ifBlank { "Pensando…" }))
                }
            }
            PATH_PING -> runBlocking {
                val p = pong(ctx, id)
                if (BuildConfig.DEBUG) Log.d(TAG, "pong $p")
                send(ctx, nodeId, PATH_PONG, p.toString().toByteArray(Charsets.UTF_8))
            }
            PATH_SPEAK -> enqueue(
                ctx, "watch-speak", SpeakWorker::class.java,
                workDataOf("id" to id, "text" to j.optString("text").take(3800), "node" to nodeId, "rate" to j.optDouble("rate", 1.0).toFloat()),
            )
        }
    }

    private fun resend(ctx: Context, nodeId: String, id: String, r: JSONObject) =
        send(ctx, nodeId, r.optString("path", PATH_ANSWER), body(id, r.optString("text")))

    private fun enqueue(ctx: Context, name: String, cls: Class<out CoroutineWorker>, data: Data) {
        val req = OneTimeWorkRequest.Builder(cls)
            .setInputData(data)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, req)
    }

    /** Ajustes → Sincronizar (en el reloj): qué funciona y qué no. */
    private suspend fun pong(ctx: Context, id: String): JSONObject {
        val out = JSONObject().put("id", id).put("version", BuildConfig.VERSION_NAME).put("phone", Build.MODEL ?: "teléfono")
        val configured = ServerConfig.isConfigured(ctx)
        out.put("configured", configured)
        if (!configured) return out.put("server", false).put("signed_in", false).put("detail", "Configura tu RUFFS en la app del teléfono")
        val (best, res) = withTimeoutOrNull(9000) {
            ServerProbe.pickBest(ServerConfig.servers(ctx), ServerConfig.lastGood(ctx))
        } ?: (null to emptyList())
        val hit = res.firstOrNull { it.url == best && it.ok }
        out.put("server", hit != null)
        out.put("signed_in", hit?.detail?.contains("sesión iniciada") == true)
        out.put("ms", hit?.millis ?: 0)
        out.put("detail", hit?.detail ?: res.firstOrNull()?.detail ?: "Tu PC no responde")
        if (hit != null) ServerConfig.setLastGood(ctx, hit.url)
        return out
    }

    // ── Trabajos ──────────────────────────────────────────────────────────────
    private const val CHANNEL = "ruffs_watch_relay"

    /** Solo se usa en Android 11 o anterior (ahí un trabajo urgente necesita aviso). */
    private fun foreground(ctx: Context, text: String): ForegroundInfo {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reloj", NotificationManager.IMPORTANCE_MIN))
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ruffs)
            .setContentTitle("RUFFS")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        return ForegroundInfo(4310, n)
    }

    /** Responde la pregunta del reloj sin que Android congele la app. */
    class AskWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun getForegroundInfo() = foreground(applicationContext, "Respondiendo a tu reloj…")

        override suspend fun doWork(): Result {
            val ctx = applicationContext
            val id = inputData.getString("id") ?: return Result.success()
            val node = inputData.getString("node") ?: return Result.success()
            val prev = results(ctx).optJSONObject(id)
            if (prev?.optString("state") == "done") { resend(ctx, node, id, prev); return Result.success() }
            answer(ctx, inputData.getString("text").orEmpty()) { path, text ->
                if (path == PATH_STATUS) markWorking(ctx, id, text) else markDone(ctx, id, path, text)
                send(ctx, node, path, body(id, text))
            }
            return Result.success()
        }
    }

    /**
     * El reloj no tiene voz instalada: el teléfono lee la respuesta a audio y
     * se la manda por un canal, en trozos (el reloj empieza con el primero).
     */
    class SpeakWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun getForegroundInfo() = foreground(applicationContext, "Leyendo en tu reloj…")

        override suspend fun doWork(): Result {
            val ctx = applicationContext
            val id = inputData.getString("id") ?: return Result.success()
            val node = inputData.getString("node") ?: return Result.success()
            val text = inputData.getString("text").orEmpty().ifBlank { return Result.success() }
            val tts = initTts(ctx) ?: run {
                send(ctx, node, PATH_VOICE_ERROR, body(id, "El teléfono tampoco tiene voz instalada."))
                return Result.success()
            }
            val cc = Wearable.getChannelClient(ctx)
            if (BuildConfig.DEBUG && node == "debug-node") {      // prueba sin reloj: solo sintetizar
                val f = File(ctx.cacheDir, "watch_tts_dbg.wav")
                val ok = synth(tts, chunks(text).first(), f, "dbg")
                val small = to16k(f.readBytes())
                File(ctx.cacheDir, "watch_tts_dbg16.wav").writeBytes(small)
                Log.d(TAG, "tts ok=$ok bytes=${f.length()} → ${small.size} trozos=${chunks(text).size}")
                tts.shutdown()
                return Result.success()
            }
            try {
                tts.setSpeechRate(inputData.getFloat("rate", 1f))
                val ch = Tasks.await(cc.openChannel(node, CHANNEL_AUDIO + id))
                DataOutputStream(Tasks.await(cc.getOutputStream(ch)).buffered()).use { out ->
                    for ((i, chunk) in chunks(text).withIndex()) {
                        val f = File(ctx.cacheDir, "watch_tts_$i.wav")
                        if (!synth(tts, chunk, f, "w$i")) continue
                        val bytes = to16k(f.readBytes())
                        f.delete()
                        out.writeInt(bytes.size)
                        out.write(bytes)
                        out.flush()
                    }
                    out.writeInt(0)
                }
                runCatching { Tasks.await(cc.close(ch)) }
            } catch (e: Exception) {
                Log.w(TAG, "audio al reloj falló: ${e.message}")
                send(ctx, node, PATH_VOICE_ERROR, body(id, "No pude mandar el audio al reloj."))
            } finally {
                tts.shutdown()
            }
            return Result.success()
        }

        private suspend fun initTts(ctx: Context): TextToSpeech? {
            var engine: TextToSpeech? = null
            val ok = withTimeoutOrNull(8000) {
                suspendCancellableCoroutine { c ->
                    engine = TextToSpeech(ctx) { st -> if (c.isActive) c.resume(st == TextToSpeech.SUCCESS) }
                }
            } == true
            val t = engine ?: return null
            if (!ok) { t.shutdown(); return null }
            if (t.setLanguage(Locale.getDefault()) < TextToSpeech.LANG_AVAILABLE) t.setLanguage(Locale("es"))
            return t
        }

        private suspend fun synth(tts: TextToSpeech, text: String, f: File, uid: String): Boolean =
            withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine { c ->
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(u: String?) {}
                        override fun onDone(u: String?) { if (u == uid && c.isActive) c.resume(true) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(u: String?) { if (u == uid && c.isActive) c.resume(false) }
                        override fun onError(u: String?, code: Int) { if (u == uid && c.isActive) c.resume(false) }
                    })
                    if (tts.synthesizeToFile(text, null, f, uid) != TextToSpeech.SUCCESS && c.isActive) c.resume(false)
                }
            } == true && f.length() > 44

        /**
         * WAV PCM 16 bits → 16 kHz mono (la voz se entiende igual y pesa un
         * tercio: importa por Bluetooth). Si no se puede leer, va tal cual.
         */
        private fun to16k(wav: ByteArray): ByteArray {
            val bb = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (wav.size < 44 || String(wav, 0, 4) != "RIFF") return wav
            var p = 12; var rate = 0; var ch = 1; var bits = 0
            while (p + 8 <= wav.size) {
                val cid = String(wav, p, 4); val size = bb.getInt(p + 4); val b = p + 8
                if (cid == "fmt ") { ch = bb.getShort(b + 2).toInt(); rate = bb.getInt(b + 4); bits = bb.getShort(b + 14).toInt() }
                if (cid == "data") {
                    if (bits != 16 || rate <= 16000 || ch !in 1..2) return wav
                    val len = if (size <= 0 || b + size > wav.size) wav.size - b else size
                    val frames = len / (2 * ch)
                    val outFrames = (frames.toLong() * 16000 / rate).toInt()
                    val out = java.nio.ByteBuffer.allocate(44 + outFrames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    out.put("RIFF".toByteArray()).putInt(36 + outFrames * 2).put("WAVE".toByteArray())
                    out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                    out.put("data".toByteArray()).putInt(outFrames * 2)
                    fun sample(f: Int): Int {
                        val o = b + f * 2 * ch
                        return if (ch == 2) (bb.getShort(o) + bb.getShort(o + 2)) / 2 else bb.getShort(o).toInt()
                    }
                    for (i in 0 until outFrames) {
                        val pos = i.toDouble() * rate / 16000
                        val i0 = pos.toInt().coerceAtMost(frames - 1)
                        val i1 = (i0 + 1).coerceAtMost(frames - 1)
                        val t = pos - i0
                        out.putShort((sample(i0) * (1 - t) + sample(i1) * t).toInt().toShort())
                    }
                    return out.array()
                }
                if (size < 0) return wav
                p = b + size + (size and 1)
            }
            return wav
        }

        /** Frases agrupadas en trozos cortos: el primero llega rápido. */
        private fun chunks(text: String): List<String> {
            val parts = text.split(Regex("(?<=[.!?:;\\n])\\s+")).filter { it.isNotBlank() }
            val out = ArrayList<String>()
            val sb = StringBuilder()
            for (p in parts) {
                val limit = if (out.isEmpty()) 90 else 400
                if (sb.isNotEmpty() && sb.length + p.length > limit) { out.add(sb.toString()); sb.setLength(0) }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(p)
            }
            if (sb.isNotEmpty()) out.add(sb.toString())
            return out
        }
    }
}

/** Lo despierta Google Play Services cuando el reloj manda un mensaje /ruffs/… */
class WatchRelayService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        runCatching { WatchRelay.handleFromWatch(applicationContext, event.sourceNodeId, event.path, event.data) }
            .onFailure { Log.w("RUFFS-watch", "mensaje del reloj falló: ${it.message}") }
    }
}

/**
 * Solo en compilaciones de prueba: simular el reloj (sin reloj emparejado).
 * extra q = pregunta (respuesta al log); extra path + id + text = mensaje
 * completo por el camino real (trabajo, guardado, reenvío).
 */
class WatchRelayDebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val path = intent.getStringExtra("path")
        if (path != null) {
            val body = JSONObject().put("id", intent.getStringExtra("id") ?: "dbg").put("text", intent.getStringExtra("text").orEmpty())
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try { WatchRelay.handleFromWatch(ctx.applicationContext, "debug-node", path, body.toString().toByteArray()) } finally { pending.finish() }
            }
            return
        }
        val q = intent.getStringExtra("q") ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                WatchRelay.answer(ctx.applicationContext, q) { p, text -> Log.i("RUFFS-watch", "→ reloj $p: $text") }
            } finally {
                pending.finish()
            }
        }
    }
}
