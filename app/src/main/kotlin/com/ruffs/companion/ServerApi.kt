package com.ruffs.companion

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Llamadas a RUFFS desde segundo plano (sin la página abierta), con la misma
 * sesión que la página (sus cookies). Prueba primero la última dirección que
 * respondió y luego las demás.
 */
object ServerApi {

    class NotSignedIn : Exception("Inicia sesión en la app")

    suspend fun getJson(ctx: Context, path: String, timeoutMs: Int = 8000): JSONObject = withContext(Dispatchers.IO) {
        val servers = ServerConfig.servers(ctx)
        val ordered = listOfNotNull(ServerConfig.lastGood(ctx)?.takeIf { it in servers }) + servers.filter { it != ServerConfig.lastGood(ctx) }
        var last: Exception = IllegalStateException("Sin servidor configurado")
        for (base in ordered) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    cookie(base)?.let { setRequestProperty("Cookie", it) }
                }
                when (val code = conn.responseCode) {
                    200 -> {
                        val text = conn.inputStream.bufferedReader().use { it.readText() }
                        if (base != ServerConfig.lastGood(ctx)) ServerConfig.setLastGood(ctx, base)
                        return@withContext JSONObject(text)
                    }
                    401, 403 -> throw NotSignedIn()
                    else -> last = IllegalStateException("HTTP $code")
                }
            } catch (e: NotSignedIn) {
                throw e
            } catch (e: Exception) {
                last = e
            } finally {
                conn?.disconnect()
            }
        }
        throw last
    }

    /** GET a la última dirección que respondió; devuelve solo el código HTTP. */
    suspend fun getCode(ctx: Context, path: String, timeoutMs: Int = 8000): Int = withContext(Dispatchers.IO) {
        val base = ServerConfig.lastGood(ctx) ?: ServerConfig.servers(ctx).firstOrNull()
            ?: throw IllegalStateException("Sin servidor configurado")
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Accept", "application/json")
            cookie(base)?.let { setRequestProperty("Cookie", it) }
        }
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) throw NotSignedIn()
            code
        } finally {
            conn.disconnect()
        }
    }

    /**
     * POST de formulario a la última dirección que respondió, leyendo la
     * respuesta línea a línea (streaming SSE de RUFFS). [onLine] devuelve false
     * para dejar de leer. Devuelve el código HTTP.
     */
    suspend fun postFormStream(
        ctx: Context, path: String, fields: Map<String, String>, timeoutMs: Int = 300_000,
        headers: Map<String, String> = emptyMap(),
        onLine: (String) -> Boolean,
    ): Int = withContext(Dispatchers.IO) {
        val base = ServerConfig.lastGood(ctx) ?: ServerConfig.servers(ctx).firstOrNull()
            ?: throw IllegalStateException("Sin servidor configurado")
        val body = fields.entries.joinToString("&") {
            java.net.URLEncoder.encode(it.key, "UTF-8") + "=" + java.net.URLEncoder.encode(it.value, "UTF-8")
        }.toByteArray()
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = timeoutMs
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept", "text/event-stream, application/json")
            cookie(base)?.let { setRequestProperty("Cookie", it) }
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        // Si cancelan la tarea (p. ej. Android para el trabajo), cortar la conexión:
        // la lectura está bloqueada y si no, el hilo seguiría esperando minutos.
        val onCancel = coroutineContext.job.invokeOnCompletion { if (it != null) runCatching { conn.disconnect() } }
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code == 401 || code == 403) throw NotSignedIn()
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: return@withContext code)
            stream.bufferedReader().use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    ensureActive()
                    if (!onLine(line)) break
                }
            }
            code
        } finally {
            onCancel.dispose()
            conn.disconnect()
        }
    }

    /** POST sin cuerpo que devuelve JSON (p. ej. /api/companion/watch/session). */
    suspend fun postJson(ctx: Context, path: String): JSONObject = withContext(Dispatchers.IO) {
        var text = ""
        val code = postFormStream(ctx, path, emptyMap(), 15_000) { text += it + "\n"; true }
        if (code !in 200..299) {
            val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull()
            throw IllegalStateException(detail?.ifBlank { null } ?: "HTTP $code")
        }
        JSONObject(text)
    }

    private fun cookie(base: String): String? = runCatching { CookieManager.getInstance().getCookie(base) }.getOrNull()
}
