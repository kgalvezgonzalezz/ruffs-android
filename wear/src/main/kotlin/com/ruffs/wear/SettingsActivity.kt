package com.ruffs.wear

import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Ajustes del reloj: «Sincronizar» prueba toda la cadena (reloj → teléfono →
 * tu PC → sesión → voz) y dice qué falla; además la voz y la pantalla.
 */
class SettingsActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    private lateinit var scroll: ScrollView
    private lateinit var syncBtn: TextView
    private lateinit var results: TextView
    private lateinit var speakRow: TextView
    private lateinit var voiceRow: TextView
    private lateinit var rateRow: TextView
    private lateinit var keepRow: TextView
    private lateinit var testRow: TextView
    private lateinit var voice: WatchVoice
    @Volatile private var pongId: String? = null
    private var pong: CompletableDeferred<JSONObject>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        voice = WatchVoice(this) { speaking, err ->
            testRow.text = getString(if (speaking) R.string.stop_voice else R.string.test_voice)
            if (err != null) results.text = line(false, err)
        }
        Wearable.getMessageClient(this).addListener(this)
        refresh()
        WatchLink.lastSync(this)?.let { results.text = it }
    }

    override fun onResume() {
        super.onResume()
        scroll.requestFocus()
    }

    override fun onDestroy() {
        Wearable.getMessageClient(this).removeListener(this)
        voice.shutdown()
        super.onDestroy()
    }

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            WatchLink.PATH_PONG -> {
                val j = runCatching { JSONObject(String(event.data, Charsets.UTF_8)) }.getOrNull() ?: return
                if (j.optString("id") == pongId) pong?.complete(j)
            }
            WatchLink.PATH_VOICE_ERROR -> {
                val text = WatchLink.parse(event.data)?.second ?: return
                runOnUiThread { voice.phoneVoiceFailed(text) }
            }
        }
    }

    // ── Sincronizar ───────────────────────────────────────────────────────────
    private fun sync() {
        syncBtn.isEnabled = false
        syncBtn.text = getString(R.string.syncing)
        results.text = ""
        lifecycleScope.launch {
            val out = SpannableStringBuilder()
            var allOk = true
            fun add(ok: Boolean?, text: String) {
                if (ok == false) allOk = false
                out.append(line(ok, text)).append("\n")
                results.text = out
            }
            try {
                val node = runCatching { WatchLink.phoneNode(this@SettingsActivity) }.getOrNull()
                if (node == null) {
                    val any = WatchLink.connectedNodes(this@SettingsActivity)
                    add(false, if (any.isEmpty()) getString(R.string.sync_no_phone)
                        else getString(R.string.sync_no_app, any.first().displayName))
                    return@launch
                }
                add(true, getString(R.string.sync_phone, node.displayName))
                val id = "p" + SystemClock.uptimeMillis() % 1_000_000
                val wait = CompletableDeferred<JSONObject>()
                pongId = id; pong = wait
                val t0 = SystemClock.elapsedRealtime()
                if (runCatching { WatchLink.ping(this@SettingsActivity, id) }.isFailure) {
                    add(false, getString(R.string.sync_send_failed)); return@launch
                }
                val r = withTimeoutOrNull(15_000) { wait.await() }
                if (r == null) { add(false, getString(R.string.sync_no_reply)); return@launch }
                add(true, getString(R.string.sync_app, r.optString("version"), SystemClock.elapsedRealtime() - t0))
                when {
                    !r.optBoolean("configured") -> add(false, getString(R.string.sync_not_configured))
                    !r.optBoolean("server") -> add(false, getString(R.string.sync_pc_down, r.optString("detail")))
                    else -> {
                        add(true, getString(R.string.sync_pc_ok, r.optLong("ms")))
                        if (r.optBoolean("signed_in")) add(true, getString(R.string.sync_signed_in))
                        else add(false, getString(R.string.sync_signed_out))
                    }
                }
                // Si había una pregunta esperando, pedir su respuesta ahora
                WatchLink.pendingId(this@SettingsActivity)?.let { p ->
                    runCatching { WatchLink.fetch(this@SettingsActivity, p) }
                    add(null, getString(R.string.sync_fetched))
                }
            } finally {
                when (voice.engine) {
                    WatchVoice.Engine.READY -> add(true, getString(R.string.sync_voice_ok, voice.engineInfo))
                    WatchVoice.Engine.MISSING -> add(null, getString(R.string.sync_voice_missing))
                    WatchVoice.Engine.STARTING -> {}
                }
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                out.insert(0, line(if (allOk) true else false, getString(if (allOk) R.string.sync_all_ok else R.string.sync_problem, time)).append("\n"))
                results.text = out
                WatchLink.setLastSync(this@SettingsActivity, out.toString().trim())
                syncBtn.isEnabled = true
                syncBtn.text = getString(R.string.sync)
                scroll.post { scroll.smoothScrollTo(0, (results.top - scroll.height / 4).coerceAtLeast(0)) }
            }
        }
    }

    private fun line(ok: Boolean?, text: String): SpannableStringBuilder {
        val mark = when (ok) { true -> "✓ "; false -> "✗ "; null -> "• " }
        val c = color(when (ok) { true -> R.color.prisma_cyan; false -> R.color.prisma_error; null -> R.color.prisma_muted })
        return SpannableStringBuilder(mark + text).apply { setSpan(ForegroundColorSpan(c), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }

    // ── Opciones ──────────────────────────────────────────────────────────────
    private fun refresh() {
        speakRow.text = getString(if (WatchLink.speakAnswers(this)) R.string.speak_on else R.string.speak_off)
        voiceRow.text = getString(when (WatchLink.voiceMode(this)) {
            "watch" -> R.string.voice_watch; "phone" -> R.string.voice_phone; else -> R.string.voice_auto
        })
        rateRow.text = getString(when {
            WatchLink.speechRate(this) > 1.05f -> R.string.rate_fast
            WatchLink.speechRate(this) < 0.95f -> R.string.rate_slow
            else -> R.string.rate_normal
        })
        keepRow.text = getString(if (WatchLink.keepScreenOn(this)) R.string.keep_on_yes else R.string.keep_on_no)
    }

    // ── Interfaz ──────────────────────────────────────────────────────────────
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    private fun pill(textRes: Int, primary: Boolean = false, onClick: (TextView) -> Unit) = TextView(this).apply {
        text = getString(textRes)
        setTextColor(color(if (primary) R.color.prisma_bg else R.color.prisma_fg))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (primary) 14f else 13f)
        if (primary) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = ContextCompat.getDrawable(this@SettingsActivity, if (primary) R.drawable.pill_primary else R.drawable.pill)
        setPadding(dp(12f), dp(if (primary) 11f else 9f), dp(12f), dp(if (primary) 11f else 9f))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) }
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick(this) }
    }

    private fun buildUi(): View {
        val w = resources.displayMetrics.widthPixels
        val round = resources.configuration.isScreenRound
        val side = (w * (if (round) 0.13 else 0.06)).toInt()
        scroll = ScrollView(this).apply {
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.screen_bg)
            isFillViewport = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength((w * if (round) 0.18 else 0.08).toInt())
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(side, (w * 0.12).toInt(), side, (w * (if (round) 0.30 else 0.10)).toInt())
        }
        col.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextColor(color(R.color.prisma_cyan)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        syncBtn = pill(R.string.sync, primary = true) { sync() }.apply {
            // Más angosto: arriba el círculo es estrecho y cortaba las esquinas
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8f) }
            setPadding(dp(26f), dp(11f), dp(26f), dp(11f))
        }
        col.addView(syncBtn)
        results = TextView(this).apply {
            setTextColor(color(R.color.prisma_fg)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.1f)
            setPadding(dp(4f), dp(6f), dp(4f), dp(2f))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        col.addView(results)
        speakRow = pill(R.string.speak_on) {
            WatchLink.setSpeakAnswers(this, !WatchLink.speakAnswers(this))
            if (!WatchLink.speakAnswers(this)) voice.stop()
            refresh()
        }
        col.addView(speakRow)
        voiceRow = pill(R.string.voice_auto) {
            WatchLink.setVoiceMode(this, when (WatchLink.voiceMode(this)) { "auto" -> "watch"; "watch" -> "phone"; else -> "auto" })
            refresh()
        }
        col.addView(voiceRow)
        rateRow = pill(R.string.rate_normal) {
            val r = WatchLink.speechRate(this)
            WatchLink.setSpeechRate(this, when { r < 0.95f -> 1f; r > 1.05f -> 0.85f; else -> 1.25f })
            refresh()
        }
        col.addView(rateRow)
        testRow = pill(R.string.test_voice) {
            if (voice.speaking) voice.stop() else voice.speak("test", getString(R.string.test_voice_text))
        }
        col.addView(testRow)
        keepRow = pill(R.string.keep_on_yes) {
            WatchLink.setKeepScreenOn(this, !WatchLink.keepScreenOn(this))
            refresh()
        }
        col.addView(keepRow)
        col.addView(pill(R.string.clear_history) {
            WatchLink.clearHistory(this)
            RuffsTileService.refresh(this)
            results.text = line(true, getString(R.string.cleared))
        })
        col.addView(TextView(this).apply {
            text = getString(R.string.version, BuildConfig.VERSION_NAME)
            setTextColor(color(R.color.prisma_muted)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10f), 0, 0)
        })
        scroll.addView(col)
        return scroll
    }
}
