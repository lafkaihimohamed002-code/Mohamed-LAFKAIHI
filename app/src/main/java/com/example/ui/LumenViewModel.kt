package com.example.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiChatService
import com.example.data.model.AttachmentKind
import com.example.data.model.AttachmentSummary
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ConversationEntity
import com.example.data.model.PendingAttachment
import com.example.data.model.UiChatMessage
import com.example.data.repository.ChatRepository
import com.example.voice.LanguageDetector
import com.example.voice.VoiceEngine
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

private const val TAG = "LumenViewModel"
private const val MAX_ATTACHMENTS = 8
private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
private const val MAX_PDF_BYTES = 20L * 1024 * 1024
private const val MAX_TEXT_BYTES = 1L * 1024 * 1024

private val TEXT_EXTENSIONS = setOf(
    "txt", "md", "csv", "tsv", "json", "js", "ts", "jsx", "tsx", "py", "html", "htm",
    "css", "xml", "yml", "yaml", "log", "sql", "java", "kt", "kts", "c", "h", "cpp",
    "cs", "go", "rs", "php", "rb", "sh", "ini", "toml", "tex"
)
private val IMAGE_MIME_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

sealed interface ConversationsUiState {
    data object Loading : ConversationsUiState
    data class Success(val conversations: List<ConversationEntity>) : ConversationsUiState
    data class Error(val message: String) : ConversationsUiState
}

data class VoiceRecordingState(
    val isRecording: Boolean = false,
    val elapsedSec: Int = 0,
    val transcriptPreview: String = "",
)

enum class CallPhase {
    LISTENING,
    THINKING,
    SPEAKING,
    MUTED,
}

data class CallUiState(
    val isActive: Boolean = false,
    val phase: CallPhase = CallPhase.LISTENING,
    val isMuted: Boolean = false,
    val elapsedSec: Int = 0,
    val liveText: String = "",
)

