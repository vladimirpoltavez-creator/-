package tv.subs

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity(), TeeAudioProcessor.AudioBufferSink {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var subtitles: TextView
    private lateinit var recognitionStatus: TextView
    private lateinit var translationStatus: TextView
    private lateinit var recognitionProgress: ProgressBar
    private lateinit var translationProgress: ProgressBar
    private val prefs by lazy { getSharedPreferences("subtitle_settings", Context.MODE_PRIVATE) }
    private var sourceLanguage = TranslateLanguage.ENGLISH
    private val worker = Executors.newSingleThreadExecutor()
    private val queued = AtomicInteger()
    private val lastPartialAt = AtomicLong(0)
    @Volatile private var recognizer: Recognizer? = null
    private var model: Model? = null
    private var translator: Translator? = null
    @Volatile private var translatorReady = false
    @Volatile private var translatorDownloading = false
    @Volatile private var targetLanguage = TranslateLanguage.RUSSIAN
    private var rate = 48000
    private var channels = 2
    private var encoding = C.ENCODING_PCM_16BIT
    private var subtitleSize = 28f
    private var subtitlesEnabled = true
    private var lastTranslated = ""
    private var lastTranslationAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sentence = StringBuilder()
    private val flushSentence = Runnable {
        val text = sentence.toString()
        sentence.setLength(0)
        translateText(text)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        playerView = PlayerView(this).apply { useController = false; keepScreenOn = true }
        subtitles = label(subtitleSize).apply { visibility = View.GONE }
        recognitionStatus = label(14f).apply { gravity = Gravity.CENTER }
        translationStatus = label(14f).apply { gravity = Gravity.CENTER }
        recognitionProgress = ProgressBar(this).apply { isIndeterminate = true }
        translationProgress = ProgressBar(this).apply { isIndeterminate = true }
        root.addView(playerView)
        root.addView(subtitles, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = 24; rightMargin = 24; bottomMargin = 48
        })
        root.addView(recognitionStatus, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 18 })
        root.addView(recognitionProgress, FrameLayout.LayoutParams(32, 32, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 62 })
        root.addView(translationStatus, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 106 })
        root.addView(translationProgress, FrameLayout.LayoutParams(32, 32, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 150 })
        setContentView(root)
        sourceLanguage = prefs.getString("source_language", TranslateLanguage.ENGLISH) ?: TranslateLanguage.ENGLISH
        targetLanguage = prefs.getString("target_language", TranslateLanguage.RUSSIAN) ?: TranslateLanguage.RUSSIAN
        subtitleSize = prefs.getFloat("subtitle_size", 28f)
        subtitlesEnabled = prefs.getBoolean("subtitles_enabled", true)

        val uri = intent.data
        if (uri == null) {
            setRecognitionStatus("Откройте канал в LAMPA и выберите «Субтитры ТВ».", false)
            return
        }
        play(uri)
        prepareModels()
    }

    private fun label(sp: Float) = TextView(this).apply {
        textSize = sp
        setTextColor(Color.WHITE)
        setBackgroundColor(0xB0000000.toInt())
        setPadding(20, 10, 20, 10)
        gravity = Gravity.CENTER
    }

    private fun setRecognitionStatus(message: String, busy: Boolean = false) = runOnUiThread {
        recognitionStatus.text = message
        recognitionStatus.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        recognitionProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun setTranslationStatus(message: String, busy: Boolean = false) = runOnUiThread {
        translationStatus.text = message
        translationStatus.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        translationProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun play(uri: android.net.Uri) {
        val tee = TeeAudioProcessor(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder().setAudioProcessors(arrayOf(tee)).build()
        }
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(30000)
        intent.getStringArrayExtra("headers")?.let { values ->
            http.setDefaultRequestProperties(values.toList().chunked(2)
                .filter { it.size == 2 }.associate { it[0] to it[1] })
        }
        player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .build().also { exo ->
                playerView.player = exo
                exo.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        setRecognitionStatus("Ошибка воспроизведения: ${error.errorCodeName}", false)
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY && translatorReady && recognizer != null) {
                            setRecognitionStatus("Распознавание готово", false); setTranslationStatus("Переводчик готов", false)
                        }
                    }
                })
                exo.setMediaItem(MediaItem.fromUri(uri))
                exo.prepare()
                exo.playWhenReady = true
            }
    }

    private fun prepareModels() {
        setRecognitionStatus("Подготовка модели распознавания…", true)
        createTranslator()
        worker.execute {
            try {
                val modelName = voskModelName(sourceLanguage)
                val modelDir = File(filesDir, modelName)
                val marker = File(filesDir, "$modelName.ready")
                if (!marker.exists() || !modelDir.isDirectory) {
                    downloadAndInstallVosk(modelName, modelDir)
                    marker.writeText("ready")
                }
                setRecognitionStatus("Запускаю распознавание речи…", true)
                val loaded = Model(modelDir.absolutePath)
                val rec = Recognizer(loaded, 16000.0f)
                synchronized(this) {
                    model?.close()
                    model = loaded
                    recognizer = rec
                }
                updateReadyStatus()
            } catch (e: Exception) {
                setRecognitionStatus("Ошибка модели распознавания: ${e.localizedMessage ?: "неизвестная ошибка"}", false)
            }
        }
    }

    private fun createTranslator() {
        translatorDownloading = true
        translatorReady = false
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLanguage)
            .setTargetLanguage(targetLanguage)
            .build()
        val newTranslator = Translation.getClient(options)
        val old = translator
        translator = newTranslator
        old?.close()
        setTranslationStatus("Загрузка модели перевода… (процент ML Kit недоступен)", true)
        newTranslator.downloadModelIfNeeded()
            .addOnSuccessListener {
                translatorDownloading = false
                translatorReady = true
                updateReadyStatus()
            }
            .addOnFailureListener { error ->
                translatorDownloading = false
                translatorReady = false
                setTranslationStatus("Не удалось загрузить переводчик: ${error.localizedMessage}", false)
            }
    }

    private fun downloadAndInstallVosk(name: String, destination: File) {
        val tempZip = File(cacheDir, "$name.zip.part")
        val url = URL("https://alphacephei.com/vosk/models/$name.zip")
        val connection = url.openConnection().apply {
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty("Accept-Encoding", "identity")
        }
        val total = connection.contentLengthLong
        var received = 0L
        connection.getInputStream().use { input ->
            tempZip.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    received += count
                    val percent = if (total > 0) (received * 100 / total).toInt().coerceIn(0, 100) else -1
                    val amount = "%.1f".format(received / 1_000_000.0)
                    setRecognitionStatus(if (percent >= 0)
                        "Распознавание: $percent% · $amount МБ"
                    else "Распознавание: $amount МБ", true)
                }
            }
        }
        setRecognitionStatus("Распаковка модели распознавания…", true)
        val root = filesDir.canonicalFile
        val staging = File(filesDir, "$name.installing")
        if (staging.exists()) staging.deleteRecursively()
        staging.mkdirs()
        ZipInputStream(tempZip.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(staging, entry.name).canonicalFile
                require(out.path.startsWith(staging.canonicalPath + File.separator) || out == staging) {
                    "Недопустимый путь внутри архива"
                }
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().buffered().use { zip.copyTo(it) }
                }
                zip.closeEntry()
            }
        }
        tempZip.delete()
        // Vosk archive contains a top-level model directory.
        val extracted = File(staging, name)
        val actual = if (extracted.isDirectory) extracted else staging
        if (destination.exists()) destination.deleteRecursively()
        check(actual.renameTo(destination)) { "Не удалось сохранить модель на устройстве" }
        if (staging.exists()) staging.deleteRecursively()
    }

    private fun updateReadyStatus() {
        if (recognizer != null) setRecognitionStatus("Распознавание готово", false)
        if (translatorReady) setTranslationStatus("Переводчик готов", false)
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        if (sampleRateHz > 0) rate = sampleRateHz
        if (channelCount > 0) channels = channelCount
        this.encoding = encoding
    }

    override fun handleBuffer(buffer: java.nio.ByteBuffer) {
        val currentRecognizer = recognizer ?: return
        if (encoding != C.ENCODING_PCM_16BIT || rate <= 0 || channels <= 0 || queued.get() >= 30) return
        val input = buffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder()).asShortBuffer()
        val sampleCount = input.remaining()
        val frames = sampleCount / channels
        if (frames <= 0) return
        val outputFrames = max(1, (frames.toLong() * 16000L / rate).toInt())
        val mono = ShortArray(outputFrames)
        for (i in mono.indices) {
            val frame = min(frames - 1, (i.toLong() * rate / 16000L).toInt())
            var sum = 0
            for (channel in 0 until channels) sum += input.get(frame * channels + channel).toInt()
            mono[i] = (sum / channels).toShort()
        }
        queued.incrementAndGet()
        worker.execute {
            try {
                val rec = recognizer ?: return@execute
                if (rec.acceptWaveForm(mono, mono.size)) {
                    val text = JSONObject(rec.result).optString("text")
                    queueSentence(text)
                }
            } catch (_: Exception) {
                // A malformed audio chunk should not terminate playback or the worker.
            } finally {
                queued.decrementAndGet()
            }
        }
    }

    // Склеивает финальные фрагменты Vosk в одну реплику; буфер живёт в главном потоке.
    private fun queueSentence(text: String) {
        val part = text.trim()
        if (part.isEmpty()) return
        mainHandler.post {
            mainHandler.removeCallbacks(flushSentence)
            if (sentence.isNotEmpty()) sentence.append(' ')
            sentence.append(part)
            if (sentence.length >= 160) flushSentence.run()
            else mainHandler.postDelayed(flushSentence, 1200)
        }
    }

    private fun translateText(text: String) {
        val clean = text.trim()
        if (clean.isBlank() || !translatorReady || clean == lastTranslated) return
        val now = System.currentTimeMillis()
        if (clean.length < 3 || (clean == lastTranslated && now - lastTranslationAt < 2500)) return
        lastTranslated = clean
        lastTranslationAt = now
        translator?.translate(clean)
            ?.addOnSuccessListener { translated ->
                runOnUiThread {
                    if (subtitlesEnabled && translated.isNotBlank()) {
                        subtitles.text = translated
                        subtitles.visibility = View.VISIBLE
                    }
                }
            }
            ?.addOnFailureListener {
                runOnUiThread { setTranslationStatus("Ошибка перевода: ${it.localizedMessage}", false) }
            }
    }

    private fun showSettings() {
        val items = arrayOf(
            "Язык речи: ${languageName(sourceLanguage)}",
            "Язык перевода: ${languageName(targetLanguage)}",
            "Размер субтитров: ${subtitleSize.toInt()}",
            if (subtitlesEnabled) "Скрыть субтитры" else "Показать субтитры",
            "Повторить загрузку переводчика"
        )
        AlertDialog.Builder(this)
            .setTitle("Настройки субтитров")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseSourceLanguage()
                    1 -> chooseLanguage()
                    2 -> { subtitleSize = if (subtitleSize >= 40f) 22f else subtitleSize + 4f; subtitles.textSize = subtitleSize; prefs.edit().putFloat("subtitle_size", subtitleSize).apply(); showSettings() }
                    3 -> { subtitlesEnabled = !subtitlesEnabled; prefs.edit().putBoolean("subtitles_enabled", subtitlesEnabled).apply(); subtitles.visibility = if (subtitlesEnabled && subtitles.text.isNotBlank()) View.VISIBLE else View.GONE }
                    4 -> createTranslator()
                }
            }.setNegativeButton("Закрыть", null).show()
    }

    private fun chooseSourceLanguage() {
        val codes = listOf(
            TranslateLanguage.ENGLISH, TranslateLanguage.RUSSIAN, TranslateLanguage.GERMAN,
            TranslateLanguage.FRENCH, TranslateLanguage.SPANISH, TranslateLanguage.POLISH
        )
        AlertDialog.Builder(this).setTitle("Язык речи (модель распознавания)")
            .setItems(codes.map { languageName(it) }.toTypedArray()) { _, index ->
                sourceLanguage = codes[index]
                mainHandler.removeCallbacks(flushSentence)
                sentence.setLength(0)
                prefs.edit().putString("source_language", sourceLanguage).apply()
                recognizer?.close()
                recognizer = null
                model?.close()
                model = null
                translatorReady = false
                createTranslator()
                worker.execute {
                    try {
                        val modelName = voskModelName(sourceLanguage)
                        val modelDir = File(filesDir, modelName)
                        val marker = File(filesDir, "$modelName.ready")
                        if (!marker.exists() || !modelDir.isDirectory) {
                            setRecognitionStatus("Скачивание модели ${languageName(sourceLanguage)}…", true)
                            downloadAndInstallVosk(modelName, modelDir)
                            marker.writeText("ready")
                        }
                        setRecognitionStatus("Загрузка модели распознавания…", true)
                        val loaded = Model(modelDir.absolutePath)
                        val rec = Recognizer(loaded, 16000.0f)
                        synchronized(this) {
                            model?.close()
                            model = loaded
                            recognizer = rec
                        }
                        updateReadyStatus()
                    } catch (e: Exception) {
                        setRecognitionStatus("Ошибка модели: ${e.localizedMessage ?: "неизвестная ошибка"}", false)
                    }
                }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun voskModelName(language: String): String = when (language) {
        TranslateLanguage.RUSSIAN -> "vosk-model-small-ru-0.22"
        TranslateLanguage.GERMAN -> "vosk-model-small-de-0.15"
        TranslateLanguage.FRENCH -> "vosk-model-small-fr-0.22"
        TranslateLanguage.SPANISH -> "vosk-model-small-es-0.42"
        TranslateLanguage.POLISH -> "vosk-model-small-pl-0.22"
        else -> "vosk-model-small-en-us-0.15"
    }

    private fun chooseLanguage() {
        val codes = listOf(
            TranslateLanguage.RUSSIAN, TranslateLanguage.ENGLISH, TranslateLanguage.LITHUANIAN,
            TranslateLanguage.LATVIAN, TranslateLanguage.ESTONIAN, TranslateLanguage.POLISH,
            TranslateLanguage.GERMAN, TranslateLanguage.FRENCH, TranslateLanguage.SPANISH,
            TranslateLanguage.TURKISH, TranslateLanguage.UKRAINIAN
        )
        val names = codes.map { languageName(it) }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Язык субтитров")
            .setItems(names) { _, index ->
                targetLanguage = codes[index]
                prefs.edit().putString("target_language", targetLanguage).apply()
                createTranslator()
            }.setNegativeButton("Отмена", null).show()
    }

    private fun languageName(code: String): String = when (code) {
        TranslateLanguage.RUSSIAN -> "Русский"
        TranslateLanguage.ENGLISH -> "Английский"
        TranslateLanguage.POLISH -> "Польский"
        TranslateLanguage.GERMAN -> "Немецкий"
        TranslateLanguage.FRENCH -> "Французский"
        TranslateLanguage.SPANISH -> "Испанский"
        TranslateLanguage.LITHUANIAN -> "Литовский"
        TranslateLanguage.LATVIAN -> "Латышский"
        TranslateLanguage.ESTONIAN -> "Эстонский"
        TranslateLanguage.TURKISH -> "Турецкий"
        TranslateLanguage.UKRAINIAN -> "Украинский"
        else -> code
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val exo = player
        when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { showSettings(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (exo != null) exo.playWhenReady = !exo.playWhenReady
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { exo?.seekBack(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { exo?.seekForward(); return true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                subtitleSize = min(48f, subtitleSize + 2f)
                subtitles.textSize = subtitleSize
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                subtitleSize = max(18f, subtitleSize - 2f)
                subtitles.textSize = subtitleSize
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (exo != null) { finish(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        playerView.player = null
        player?.release()
        player = null
        translator?.close()
        translator = null
        recognizer?.close()
        recognizer = null
        model?.close()
        model = null
        worker.shutdownNow()
        super.onDestroy()
    }
}
