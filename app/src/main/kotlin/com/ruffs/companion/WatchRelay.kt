package com.ruffs.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Puente reloj ↔ RUFFS. La app de Wear OS no puede llegar a tu PC (sin
 * Tailscale ni sesión): manda la pregunta al teléfono por la conexión
 * Bluetooth/Wi-Fi del reloj (Wearable Data Layer), el teléfono se la pasa a
 * RUFFS con tu sesión y le devuelve la respuesta.
 *
 * Mensajes (JSON en el cuerpo):
 *   reloj → teléfono  /ruffs/ask     {id, text}
 *   teléfono → reloj  /ruffs/status  {id, text}   («Pensando…», «Buscando…»)
 *                     /ruffs/answer  {id, text}
 *                     /ruffs/error   {id, text}
 */
object WatchRelay {
    private const val TAG = "RUFFS-watch"
    const val PATH_ASK = "/ruffs/ask"
    const val PATH_STATUS = "/ruffs/status"
    const val PATH_ANSWER = "/ruffs/answer"
    const val PATH_ERROR = "/ruffs/error"
    private const val MAX_ANSWER = 4000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ruffs_watch", Context.MODE_PRIVATE)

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

    /** Recibido desde el reloj: responder a ese mismo reloj. */
    fun handleFromWatch(ctx: Context, nodeId: String, payload: ByteArray) {
        val j = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
        val id = j.optString("id")
        val msg = Wearable.getMessageClient(ctx)
        scope.launch {
            answer(ctx, j.optString("text")) { path, text ->
                val body = JSONObject().put("id", id).put("text", text).toString().toByteArray(Charsets.UTF_8)
                runCatching { Tasks.await(msg.sendMessage(nodeId, path, body)) }
                    .onFailure { Log.w(TAG, "no se pudo responder al reloj: ${it.message}") }
            }
        }
    }
}

/** Lo despierta Google Play Services cuando el reloj manda un mensaje /ruffs/… */
class WatchRelayService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WatchRelay.PATH_ASK) WatchRelay.handleFromWatch(applicationContext, event.sourceNodeId, event.data)
    }
}

/** Solo en compilaciones de prueba: simular una pregunta del reloj (sin reloj emparejado). */
class WatchRelayDebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val q = intent.getStringExtra("q") ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                WatchRelay.answer(ctx.applicationContext, q) { path, text -> Log.i("RUFFS-watch", "→ reloj $path: $text") }
            } finally {
                pending.finish()
            }
        }
    }
}
