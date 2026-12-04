package com.example.data.model

import android.net.Uri
import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class ConversationEntity(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val lastMessagePreview: String = "",
    val messageCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ChatMessageEntity(
    @DocumentId val id: String = "",
    val userId: String = "",
    val conversationId: String = "",
    val role: String = "user",
    val text: String = "",
    val attachmentNames: List<String> = emptyList(),
    val attachmentKinds: List<String> = emptyList(),
    val voiceDurationSec: Long? = null,
    val hasError: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

enum class AttachmentKind(val wireValue: String) {
    IMAGE("image"),
    PDF("pdf"),
    TEXT("text");

    companion object {
        fun fromWire(raw: String): AttachmentKind =
            entries.firstOrNull { it.wireValue == raw } ?: TEXT
    }
}

data class PendingAttachment(
    val id: String,
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val kind: AttachmentKind,
    val sizeBytes: Long,
)

data class AttachmentSummary(
    val name: String,
    val kind: AttachmentKind,
    val localUri: Uri? = null,
)

data class UiChatMessage(
    val id: String,
    val role: String,
    val text: String,
    val attachments: List<AttachmentSummary> = emptyList(),
    val voiceDurationSec: Int? = null,
    val localAudioPath: String? = null,
    val hasError: Boolean = false,
    val isStreaming: Boolean = false,
)
