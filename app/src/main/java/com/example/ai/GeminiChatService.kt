package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.example.data.model.AttachmentKind
import com.example.data.model.PendingAttachment
import com.example.data.model.UiChatMessage
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import kotlin.math.max

private const val TAG = "GeminiChatService"
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val MAX_IMAGE_DIM_PX = 1600

private const val SYSTEM_PROMPT =
    "Tu es Lumen, un assistant lumineux, curieux et bienveillant. " +
        "Tes réponses sont claires, structurées et concises."

private const val LANG_RULE =
    "\n\nRègle de langue : réponds toujours dans la langue et le dialecte du DERNIER message de l'utilisateur " +
        "(français, arabe, darija, anglais, espagnol…), même si la langue change en cours de conversation. " +
        "Si le message est en darija écrit en alphabet arabe, réponds en darija en alphabet arabe ; " +
        "s'il est en darija écrit en lettres latines, réponds de la même façon. " +
        "Les messages vocaux arrivent sous forme de transcription automatique : tolère les petites erreurs de reconnaissance et déduis le sens."

private const val CALL_ADDON =
    "\n\nTu es actuellement en APPEL VOCAL : l'utilisateur te parle à voix haute et ta réponse sera lue par une synthèse vocale. " +
        "Réponds en 1 à 3 phrases courtes et naturelles, comme dans une vraie conversation. " +
        "N'utilise ni markdown, ni listes, ni émojis, ni symboles."

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class GeminiChatService(private val appContext: Context) {

    private fun buildModel(
        modelName: String,
        level: ThinkingLevel,
        inCall: Boolean,
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        generationConfig = generationConfig {
            maxOutputTokens = if (inCall) 500 else 2048
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        },
        systemInstruction = content {
            text(SYSTEM_PROMPT + LANG_RULE + if (inCall) CALL_ADDON else "")
        },
    )

    private val primaryChatModel by lazy {
        buildModel(PRIMARY_MODEL, ThinkingLevel.LOW, inCall = false)
    }
    private val fallbackChatModel by lazy {
        buildModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL, inCall = false)
    }

    private val primaryCallModel by lazy {
        buildModel(PRIMARY_MODEL, ThinkingLevel.LOW, inCall = true)
    }
    private val fallbackCallModel by lazy {
        buildModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL, inCall = true)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T,
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun streamReply(
        historyMessages: List<UiChatMessage>,
        userText: String,
        attachments: List<PendingAttachment>,
        inCall: Boolean,
        onDelta: (delta: String, full: String) -> Unit,
    ): String {
        val chatHistory = buildHistoryContent(historyMessages)
        val userContent = buildUserContent(userText, attachments)
        val primary = if (inCall) primaryCallModel else primaryChatModel
        val fallback = if (inCall) fallbackCallModel else fallbackChatModel

        return runWithFallback(primary, fallback) { model ->
            val chat = model.startChat(history = chatHistory)
            val accumulated = StringBuilder()
            chat.sendMessageStream(userContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onDelta(delta, accumulated.toString())
                }
            }
            accumulated.toString()
        }
    }

    private fun buildHistoryContent(messages: List<UiChatMessage>): List<Content> =
        messages
            .filter { !it.hasError && !it.isStreaming && it.text.isNotBlank() }
            .takeLast(30)
            .map { msg ->
                val role = if (msg.role == "model") "model" else "user"
                val attachmentPrefix = if (msg.attachments.isNotEmpty()) {
                    val names = msg.attachments.joinToString(", ") { it.name }
                    "[Pièces jointes : $names]\n"
                } else {
                    ""
                }
                content(role) {
                    text(attachmentPrefix + msg.text)
                }
            }

    private suspend fun buildUserContent(
        userText: String,
        attachments: List<PendingAttachment>,
    ): Content = withContext(Dispatchers.IO) {
        val resolvedParts = attachments.mapNotNull { attachment ->
            resolveAttachmentPart(attachment)
        }
        content("user") {
            resolvedParts.forEach { part ->
                when (part) {
                    is ResolvedPart.ImageBitmap -> image(part.bitmap)
                    is ResolvedPart.PdfBytes -> inlineData(part.bytes, "application/pdf")
                    is ResolvedPart.TextSnippet -> text(part.formattedText)
                }
            }
            val promptText = userText.ifBlank { "Analyse ce que je viens de t'envoyer." }
            text(promptText)
        }
    }

    private sealed interface ResolvedPart {
        data class ImageBitmap(val bitmap: Bitmap) : ResolvedPart
        data class PdfBytes(val bytes: ByteArray) : ResolvedPart
        data class TextSnippet(val formattedText: String) : ResolvedPart
    }

    private fun resolveAttachmentPart(attachment: PendingAttachment): ResolvedPart? {
        return try {
            when (attachment.kind) {
                AttachmentKind.IMAGE -> {
                    val bmp = decodeScaledBitmap(attachment.uri) ?: return null
                    ResolvedPart.ImageBitmap(bmp)
                }
                AttachmentKind.PDF -> {
                    val bytes = readBytes(attachment.uri, maxBytes = 20L * 1024 * 1024) ?: return null
                    ResolvedPart.PdfBytes(bytes)
                }
                AttachmentKind.TEXT -> {
                    val bytes = readBytes(attachment.uri, maxBytes = 1024L * 1024) ?: return null
                    val contentText = bytes.toString(Charsets.UTF_8)
                    ResolvedPart.TextSnippet("Fichier « ${attachment.name} » :\n\n$contentText")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read attachment ${attachment.name}", e)
            null
        }
    }

    private fun readBytes(uri: Uri, maxBytes: Long): ByteArray? {
        val resolver = appContext.contentResolver
        return resolver.openInputStream(uri)?.use { stream ->
            val bytes = stream.readBytes()
            if (bytes.size > maxBytes) null else bytes
        }
    }

    private fun decodeScaledBitmap(uri: Uri): Bitmap? {
        val resolver = appContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > MAX_IMAGE_DIM_PX) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return resolver.openInputStream(uri)?.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, opts)
        }
    }
}