@OptIn(ExperimentalCoroutinesApi::class)
class LumenViewModel(
    private val userId: String,
    private val appContext: Context,
    private val repository: ChatRepository,
    private val geminiService: GeminiChatService,
    private val languageDetector: LanguageDetector,
    private val voiceEngine: VoiceEngine,
) : ViewModel() {

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    private val _pendingAttachments = MutableStateFlow<List<PendingAttachment>>(emptyList())
    val pendingAttachments: StateFlow<List<PendingAttachment>> = _pendingAttachments.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    private val _playingAudioPath = MutableStateFlow<String?>(null)
    val playingAudioPath: StateFlow<String?> = _playingAudioPath.asStateFlow()

    private val _voiceRecordingState = MutableStateFlow(VoiceRecordingState())
    val voiceRecordingState: StateFlow<VoiceRecordingState> = _voiceRecordingState.asStateFlow()

    private val _callState = MutableStateFlow(CallUiState())
    val callState: StateFlow<CallUiState> = _callState.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    // In-memory transient streaming message + local voice paths & image URIs for current session
    private val _streamingMessages = MutableStateFlow<List<UiChatMessage>>(emptyList())
    private val localVoicePathsByTextKey = mutableMapOf<String, String>()
    private val localImageUrisByMsgKey = mutableMapOf<String, List<Uri?>>()

    private var activeAiJob: Job? = null
    private var voiceTimerJob: Job? = null
    private var callTimerJob: Job? = null

    private var voiceAccumulatedText = StringBuilder()
    private var voiceCurrentPartial = ""
    private var voiceMinConfidence = 1f
    private var voiceStartTimeMs = 0L
    private var voiceFinishing = false

    private var callTurnId = 0
    private var callStreamDone = true
    private var callStartTimeMs = 0L

    val conversationsState: StateFlow<ConversationsUiState> =
        repository.observeConversations(userId)
            .map<List<ConversationEntity>, ConversationsUiState> { ConversationsUiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val root = firestoreError ?: error
                Log.w(TAG, "Error observing conversations", root)
                emit(ConversationsUiState.Error(root.localizedMessage ?: "Impossible de charger vos conversations."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = ConversationsUiState.Loading,
            )

    private val persistedMessagesFlow: StateFlow<List<UiChatMessage>> =
        _activeConversationId
            .flatMapLatest { convId ->
                if (convId.isNullOrBlank()) {
                    flowOf(emptyList())
                } else {
                    repository.observeMessages(userId, convId)
                        .map { entities -> entities.map { mapEntityToUi(it) } }
                        .catch { error ->
                            val firestoreError = generateSequence(error) { it.cause }
                                .filterIsInstance<FirebaseFirestoreException>()
                                .firstOrNull()
                            if (firestoreError == null && error is CancellationException) throw error
                            Log.w(TAG, "Error observing messages for $convId", firestoreError ?: error)
                            emit(emptyList())
                        }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = emptyList(),
            )

    val messages: StateFlow<List<UiChatMessage>> = combine(
        persistedMessagesFlow,
        _streamingMessages,
    ) { persisted, streaming ->
        if (streaming.isEmpty()) persisted else persisted + streaming
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = emptyList(),
    )

    init {
        viewModelScope.launch {
            languageDetector.loadSavedLang()
        }
    }

    private fun mapEntityToUi(entity: ChatMessageEntity): UiChatMessage {
        val localUris = localImageUrisByMsgKey[entity.id].orEmpty()
        val attachments = entity.attachmentNames.mapIndexed { idx, name ->
            val kindRaw = entity.attachmentKinds.getOrNull(idx) ?: "text"
            val kind = AttachmentKind.fromWire(kindRaw)
            val uri = localUris.getOrNull(idx)
            AttachmentSummary(name = name, kind = kind, localUri = uri)
        }
        val audioPath = if (entity.voiceDurationSec != null) {
            localVoicePathsByTextKey["${entity.conversationId}_${entity.text}"]
        } else null

        return UiChatMessage(
            id = entity.id,
            role = entity.role,
            text = entity.text,
            attachments = attachments,
            voiceDurationSec = entity.voiceDurationSec?.toInt(),
            localAudioPath = audioPath,
            hasError = entity.hasError,
            isStreaming = false,
        )
    }

    fun selectConversation(conversationId: String) {
        if (_isBusy.value || _voiceRecordingState.value.isRecording || _callState.value.isActive) {
            emitToast("Terminez l'échange en cours avant de changer de conversation.")
            return
        }
        stopReadAloud()
        voiceEngine.stopAudioPlayback()
        _activeConversationId.value = conversationId
        _streamingMessages.value = emptyList()
    }

    fun startNewConversation() {
        if (_isBusy.value || _voiceRecordingState.value.isRecording || _callState.value.isActive) {
            activeAiJob?.cancel()
            _isBusy.value = false
        }
        stopReadAloud()
        voiceEngine.stopAudioPlayback()
        _activeConversationId.value = null
        _streamingMessages.value = emptyList()
        _pendingAttachments.value = emptyList()
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            val result = repository.deleteConversation(userId, conversationId)
            result.onFailure {
                emitToast("Impossible de supprimer la conversation.")
            }
            if (_activeConversationId.value == conversationId && result.isSuccess) {
                _activeConversationId.value = null
                _streamingMessages.value = emptyList()
            }
        }
    }

    fun addAttachmentsFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val current = _pendingAttachments.value.toMutableList()
        for (uri in uris) {
            if (current.size >= MAX_ATTACHMENTS) {
                emitToast("Maximum 8 fichiers par message.")
                break
            }
            val meta = inspectUri(uri)
            if (meta == null) {
                emitToast("Impossible de lire ce fichier.")
                continue
            }
            val (name, mime, size) = meta
            val ext = name.substringAfterLast('.', "").lowercase()
            val kind = when {
                mime in IMAGE_MIME_TYPES || mime.startsWith("image/") -> {
                    if (size > MAX_IMAGE_BYTES) {
                        emitToast("« $name » dépasse 5 Mo.")
                        continue
                    }
                    AttachmentKind.IMAGE
                }
                mime == "application/pdf" || ext == "pdf" -> {
                    if (size > MAX_PDF_BYTES) {
                        emitToast("« $name » dépasse 20 Mo.")
                        continue
                    }
                    AttachmentKind.PDF
                }
                mime.startsWith("text/") || ext in TEXT_EXTENSIONS -> {
                    if (size > MAX_TEXT_BYTES) {
                        emitToast("« $name » dépasse 1 Mo.")
                        continue
                    }
                    AttachmentKind.TEXT
                }
                else -> {
                    emitToast("« $name » : format non pris en charge (images, PDF, texte, code).")
                    continue
                }
            }
            current.add(
                PendingAttachment(
                    id = UUID.randomUUID().toString(),
                    uri = uri,
                    name = name,
                    mimeType = mime,
                    kind = kind,
                    sizeBytes = size,
                )
            )
        }
        _pendingAttachments.value = current
    }

    fun removePendingAttachment(id: String) {
        _pendingAttachments.update { list -> list.filterNot { it.id == id } }
    }

    private fun inspectUri(uri: Uri): Triple<String, String, Long>? {
        return try {
            val resolver = appContext.contentResolver
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            var name = "fichier"
            var size = 0L
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
            Triple(name, mime, size)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inspect URI $uri", e)
            null
        }
    }

    fun sendChatMessage(
        rawText: String,
        voiceDurationSec: Int? = null,
        localAudioPath: String? = null,
    ) {
        val text = rawText.trim()
        val attachments = _pendingAttachments.value
        if ((text.isEmpty() && attachments.isEmpty()) || _isBusy.value) return

        _pendingAttachments.value = emptyList()
        stopReadAloud()
        _isBusy.value = true

        val userDisplayText = text.ifBlank { "Analyse ce que je viens de t'envoyer." }

        activeAiJob = viewModelScope.launch {
            if (text.isNotEmpty()) {
                languageDetector.learnLang(text)
            }

            val historySnapshot = persistedMessagesFlow.value
            val attachmentSummaries = attachments.map {
                AttachmentSummary(name = it.name, kind = it.kind, localUri = it.uri)
            }

            // Show user bubble immediately if conversation not created yet or while streaming
            val tempUserId = "temp_user_${UUID.randomUUID()}"
            val tempBotId = "temp_bot_${UUID.randomUUID()}"

            val convId = ensureAndPersistUserMessage(
                text = userDisplayText,
                attachments = attachments,
                voiceDurationSec = voiceDurationSec,
                localAudioPath = localAudioPath,
                tempUserId = tempUserId,
                attachmentSummaries = attachmentSummaries,
            )

            // Add temporary streaming bot bubble
            val botPlaceholder = UiChatMessage(
                id = tempBotId,
                role = "model",
                text = "",
                isStreaming = true,
            )
            _streamingMessages.update { current ->
                // If convId persisted immediately, persistedMessagesFlow already shows the user message;
                // otherwise keep temp user bubble alongside temp bot bubble.
                if (convId != null) listOf(botPlaceholder)
                else listOf(
                    UiChatMessage(
                        id = tempUserId,
                        role = "user",
                        text = userDisplayText,
                        attachments = attachmentSummaries,
                        voiceDurationSec = voiceDurationSec,
                        localAudioPath = localAudioPath,
                    ),
                    botPlaceholder,
                )
            }

            try {
                val reply = geminiService.streamReply(
                    historyMessages = historySnapshot,
                    userText = userDisplayText,
                    attachments = attachments,
                    inCall = false,
                ) { _, full ->
                    _streamingMessages.update { list ->
                        list.map { msg ->
                            if (msg.id == tempBotId) msg.copy(text = full, isStreaming = true) else msg
                        }
                    }
                }

                val finalReply = reply.trim()
                if (finalReply.isBlank()) {
                    throw IllegalStateException("Lumen n'a renvoyé aucune réponse.")
                }

                // Persist model reply
                val targetConvId = convId ?: _activeConversationId.value
                if (targetConvId != null) {
                    repository.appendMessage(
                        userId = userId,
                        conversationId = targetConvId,
                        role = "model",
                        text = finalReply,
                    )
                    _streamingMessages.value = emptyList()
                } else {
                    _streamingMessages.update { list ->
                        list.map { msg ->
                            if (msg.id == tempBotId) msg.copy(text = finalReply, isStreaming = false)
                            else msg
                        }
                    }
                }

                if (voiceDurationSec != null) {
                    // Auto read aloud reply to a voice message
                    toggleReadAloud(messageId = tempBotId, text = finalReply)
                }
            } catch (e: CancellationException) {
                _streamingMessages.value = emptyList()
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Chat generation failed", e)
                val friendly = friendlyAiError(e)
                val targetConvId = convId ?: _activeConversationId.value
                if (targetConvId != null) {
                    repository.appendMessage(
                        userId = userId,
                        conversationId = targetConvId,
                        role = "model",
                        text = friendly,
                        hasError = true,
                    )
                    _streamingMessages.value = emptyList()
                } else {
                    _streamingMessages.update { list ->
                        list.map { msg ->
                            if (msg.id == tempBotId) {
                                msg.copy(text = friendly, hasError = true, isStreaming = false)
                            } else msg
                        }
                    }
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    private suspend fun ensureAndPersistUserMessage(
        text: String,
        attachments: List<PendingAttachment>,
        voiceDurationSec: Int?,
        localAudioPath: String?,
        tempUserId: String,
        attachmentSummaries: List<AttachmentSummary>,
    ): String? {
        val currentConvId = _activeConversationId.value
        val names = attachments.map { it.name }
        val kinds = attachments.map { it.kind }

        return if (currentConvId == null) {
            val res = repository.createConversationWithFirstMessage(
                userId = userId,
                titleSeed = text.ifBlank { names.firstOrNull() ?: "Nouvelle conversation" },
                role = "user",
                text = text,
                attachmentNames = names,
                attachmentKinds = kinds,
                voiceDurationSec = voiceDurationSec,
            )
            res.getOrNull()?.let { (newConvId, msgId) ->
                if (localAudioPath != null && voiceDurationSec != null) {
                    localVoicePathsByTextKey["${newConvId}_$text"] = localAudioPath
                }
                if (attachmentSummaries.isNotEmpty()) {
                    localImageUrisByMsgKey[msgId] = attachmentSummaries.map { it.localUri }
                }
                _activeConversationId.value = newConvId
                newConvId
            }
        } else {
            val res = repository.appendMessage(
                userId = userId,
                conversationId = currentConvId,
                role = "user",
                text = text,
                attachmentNames = names,
                attachmentKinds = kinds,
                voiceDurationSec = voiceDurationSec,
            )
            res.getOrNull()?.let { msgId ->
                if (localAudioPath != null && voiceDurationSec != null) {
                    localVoicePathsByTextKey["${currentConvId}_$text"] = localAudioPath
                }
                if (attachmentSummaries.isNotEmpty()) {
                    localImageUrisByMsgKey[msgId] = attachmentSummaries.map { it.localUri }
                }
                currentConvId
            }
        }
    }

    fun toggleReadAloud(messageId: String, text: String) {
        if (_speakingMessageId.value == messageId) {
            stopReadAloud()
        } else {
            _speakingMessageId.value = messageId
            voiceEngine.speakMessage(text) {
                if (_speakingMessageId.value == messageId) {
                    _speakingMessageId.value = null
                }
            }
        }
    }

    fun stopReadAloud() {
        _speakingMessageId.value = null
        voiceEngine.stopSpeaking()
    }

    fun toggleAudioPlayback(path: String) {
        voiceEngine.toggleAudioPlayback(path) { playing ->
            _playingAudioPath.value = playing
        }
    }

    // ---------------- Voice Message Recording ----------------

    fun startVoiceRecording() {
        if (!voiceEngine.isSpeechRecognitionAvailable()) {
            emitToast("La reconnaissance vocale n'est pas disponible sur cet appareil.")
            return
        }
        if (_isBusy.value) {
            emitToast("Attends la fin de la réponse en cours.")
            return
        }
        if (_callState.value.isActive) return

        stopReadAloud()
        voiceEngine.stopAudioPlayback()

        voiceAccumulatedText.clear()
        voiceCurrentPartial = ""
        voiceMinConfidence = 1f
        voiceFinishing = false
        voiceStartTimeMs = System.currentTimeMillis()

        _voiceRecordingState.value = VoiceRecordingState(
            isRecording = true,
            elapsedSec = 0,
            transcriptPreview = "",
        )

        voiceTimerJob?.cancel()
        voiceTimerJob = viewModelScope.launch {
            while (_voiceRecordingState.value.isRecording) {
                val sec = ((System.currentTimeMillis() - voiceStartTimeMs) / 1000L).toInt()
                _voiceRecordingState.update { it.copy(elapsedSec = sec) }
                delay(300L)
            }
        }

        voiceEngine.startAudioRecording()
        listenVoiceSegment()
    }

    private fun listenVoiceSegment() {
        if (!_voiceRecordingState.value.isRecording || voiceFinishing) return
        voiceEngine.startSpeechRecognition(
            langTag = languageDetector.voiceLang,
            onPartial = { partial ->
                voiceCurrentPartial = partial
                val combined = (voiceAccumulatedText.toString() + " " + partial).trim()
                _voiceRecordingState.update { it.copy(transcriptPreview = combined) }
            },
            onFinal = { finalText, conf ->
                if (finalText.isNotBlank()) {
                    voiceAccumulatedText.append(finalText).append(' ')
                    if (conf > 0f) voiceMinConfidence = minOf(voiceMinConfidence, conf)
                }
                voiceCurrentPartial = ""
                val combined = voiceAccumulatedText.toString().trim()
                _voiceRecordingState.update { it.copy(transcriptPreview = combined) }
                if (_voiceRecordingState.value.isRecording && !voiceFinishing) {
                    viewModelScope.launch {
                        delay(200L)
                        listenVoiceSegment()
                    }
                }
            },
            onError = { code ->
                if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    emitToast("Accès au micro refusé. Autorise le micro dans les paramètres.")
                    finishVoiceRecording(send = false)
                } else if (_voiceRecordingState.value.isRecording && !voiceFinishing) {
                    viewModelScope.launch {
                        delay(250L)
                        listenVoiceSegment()
                    }
                }
            },
        )
    }

    fun finishVoiceRecording(send: Boolean) {
        if (!_voiceRecordingState.value.isRecording || voiceFinishing) return
        voiceFinishing = true
        val durSec = maxOf(1, ((System.currentTimeMillis() - voiceStartTimeMs) / 1000L).toInt())

        viewModelScope.launch {
            voiceEngine.stopSpeechRecognition(cancel = !send)
            if (send) {
                delay(300L)
            }
            val audioPath = voiceEngine.stopAudioRecording(deleteFile = !send)
            val text = (voiceAccumulatedText.toString() + " " + voiceCurrentPartial).trim()
            val conf = voiceMinConfidence

            voiceTimerJob?.cancel()
            _voiceRecordingState.value = VoiceRecordingState()
            voiceFinishing = false

            if (!send) return@launch
            if (text.isBlank()) {
                emitToast("Je n'ai rien entendu. Réessaie en parlant un peu plus près du micro.")
                return@launch
            }
            if (!languageDetector.learnLang(text)) {
                languageDetector.noteConfidence(conf)
            }
            sendChatMessage(
                rawText = text,
                voiceDurationSec = durSec,
                localAudioPath = audioPath,
            )
        }
    }

    // ---------------- Live Voice Call Mode ----------------

    fun startCall() {
        if (!voiceEngine.isSpeechRecognitionAvailable()) {
            emitToast("La reconnaissance vocale n'est pas disponible sur cet appareil.")
            return
        }
        if (_isBusy.value) {
            emitToast("Attends la fin de la réponse en cours.")
            return
        }
        if (_voiceRecordingState.value.isRecording) {
            emitToast("Termine d'abord ton message vocal.")
            return
        }
        stopReadAloud()
        voiceEngine.stopAudioPlayback()

        val turn = ++callTurnId
        callStreamDone = true
        callStartTimeMs = System.currentTimeMillis()

        _callState.value = CallUiState(
            isActive = true,
            phase = CallPhase.LISTENING,
            isMuted = false,
            elapsedSec = 0,
            liveText = "",
        )

        callTimerJob?.cancel()
        callTimerJob = viewModelScope.launch {
            while (_callState.value.isActive) {
                val sec = ((System.currentTimeMillis() - callStartTimeMs) / 1000L).toInt()
                _callState.update { it.copy(elapsedSec = sec) }
                delay(500L)
            }
        }

        listenInCall(turn)
    }

    private fun listenInCall(turn: Int) {
        val state = _callState.value
        if (!state.isActive || turn != callTurnId) return
        if (state.isMuted) {
            _callState.update { it.copy(phase = CallPhase.MUTED) }
            return
        }

        _callState.update { it.copy(phase = CallPhase.LISTENING) }
        voiceEngine.startSpeechRecognition(
            langTag = languageDetector.voiceLang,
            onPartial = { partial ->
                if (_callState.value.isActive && turn == callTurnId && _callState.value.phase == CallPhase.LISTENING) {
                    _callState.update { it.copy(liveText = partial) }
                }
            },
            onFinal = { finalText, conf ->
                if (!_callState.value.isActive || turn != callTurnId || _callState.value.phase != CallPhase.LISTENING) {
                    return@startSpeechRecognition
                }
                val said = finalText.trim()
                if (said.isNotBlank()) {
                    viewModelScope.launch {
                        if (!languageDetector.learnLang(said)) {
                            languageDetector.noteConfidence(conf)
                        }
                        handleCallUtterance(said)
                    }
                } else {
                    viewModelScope.launch {
                        delay(200L)
                        listenInCall(turn)
                    }
                }
            },
            onError = { code ->
                if (!_callState.value.isActive || turn != callTurnId || _callState.value.phase != CallPhase.LISTENING) {
                    return@startSpeechRecognition
                }
                if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    emitToast("Accès au micro refusé. Autorise le micro dans les paramètres.")
                    endCall()
                } else {
                    viewModelScope.launch {
                        delay(250L)
                        listenInCall(turn)
                    }
                }
            },
        )
    }

    private fun handleCallUtterance(text: String) {
        val turn = ++callTurnId
        callStreamDone = false
        _callState.update {
            it.copy(
                phase = CallPhase.THINKING,
                liveText = "« $text »",
            )
        }

        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            val historySnapshot = persistedMessagesFlow.value
            val convId = ensureAndPersistUserMessage(
                text = text,
                attachments = emptyList(),
                voiceDurationSec = null,
                localAudioPath = null,
                tempUserId = "call_user_${UUID.randomUUID()}",
                attachmentSummaries = emptyList(),
            )

            val tempBotId = "call_bot_${UUID.randomUUID()}"
            _streamingMessages.value = listOf(
                UiChatMessage(id = tempBotId, role = "model", text = "", isStreaming = true)
            )

            val speechSessionId = voiceEngine.startCallSpeechSession {
                maybeResumeListeningAfterCallSpeech(turn)
            }

            var sentenceBuffer = ""
            var partialReply = ""
            var enqueuedAny = false

            try {
                val reply = geminiService.streamReply(
                    historyMessages = historySnapshot,
                    userText = text,
                    attachments = emptyList(),
                    inCall = true,
                ) { chunk, full ->
                    if (turn != callTurnId || !_callState.value.isActive) return@streamReply
                    partialReply = full
                    _streamingMessages.update { list ->
                        list.map { if (it.id == tempBotId) it.copy(text = full, isStreaming = true) else it }
                    }
                    sentenceBuffer += chunk
                    val (sentences, rest) = extractCompleteSentences(sentenceBuffer)
                    sentenceBuffer = rest
                    sentences.forEach { sentence ->
                        if (voiceEngine.enqueueCallSentence(speechSessionId, sentence)) {
                            enqueuedAny = true
                            _callState.update { it.copy(phase = CallPhase.SPEAKING) }
                        }
                    }
                }

                if (turn != callTurnId || !_callState.value.isActive) return@launch

                val finalReply = reply.trim()
                if (sentenceBuffer.isNotBlank()) {
                    if (voiceEngine.enqueueCallSentence(speechSessionId, sentenceBuffer)) {
                        enqueuedAny = true
                        _callState.update { it.copy(phase = CallPhase.SPEAKING) }
                    }
                }
                callStreamDone = true

                val targetConvId = convId ?: _activeConversationId.value
                if (targetConvId != null && finalReply.isNotBlank()) {
                    repository.appendMessage(
                        userId = userId,
                        conversationId = targetConvId,
                        role = "model",
                        text = finalReply,
                    )
                }
                _streamingMessages.value = emptyList()

                if (!enqueuedAny || voiceEngine.pendingUtterancesCount() == 0) {
                    maybeResumeListeningAfterCallSpeech(turn)
                }
            } catch (e: CancellationException) {
                val targetConvId = convId ?: _activeConversationId.value
                if (partialReply.isNotBlank() && targetConvId != null) {
                    viewModelScope.launch {
                        repository.appendMessage(
                            userId = userId,
                            conversationId = targetConvId,
                            role = "model",
                            text = partialReply.trim(),
                        )
                    }
                }
                _streamingMessages.value = emptyList()
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Call generation failed", e)
                val friendly = friendlyAiError(e)
                val targetConvId = convId ?: _activeConversationId.value
                if (targetConvId != null) {
                    repository.appendMessage(
                        userId = userId,
                        conversationId = targetConvId,
                        role = "model",
                        text = friendly,
                        hasError = true,
                    )
                }
                _streamingMessages.value = emptyList()
                emitToast(friendly)
                endCall()
            }
        }
    }

    private fun extractCompleteSentences(buffer: String): Pair<List<String>, String> {
        val out = mutableListOf<String>()
        var last = 0
        val regex = Regex("[.!?؟…]+[\"»)\\]]?\\s+|\\n+")
        regex.findAll(buffer).forEach { match ->
            val end = match.range.last + 1
            out.add(buffer.substring(last, end))
            last = end
        }
        return out to buffer.substring(last)
    }

    private fun maybeResumeListeningAfterCallSpeech(turn: Int) {
        if (_callState.value.isActive &&
            turn == callTurnId &&
            callStreamDone &&
            voiceEngine.pendingUtterancesCount() == 0
        ) {
            listenInCall(turn)
        }
    }

    fun interruptCall() {
        val state = _callState.value
        if (!state.isActive || (state.phase != CallPhase.SPEAKING && state.phase != CallPhase.THINKING)) {
            return
        }
        val nextTurn = ++callTurnId
        callStreamDone = true
        activeAiJob?.cancel()
        voiceEngine.stopSpeaking()
        _callState.update { it.copy(liveText = "") }
        listenInCall(nextTurn)
    }

    fun toggleCallMute() {
        val state = _callState.value
        if (!state.isActive) return
        val newMuted = !state.isMuted
        _callState.update { it.copy(isMuted = newMuted) }
        if (newMuted) {
            if (state.phase == CallPhase.LISTENING) {
                voiceEngine.stopSpeechRecognition(cancel = true)
            }
            if (state.phase != CallPhase.SPEAKING && state.phase != CallPhase.THINKING) {
                _callState.update { it.copy(phase = CallPhase.MUTED) }
            }
        } else if (_callState.value.phase == CallPhase.MUTED) {
            listenInCall(callTurnId)
        }
    }

    fun endCall() {
        callTurnId++
        callStreamDone = true
        callTimerJob?.cancel()
        activeAiJob?.cancel()
        voiceEngine.stopSpeechRecognition(cancel = true)
        voiceEngine.stopSpeaking()
        _streamingMessages.value = emptyList()
        _callState.value = CallUiState()
    }

    private fun emitToast(message: String) {
        _toastEvents.tryEmit(message)
    }

    private fun friendlyAiError(err: Exception): String {
        val msg = err.message.orEmpty()
        return when {
            err is TimeoutCancellationException ->
                "Lumen met plus de temps que prévu à répondre. Réessaie dans un instant."
            err is QuotaExceededException || "429" in msg ->
                "Trop de demandes (429). Attends quelques secondes et réessaie."
            err is ServerException && ("403" in msg || "app check" in msg.lowercase()) ->
                "Attestation App Check refusée (403). Vérifie la configuration Firebase."
            else -> err.localizedMessage ?: "Une erreur est survenue lors de la réponse."
        }
    }

    override fun onCleared() {
        super.onCleared()
        activeAiJob?.cancel()
        voiceTimerJob?.cancel()
        callTimerJob?.cancel()
        voiceEngine.release()
    }
}
