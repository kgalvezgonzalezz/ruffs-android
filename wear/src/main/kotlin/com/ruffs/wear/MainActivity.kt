package com.ruffs.wear

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognizerIntent
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.wear.input.RemoteInputIntentHelper
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * RUFFS en el reloj (diseño Prisma, el tema predeterminado de RUFFS): el logo,
 * un botón «Hablar», la pregunta y la respuesta (se desplaza con la corona) y
 * la respuesta leída en voz alta.
 *
 * Mientras RUFFS piensa, la pantalla se queda encendida (si se apaga, Wear OS
 * vuelve a la esfera y parecía que la app se cerraba) y cada 20 s se le
 * pregunta al teléfono si ya está la respuesta, por si el mensaje se perdió.
 */
class MainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    companion object {
        const val EXTRA_LISTEN = "listen"
        private const val KEY_TEXT = "pregunta"
        private const val TAG = "RUFFS-wear"
        private const val POLL_MS = 20_000L
        private const val GIVE_UP_MS = 6 * 60_000L
        private const val FRESH_MS = 10 * 60_000L
        @Volatile var visible = false
    }

    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var question: TextView
    private lateinit var answer: TextView
    private lateinit var talk: FrameLayout
    private lateinit var talkLabel: TextView
    private lateinit var voice: WatchVoice
    private var waitJob: Job? = null
    private var awakeJob: Job? = null

    private val input = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = if (res.resultCode == Activity.RESULT_OK)
            RemoteInput.getResultsFromIntent(res.data)?.getCharSequence(KEY_TEXT)?.toString()?.trim() else null
        if (!text.isNullOrEmpty()) send(text)
    }

    // Dictado directo: «Hablar» abre el micrófono sin pasos intermedios.
    private val voiceInput = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = if (res.resultCode == Activity.RESULT_OK)
            res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim() else null
        if (!text.isNullOrEmpty()) send(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        voice = WatchVoice(this) { speaking, err -> onVoice(speaking, err) }
        // Escucha mientras la app esté viva (también con la pantalla apagada).
        Wearable.getMessageClient(this).addListener(this)
        render()
        if (intent?.getBooleanExtra(EXTRA_LISTEN, false) == true) startInput()
        debugInject(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_LISTEN, false)) startInput()
        debugInject(intent)
    }

    /** Solo compilaciones de prueba: simular mensajes del teléfono (sin teléfono emparejado). */
    private fun debugInject(i: Intent?) {
        if (!BuildConfig.DEBUG || i == null) return
        i.getStringExtra("debug_wav")?.let { voice.debugPlay(java.io.File(filesDir, it).readBytes()); return }
        val a = i.getStringExtra("debug_a") ?: return
        val id = i.getStringExtra("debug_id") ?: ("dbg" + System.currentTimeMillis() % 100000)
        if (i.getBooleanExtra("debug_pending", false)) {
            // Igual que una pregunta real: queda pendiente y la respuesta llega
            // a la vez al servicio y a esta pantalla (como en el reloj).
            WatchLink.save(this, id, question = i.getStringExtra("debug_q") ?: "Prueba")
            getSharedPreferences("ruffs_watch", MODE_PRIVATE).edit().putString("pending", id)
                .putLong("pending_at", System.currentTimeMillis()).apply()
            render()
            keepAwake(true)
            startWaiting(id)
            val body = org.json.JSONObject().put("id", id).put("text", a).toString().toByteArray()
            lifecycleScope.launch {
                delay(i.getLongExtra("debug_delay", 1500))
                Thread { AnswerListenerService.handle(applicationContext, WatchLink.PATH_ANSWER, body) }.start()
                onMessageReceived(FakeEvent(WatchLink.PATH_ANSWER, body))
            }
            return
        }
        WatchLink.save(this, id, question = i.getStringExtra("debug_q") ?: "Prueba")
        WatchLink.save(this, id, answer = a)
        render()
        center(question)
        deliver(id)
    }

    private class FakeEvent(private val p: String, private val d: ByteArray) : MessageEvent {
        override fun getPath() = p
        override fun getData() = d
        override fun getSourceNodeId() = "debug"
        override fun getRequestId() = 0
    }

    override fun onResume() {
        super.onResume()
        visible = true
        render()
        scroll.requestFocus()   // la corona desplaza el texto
        resumePending()
        // Abriste la notificación: leer la respuesta que llegó mientras no mirabas
        WatchLink.history(this).firstOrNull()?.let { if (it.answer != null && !it.spoken) deliver(it.id) }
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    override fun onDestroy() {
        Wearable.getMessageClient(this).removeListener(this)
        voice.shutdown()
        super.onDestroy()
    }

    // ── Preguntar ─────────────────────────────────────────────────────────────
    /** Micrófono directo; si el reloj no tiene dictado, la pantalla de entrada del sistema. */
    private fun startInput() {
        voice.stop()
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.ask_label))
        if (i.resolveActivity(packageManager) == null || runCatching { voiceInput.launch(i) }.isFailure) startTyping()
    }

    /** Pantalla de entrada del sistema (dictado, teclado o emoji). Pulsación larga en «Hablar». */
    private fun startTyping() {
        voice.stop()
        val ri = RemoteInput.Builder(KEY_TEXT).setLabel(getString(R.string.ask_label)).build()
        val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(ri))
        runCatching { input.launch(i) }.onFailure { setStatus(getString(R.string.no_input)) }
    }

    private fun send(text: String) {
        voice.stop()
        question.text = text
        question.visibility = View.VISIBLE
        answer.visibility = View.GONE
        setStatus(getString(R.string.sending))
        setTalkEnabled(false)
        keepAwake(true)
        lifecycleScope.launch {
            try {
                val id = WatchLink.ask(this@MainActivity, text)
                if (WatchLink.pendingId(this@MainActivity) == id) setStatus(getString(R.string.thinking))
                startWaiting(id)
            } catch (e: WatchLink.NoPhone) {
                fail(getString(R.string.no_phone))
            } catch (e: Exception) {
                fail(getString(R.string.send_failed, e.message ?: ""))
            }
        }
    }

    private fun fail(msg: String) {
        setStatus(msg)
        setTalkEnabled(true)
        keepAwake(false)
    }

    /** Mientras no llegue la respuesta: preguntar al teléfono cada 20 s. */
    private fun startWaiting(id: String) {
        waitJob?.cancel()
        waitJob = lifecycleScope.launch {
            while (WatchLink.pendingId(this@MainActivity) == id) {
                delay(POLL_MS)
                if (WatchLink.pendingId(this@MainActivity) != id) break
                if (System.currentTimeMillis() - WatchLink.pendingSince(this@MainActivity) > GIVE_UP_MS) {
                    WatchLink.clearPending(this@MainActivity)
                    fail(getString(R.string.timeout))
                    break
                }
                runCatching { WatchLink.fetch(this@MainActivity, id) }
            }
        }
    }

    /** Al volver a la app con una pregunta pendiente: pedirla ya. */
    private fun resumePending() {
        val id = WatchLink.pendingId(this) ?: return
        if (System.currentTimeMillis() - WatchLink.pendingSince(this) > FRESH_MS) {
            WatchLink.clearPending(this)
            render()
            setStatus(getString(R.string.lost))
            return
        }
        setTalkEnabled(false)
        keepAwake(true)
        lifecycleScope.launch { runCatching { WatchLink.fetch(this@MainActivity, id) } }
        if (waitJob?.isActive != true) startWaiting(id)
    }

    // ── Respuestas del teléfono ───────────────────────────────────────────────
    override fun onMessageReceived(event: MessageEvent) {
        val path = event.path
        val (id, text) = WatchLink.parse(event.data) ?: return
        runOnUiThread {
            try {
                when (path) {
                    WatchLink.PATH_STATUS -> if (id == WatchLink.pendingId(this)) setStatus(text)
                    WatchLink.PATH_ANSWER, WatchLink.PATH_ERROR -> {
                        WatchLink.save(this, id, answer = text, error = path == WatchLink.PATH_ERROR)
                        waitJob?.cancel()
                        render()
                        center(question)
                        deliver(id)
                        RuffsTileService.refresh(this)
                    }
                    WatchLink.PATH_VOICE_ERROR -> voice.phoneVoiceFailed(text)
                }
            } catch (e: Exception) {
                Log.e(TAG, "mensaje $path", e)
            }
        }
    }

    /**
     * Avisar de una respuesta nueva una sola vez: vibrar y leerla. Da igual si
     * el servicio de fondo la guardó primero (antes eso hacía que no se leyera).
     */
    private fun deliver(id: String) {
        val e = WatchLink.history(this).firstOrNull() ?: return
        if (e.id != id || e.answer == null || e.spoken) { maybeSleep(); return }
        WatchLink.markSpoken(this, id)
        if (System.currentTimeMillis() - maxOf(e.answeredAt, e.at) > FRESH_MS) { maybeSleep(); return }
        vibrate()
        if (!e.error && WatchLink.speakAnswers(this)) voice.speak(id, e.answer) else maybeSleep()
    }

    private fun onVoice(speaking: Boolean, err: String?) {
        if (err != null) setStatus(err)
        if (speaking) keepAwake(true) else maybeSleep()
    }

    private fun maybeSleep() {
        if (WatchLink.pendingId(this) == null && !voice.speaking) keepAwake(false)
    }

    /** Pantalla encendida mientras piensa o habla (máx. 7 min, por la batería). */
    private fun keepAwake(on: Boolean) {
        awakeJob?.cancel()
        if (on && WatchLink.keepScreenOn(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            awakeJob = lifecycleScope.launch {
                delay(7 * 60_000L)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun render() {
        if (!::status.isInitialized) return
        val last = WatchLink.history(this).firstOrNull()
        val pending = WatchLink.pendingId(this)
        setTalkEnabled(pending == null || last?.answer != null)
        if (last == null) {
            status.text = getString(R.string.hint)
            question.visibility = View.GONE
            answer.visibility = View.GONE
            return
        }
        question.text = last.question
        question.visibility = View.VISIBLE
        when {
            last.answer != null -> {
                status.text = if (last.error) getString(R.string.error_title) else ""
                answer.text = last.answer
                answer.visibility = View.VISIBLE
                answer.setTextColor(color(if (last.error) R.color.prisma_error else R.color.prisma_fg))
            }
            last.id == pending -> {
                answer.visibility = View.GONE
                if (status.text.isNullOrBlank() || status.text == getString(R.string.hint)) status.text = getString(R.string.thinking)
            }
            else -> {
                answer.visibility = View.GONE
                if (status.text.isNullOrBlank()) status.text = getString(R.string.lost)
            }
        }
    }

    /** Lleva [v] al centro de la pantalla, donde el círculo es más ancho (nada cortado). */
    private fun center(v: View) {
        scroll.post {
            val y = v.top - (scroll.height - minOf(v.height, scroll.height / 2)) / 2
            scroll.smoothScrollTo(0, y.coerceAtLeast(0))
        }
    }

    private fun setStatus(text: CharSequence) {
        status.text = text
        if (text.isNotBlank()) center(status)
    }

    private fun setTalkEnabled(on: Boolean) {
        talk.isEnabled = on
        talk.alpha = if (on) 1f else 0.55f
    }

    private fun vibrate() {
        val v = getSystemService(Vibrator::class.java) ?: return
        runCatching { v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    // ── Interfaz (diseño Prisma, pantallas redondas) ──────────────────────────
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    private fun buildUi(): View {
        val w = resources.displayMetrics.widthPixels
        val round = resources.configuration.isScreenRound
        // En pantallas redondas, el texto va dentro del cuadrado inscrito en el
        // círculo (≈14,6 % por lado): así ninguna palabra queda cortada por el borde.
        val side = (w * (if (round) 0.15 else 0.06)).toInt()
        scroll = ScrollView(this).apply {
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.screen_bg)
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            // El texto se desvanece al llegar al borde redondo, en vez de verse cortado.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength((w * if (round) 0.18 else 0.08).toInt())
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(side, (w * 0.06).toInt(), side, (w * (if (round) 0.30 else 0.10)).toInt())
        }
        // Logo de RUFFS + nombre con el degradado de Prisma
        col.addView(ImageView(this).apply {
            setImageResource(R.drawable.ruffs_logo)
            contentDescription = getString(R.string.app_name)
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(-2, dp(38f))
        })
        col.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.3f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.prisma_cyan))
            post {
                paint.shader = LinearGradient(0f, 0f, width.toFloat(), 0f,
                    color(R.color.prisma_cyan), color(R.color.prisma_violet), Shader.TileMode.CLAMP)
                invalidate()
            }
        })
        // Botón «Hablar»: círculo con degradado violeta → cian y micrófono
        talk = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.talk_button)
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.talk_long)
            setOnClickListener { startInput() }
            setOnLongClickListener { startTyping(); true }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_mic)
                layoutParams = FrameLayout.LayoutParams(dp(30f), dp(30f), Gravity.CENTER)
            })
            layoutParams = LinearLayout.LayoutParams(dp(60f), dp(60f)).apply { topMargin = dp(6f) }
        }
        col.addView(talk)
        talkLabel = TextView(this).apply {
            text = getString(R.string.talk)
            setTextColor(color(R.color.prisma_fg)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(4f), 0, 0)
        }
        col.addView(talkLabel)
        status = TextView(this).apply {
            setTextColor(color(R.color.prisma_muted)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }
        col.addView(status)
        question = TextView(this).apply {
            setTextColor(color(R.color.prisma_muted)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.ITALIC); gravity = Gravity.CENTER
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bubble)
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
        }
        col.addView(question)
        answer = TextView(this).apply {
            setTextColor(color(R.color.prisma_fg)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.12f)
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE   // sin «me-dia»
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bubble)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            // Tocar la respuesta: leerla otra vez (o callar)
            setOnClickListener {
                if (voice.speaking) voice.stop()
                else WatchLink.history(this@MainActivity).firstOrNull()?.let { e ->
                    if (e.answer != null && !e.error) voice.speak(e.id, e.answer)
                }
            }
        }
        col.addView(answer)
        col.addView(TextView(this).apply {
            text = getString(R.string.settings_open)
            setTextColor(color(R.color.prisma_cyan)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.pill)
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12f) }
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        })
        scroll.addView(col)
        return scroll
    }
}
