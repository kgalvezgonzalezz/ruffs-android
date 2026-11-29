package com.ruffs.wear

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Conexión con la app de RUFFS del teléfono (Wearable Data Layer: Bluetooth o
 * Wi-Fi, lo que tenga el reloj). El teléfono le pasa la pregunta a tu RUFFS y
 * devuelve la respuesta. Aquí también se guardan las últimas preguntas y los
 * ajustes del reloj.
 */
object WatchLink {
    const val PATH_ASK = "/ruffs/ask"
    const val PATH_FETCH = "/ruffs/fetch"
    const val PATH_PING = "/ruffs/ping"
    const val PATH_SPEAK = "/ruffs/speak"
    const val PATH_STATUS = "/ruffs/status"
    const val PATH_ANSWER = "/ruffs/answer"
    const val PATH_ERROR = "/ruffs/error"
    const val PATH_PONG = "/ruffs/pong"
    const val PATH_VOICE_ERROR = "/ruffs/voice_error"
    const val CHANNEL_AUDIO = "/ruffs/audio/"
    private const val CAPABILITY = "ruffs_phone"
    private const val MAX_HISTORY = 10

    class NoPhone : Exception("No encuentro la app de RUFFS en tu teléfono")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ruffs_watch", Context.MODE_PRIVATE)

    /** El teléfono emparejado que tiene la app de RUFFS (el más cercano), o null. */
    suspend fun phoneNode(ctx: Context): Node? = withContext(Dispatchers.IO) {
        val info = Tasks.await(Wearable.getCapabilityClient(ctx).getCapability(CAPABILITY, CapabilityClient.FILTER_REACHABLE))
        info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull()
    }

    /** Todos los equipos conectados al reloj (tengan o no la app de RUFFS). */
    suspend fun connectedNodes(ctx: Context): List<Node> = withContext(Dispatchers.IO) {
        runCatching { Tasks.await(Wearable.getNodeClient(ctx).connectedNodes) }.getOrDefault(emptyList())
    }

    private suspend fun phone(ctx: Context): String = phoneNode(ctx)?.id ?: throw NoPhone()

    private suspend fun sendTo(ctx: Context, path: String, body: JSONObject) {
        val node = phone(ctx)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        withContext(Dispatchers.IO) { Tasks.await(Wearable.getMessageClient(ctx).sendMessage(node, path, bytes)) }
    }

    /** Manda la pregunta; devuelve su id (la respuesta llega como mensaje). */
    suspend fun ask(ctx: Context, text: String): String {
        val id = UUID.randomUUID().toString().take(8)
        sendTo(ctx, PATH_ASK, JSONObject().put("id", id).put("text", text))
        save(ctx, id, question = text, answer = null)
        prefs(ctx).edit().putString("pending", id).putLong("pending_at", System.currentTimeMillis()).apply()
        return id
    }

    /** ¿Ya está la respuesta? (por si el mensaje se perdió). */
    suspend fun fetch(ctx: Context, id: String) = sendTo(ctx, PATH_FETCH, JSONObject().put("id", id))

    /** Prueba de conexión (Ajustes → Sincronizar). La respuesta llega por /ruffs/pong. */
    suspend fun ping(ctx: Context, id: String) = sendTo(ctx, PATH_PING, JSONObject().put("id", id))

    /** El reloj no tiene voz: que el teléfono la lea y mande el audio. */
    suspend fun requestSpeech(ctx: Context, id: String, text: String) =
        sendTo(ctx, PATH_SPEAK, JSONObject().put("id", id).put("text", text).put("rate", speechRate(ctx).toDouble()))

    data class Entry(
        val id: String, val question: String, val answer: String?, val error: Boolean, val at: Long,
        val spoken: Boolean = false, val answeredAt: Long = 0,
    )

    fun history(ctx: Context): List<Entry> {
        val arr = runCatching { JSONArray(prefs(ctx).getString("history", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Entry(
                o.optString("id"), o.optString("q"), o.optString("a").ifBlank { null }, o.optBoolean("err"), o.optLong("at"),
                o.optBoolean("spoken"), o.optLong("aat"),
            )
        }
    }

    fun pendingId(ctx: Context): String? = prefs(ctx).getString("pending", null)
    fun pendingSince(ctx: Context): Long = prefs(ctx).getLong("pending_at", 0)

    fun clearPending(ctx: Context) = prefs(ctx).edit().remove("pending").remove("pending_at").apply()

    /** Guarda (o completa) una entrada; idempotente por id. */
    @Synchronized
    fun save(ctx: Context, id: String, question: String? = null, answer: String? = null, error: Boolean = false) {
        val list = history(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == id }
        val now = System.currentTimeMillis()
        if (i >= 0) {
            val e = list[i]
            // Una respuesta buena no se pisa con un error que llega después
            if (!(e.answer != null && !e.error && error)) {
                list[i] = e.copy(
                    question = question ?: e.question,
                    answer = answer ?: e.answer,
                    error = if (answer != null) error else e.error,
                    answeredAt = if (answer != null && e.answer == null) now else e.answeredAt,
                )
            }
        } else {
            list.add(0, Entry(id, question ?: "", answer, error, now, answeredAt = if (answer != null) now else 0))
        }
        write(ctx, list)
        if (answer != null && pendingId(ctx) == id) clearPending(ctx)
    }

    @Synchronized
    fun markSpoken(ctx: Context, id: String) = write(ctx, history(ctx).map { if (it.id == id) it.copy(spoken = true) else it })

    @Synchronized
    fun clearHistory(ctx: Context) = prefs(ctx).edit().remove("history").remove("pending").remove("pending_at").apply()

    private fun write(ctx: Context, list: List<Entry>) {
        val arr = JSONArray()
        list.take(MAX_HISTORY).forEach {
            arr.put(
                JSONObject().put("id", it.id).put("q", it.question).put("a", it.answer ?: "").put("err", it.error)
                    .put("at", it.at).put("spoken", it.spoken).put("aat", it.answeredAt),
            )
        }
        prefs(ctx).edit().putString("history", arr.toString()).apply()
    }

    fun parse(data: ByteArray): Pair<String, String>? = runCatching {
        val j = JSONObject(String(data, Charsets.UTF_8)); j.optString("id") to j.optString("text")
    }.getOrNull()

    // ── Ajustes ───────────────────────────────────────────────────────────────
    fun speakAnswers(ctx: Context) = prefs(ctx).getBoolean("speak", true)
    fun setSpeakAnswers(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("speak", on).apply()

    /** "auto" (la del reloj; si no tiene, la del teléfono), "watch" o "phone". */
    fun voiceMode(ctx: Context): String = prefs(ctx).getString("voice", "auto") ?: "auto"
    fun setVoiceMode(ctx: Context, v: String) = prefs(ctx).edit().putString("voice", v).apply()

    fun speechRate(ctx: Context): Float = prefs(ctx).getFloat("rate", 1f)
    fun setSpeechRate(ctx: Context, r: Float) = prefs(ctx).edit().putFloat("rate", r).apply()

    /** Pantalla encendida mientras RUFFS piensa (si se apaga, el reloj vuelve a la esfera). */
    fun keepScreenOn(ctx: Context) = prefs(ctx).getBoolean("keep_on", true)
    fun setKeepScreenOn(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("keep_on", on).apply()

    fun lastSync(ctx: Context): String? = prefs(ctx).getString("last_sync", null)
    fun setLastSync(ctx: Context, s: String) = prefs(ctx).edit().putString("last_sync", s).apply()
}
