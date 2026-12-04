package com.example.voice

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "VoiceEngine"

class VoiceEngine(
    private val context: Context,
    private val languageDetector: LanguageDetector,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val activeTtsSession = AtomicInteger(0)
    private val activeUtteranceCount = AtomicInteger(0)

    private var onTtsIdleCallback: (() -> Unit)? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentRecordingPath: String? = null

    private var mediaPlayer: MediaPlayer? = null
    private var playingPath: String? = null
    private var onPlaybackStateChanged: ((playingPath: String?) -> Unit)? = null

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        handleUtteranceFinished(utteranceId)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleUtteranceFinished(utteranceId)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleUtteranceFinished(utteranceId)
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech initialization failed with status=$status")
            }
        }
    }

    private fun handleUtteranceFinished(utteranceId: String?) {
        val sessionPrefix = "${activeTtsSession.get()}_"
        if (utteranceId == null || !utteranceId.startsWith(sessionPrefix)) return
        val remaining = activeUtteranceCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            mainHandler.post {
                onTtsIdleCallback?.invoke()
            }
        }
    }

    fun isSpeechRecognitionAvailable(): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context)

    fun cleanForSpeech(raw: String): String =
        raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("https?://\\S+"), " lien ")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("[\\p{So}\\p{Cn}]"), "")
            .replace(Regex("[*_#>~|]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun splitSentences(text: String): List<String> {
        val matches = Regex("[^.!?؟…]+[.!?؟…]*\\s*").findAll(text).map { it.value.trim() }.toList()
        return matches.filter { it.isNotBlank() }.ifEmpty {
            if (text.isNotBlank()) listOf(text) else emptyList()
        }
    }

    fun stopSpeaking() {
        activeTtsSession.incrementAndGet()
        activeUtteranceCount.set(0)
        onTtsIdleCallback = null
        mainHandler.post {
            try {
                tts?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop TTS", e)
            }
        }
    }

    fun speakMessage(text: String, onFinished: () -> Unit) {
        stopSpeaking()
        val clean = cleanForSpeech(text)
        if (clean.isBlank() || !ttsReady) {
            onFinished()
            return
        }
        val sessionId = activeTtsSession.get()
        val sentences = splitSentences(clean)
        if (sentences.isEmpty()) {
            onFinished()
            return
        }
        onTtsIdleCallback = onFinished
        activeUtteranceCount.set(sentences.size)

        mainHandler.post {
            val engine = tts ?: run {
                onFinished()
                return@post
            }
            sentences.forEachIndexed { idx, part ->
                val langTag = languageDetector.detectLang(part)
                val locale = Locale.forLanguageTag(langTag)
                engine.language = locale
                val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val utteranceId = "${sessionId}_$idx"
                engine.speak(part, queueMode, null, utteranceId)
            }
        }
    }

    fun startCallSpeechSession(onAllSpoken: () -> Unit): Int {
        stopSpeaking()
        val sessionId = activeTtsSession.get()
        onTtsIdleCallback = onAllSpoken
        return sessionId
    }

    fun enqueueCallSentence(sessionId: Int, rawSentence: String): Boolean {
        if (sessionId != activeTtsSession.get() || !ttsReady) return false
        val clean = cleanForSpeech(rawSentence)
        if (clean.isBlank()) return false
        activeUtteranceCount.incrementAndGet()
        mainHandler.post {
            if (sessionId != activeTtsSession.get()) {
                activeUtteranceCount.decrementAndGet()
                return@post
            }
            val engine = tts ?: return@post
            val langTag = languageDetector.detectLang(clean)
            engine.language = Locale.forLanguageTag(langTag)
            val utteranceId = "${sessionId}_${UUID.randomUUID()}"
            engine.speak(clean, TextToSpeech.QUEUE_ADD, null, utteranceId)
        }
        return true
    }

    fun pendingUtterancesCount(): Int = activeUtteranceCount.get()

    fun startAudioRecording(): String? {
        stopAudioRecording(deleteFile = true)
        return try {
            val dir = File(context.cacheDir, "voice").apply { mkdirs() }
            val file = File(dir, "lumen_voice_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(96_000)
                setAudioSamplingRate(44_100)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            currentRecordingPath = file.absolutePath
            file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "MediaRecorder unavailable, continuing with transcription only", e)
            currentRecordingPath = null
            mediaRecorder = null
            null
        }
    }

    fun stopAudioRecording(deleteFile: Boolean = false): String? {
        val path = currentRecordingPath
        val recorder = mediaRecorder
        mediaRecorder = null
        currentRecordingPath = null
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (e: Exception) {
                Log.w(TAG, "MediaRecorder stop warning", e)
            } finally {
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }
        if (deleteFile && path != null) {
            runCatching { File(path).delete() }
            return null
        }
        return path?.takeIf { File(it).exists() && File(it).length() > 0L }
    }

    fun toggleAudioPlayback(path: String, onStateChange: (playingPath: String?) -> Unit) {
        onPlaybackStateChanged = onStateChange
        if (playingPath == path) {
            stopAudioPlayback()
            return
        }
        stopAudioPlayback()
        if (!File(path).exists()) {
            onStateChange(null)
            return
        }
        try {
            val player = MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener {
                    stopAudioPlayback()
                }
                setOnErrorListener { _, _, _ ->
                    stopAudioPlayback()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
            playingPath = path
            onStateChange(path)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to play voice audio", e)
            stopAudioPlayback()
        }
    }

    fun stopAudioPlayback() {
        val player = mediaPlayer
        mediaPlayer = null
        playingPath = null
        if (player != null) {
            runCatching {
                if (player.isPlaying) player.stop()
                player.release()
            }
        }
        onPlaybackStateChanged?.invoke(null)
    }

    fun startSpeechRecognition(
        langTag: String,
        onPartial: (String) -> Unit,
        onFinal: (text: String, confidence: Float) -> Unit,
        onError: (errorCode: Int) -> Unit,
    ) {
        mainHandler.post {
            destroySpeechRecognizerInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError(SpeechRecognizer.ERROR_CLIENT)
                return@post
            }
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            speechRecognizer = recognizer

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                private var latestPartial = ""

                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull().orEmpty()
                    if (text.isNotBlank()) {
                        latestPartial = text
                        onPartial(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val finalText = matches?.firstOrNull().orEmpty().ifBlank { latestPartial }
                    val conf = scores?.firstOrNull() ?: 1f
                    onFinal(finalText, conf)
                }

                override fun onError(error: Int) {
                    if (latestPartial.isNotBlank() &&
                        (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)
                    ) {
                        onFinal(latestPartial, 0.7f)
                    } else {
                        onError(error)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start SpeechRecognizer", e)
                onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    fun stopSpeechRecognition(cancel: Boolean) {
        mainHandler.post {
            val recognizer = speechRecognizer
            if (recognizer != null) {
                runCatching {
                    if (cancel) {
                        recognizer.cancel()
                        destroySpeechRecognizerInternal()
                    } else {
                        recognizer.stopListening()
                    }
                }
            }
        }
    }

    private fun destroySpeechRecognizerInternal() {
        speechRecognizer?.let { sr ->
            runCatching { sr.destroy() }
        }
        speechRecognizer = null
    }

    fun release() {
        stopSpeaking()
        stopAudioPlayback()
        stopAudioRecording(deleteFile = true)
        mainHandler.post {
            destroySpeechRecognizerInternal()
            runCatching { tts?.shutdown() }
            tts = null
        }
    }
}
