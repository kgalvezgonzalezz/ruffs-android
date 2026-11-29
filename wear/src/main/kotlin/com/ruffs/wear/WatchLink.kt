package com.ruffs.wear

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Conexión con la app de RUFFS del teléfono (Wearable Data Layer: Bluetooth o
 * Wi-Fi, lo que tenga el reloj). El teléfono le pasa la pregunta a tu RUFFS y
 * devuelve la respuesta. Aquí también se guardan las últimas preguntas.
 */
object WatchLink {
    const val PATH_ASK = "/ruffs/ask"
    const val PATH_STATUS = "/ruffs/status"
    const val PATH_ANSWER = "/ruffs/answer"
    const val PATH_ERROR = "/ruffs/error"
    private const val CAPABILITY = "ruffs_phone"
    private const val MAX_HISTORY = 10

    class NoPhone : Exception("No encuentro la app de RUFFS en tu teléfono")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ruffs_watch", Context.MODE_PRIVATE)

    /** El teléfono emparejado que tiene la app de RUFFS (el más cercano). */
    private suspend fun phone(ctx: Context): String = withContext(Dispatchers.IO) {
        val info = Tasks.await(Wearable.getCapabilityClient(ctx).getCapability(CAPABILITY, CapabilityClient.FILTER_REACHABLE))
        (info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull())?.id ?: throw NoPhone()
    }

    /** Manda la pregunta; devuelve su id (la respuesta llega como mensaje). */
    suspend fun ask(ctx: Context, text: String): String {
        val id = UUID.randomUUID().toString().take(8)
        val node = phone(ctx)
        val body = JSONObject().put("id", id).put("text", text).toString().toByteArray(Charsets.UTF_8)
        withContext(Dispatchers.IO) { Tasks.await(Wearable.getMessageClient(ctx).sendMessage(node, PATH_ASK, body)) }
        save(ctx, id, question = text, answer = null)
        prefs(ctx).edit().putString("pending", id).apply()
        return id
    }

    data class Entry(val id: String, val question: String, val answer: String?, val error: Boolean, val at: Long)

    fun history(ctx: Context): List<Entry> {
        val arr = runCatching { JSONArray(prefs(ctx).getString("history", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Entry(o.optString("id"), o.optString("q"), o.optString("a").ifBlank { null }, o.optBoolean("err"), o.optLong("at"))
        }
    }

    fun pendingId(ctx: Context): String? = prefs(ctx).getString("pending", null)

    /** Guarda (o completa) una entrada; idempotente por id. */
    @Synchronized
    fun save(ctx: Context, id: String, question: String? = null, answer: String? = null, error: Boolean = false) {
        val list = history(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) {
            val e = list[i]
            list[i] = e.copy(question = question ?: e.question, answer = answer ?: e.answer, error = error || e.error)
        } else {
            list.add(0, Entry(id, question ?: "", answer, error, System.currentTimeMillis()))
        }
        val arr = JSONArray()
        list.take(MAX_HISTORY).forEach {
            arr.put(JSONObject().put("id", it.id).put("q", it.question).put("a", it.answer ?: "").put("err", it.error).put("at", it.at))
        }
        val e = prefs(ctx).edit().putString("history", arr.toString())
        if (answer != null && pendingId(ctx) == id) e.remove("pending")
        e.apply()
    }

    fun parse(data: ByteArray): Pair<String, String>? = runCatching {
        val j = JSONObject(String(data, Charsets.UTF_8)); j.optString("id") to j.optString("text")
    }.getOrNull()

    fun speakAnswers(ctx: Context) = prefs(ctx).getBoolean("speak", true)
    fun setSpeakAnswers(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("speak", on).apply()
}
