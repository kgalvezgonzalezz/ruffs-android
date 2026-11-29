package com.ruffs.wear

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.View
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
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * RUFFS en el reloj (diseño Prisma, el tema predeterminado de RUFFS): el logo,
 * un botón «Hablar», la pregunta y la respuesta (se desplaza con la corona) y,
 * si el reloj tiene parlante, la respuesta leída en voz alta.
 */
class MainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    companion object {
        const val EXTRA_LISTEN = "listen"
        private const val KEY_TEXT = "pregunta"
        @Volatile var visible = false
    }

    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var question: TextView
    private lateinit var answer: TextView
    private lateinit var talk: FrameLayout
    private lateinit var talkLabel: TextView
    private lateinit var speakToggle: TextView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var timeout: Job? = null

    private val input = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = if (res.resultCode == Activity.RESULT_OK)
            RemoteInput.getResultsFromIntent(res.data)?.getCharSequence(KEY_TEXT)?.toString()?.trim() else null
        if (!text.isNullOrEmpty()) send(text)
    }

    // Dictado directo: «Hablar» abre el micrófono sin pasos intermedios.
    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = if (res.resultCode == Activity.RESULT_OK)
            res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim() else null
        if (!text.isNullOrEmpty()) send(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        if (hasSpeaker()) {
            tts = TextToSpeech(this) { st ->
                ttsReady = st == TextToSpeech.SUCCESS
                if (ttsReady) runCatching { tts?.language = Locale.getDefault() }
            }
        }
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

    /** Solo compilaciones de prueba: simular una respuesta (sin teléfono emparejado). */
    private fun debugInject(i: Intent?) {
        if (!BuildConfig.DEBUG || i == null) return
        val a = i.getStringExtra("debug_a") ?: return
        val id = "dbg" + System.currentTimeMillis() % 100000
        WatchLink.save(this, id, question = i.getStringExtra("debug_q") ?: "Prueba")
        WatchLink.save(this, id, answer = a)
        render()
        center(question)
        speak(a)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        Wearable.getMessageClient(this).addListener(this)
        render()
        scroll.requestFocus()   // la corona desplaza el texto
    }

    override fun onPause() {
        visible = false
        Wearable.getMessageClient(this).removeListener(this)
        super.onPause()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    // ── Preguntar ─────────────────────────────────────────────────────────────
    /** Micrófono directo; si el reloj no tiene dictado, la pantalla de entrada del sistema. */
    private fun startInput() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.ask_label))
        if (i.resolveActivity(packageManager) == null || runCatching { voice.launch(i) }.isFailure) startTyping()
    }

    /** Pantalla de entrada del sistema (dictado, teclado o emoji). Pulsación larga en «Hablar». */
    private fun startTyping() {
        val ri = RemoteInput.Builder(KEY_TEXT).setLabel(getString(R.string.ask_label)).build()
        val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(ri))
        runCatching { input.launch(i) }.onFailure { setStatus(getString(R.string.no_input)) }
    }

    private fun send(text: String) {
        tts?.stop()
        question.text = text
        question.visibility = View.VISIBLE
        answer.visibility = View.GONE
        setStatus(getString(R.string.sending))
        setTalkEnabled(false)
        lifecycleScope.launch {
            try {
                WatchLink.ask(this@MainActivity, text)
                timeout?.cancel()
                timeout = launch {
                    delay(180_000)
                    if (WatchLink.pendingId(this@MainActivity) != null) {
                        setStatus(getString(R.string.timeout))
                        setTalkEnabled(true)
                    }
                }
            } catch (e: WatchLink.NoPhone) {
                setStatus(getString(R.string.no_phone))
                setTalkEnabled(true)
            } catch (e: Exception) {
                setStatus(getString(R.string.send_failed, e.message ?: ""))
                setTalkEnabled(true)
            }
        }
    }

    // ── Respuestas del teléfono ───────────────────────────────────────────────
    override fun onMessageReceived(event: MessageEvent) {
        val (id, text) = WatchLink.parse(event.data) ?: return
        runOnUiThread {
            when (event.path) {
                WatchLink.PATH_STATUS -> if (id == WatchLink.pendingId(this)) setStatus(text)
                WatchLink.PATH_ANSWER, WatchLink.PATH_ERROR -> {
                    val err = event.path == WatchLink.PATH_ERROR
                    val wasPending = id == WatchLink.pendingId(this)
                    WatchLink.save(this, id, answer = text, error = err)
                    timeout?.cancel()
                    render()
                    center(question)
                    if (wasPending) {
                        vibrate()
                        if (!err) speak(text)
                    }
                    TileService.getUpdater(this).requestUpdate(RuffsTileService::class.java)
                }
            }
        }
    }

    private fun render() {
        if (!::status.isInitialized) return
        val last = WatchLink.history(this).firstOrNull()
        val pending = WatchLink.pendingId(this)
        setTalkEnabled(pending == null || last?.answer != null)
        speakToggle.visibility = if (tts != null) View.VISIBLE else View.GONE
        speakToggle.text = getString(if (WatchLink.speakAnswers(this)) R.string.speak_on else R.string.speak_off)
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
            else -> status.text = ""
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

    private fun speak(text: String) {
        if (!ttsReady || !WatchLink.speakAnswers(this)) return
        tts?.speak(text.take(3000), TextToSpeech.QUEUE_FLUSH, null, "ruffs")
    }

    private fun hasSpeaker(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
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
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bubble)
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
        }
        col.addView(question)
        answer = TextView(this).apply {
            setTextColor(color(R.color.prisma_fg)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.12f)
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bubble)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) }
            setOnClickListener { WatchLink.history(this@MainActivity).firstOrNull()?.answer?.let { a -> speak(a) } }
        }
        col.addView(answer)
        speakToggle = TextView(this).apply {
            setTextColor(color(R.color.prisma_cyan)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); gravity = Gravity.CENTER
            setPadding(0, dp(12f), 0, dp(4f))
            setOnClickListener {
                WatchLink.setSpeakAnswers(this@MainActivity, !WatchLink.speakAnswers(this@MainActivity))
                if (!WatchLink.speakAnswers(this@MainActivity)) tts?.stop()
                render()
            }
        }
        col.addView(speakToggle)
        scroll.addView(col)
        return scroll
    }
}
