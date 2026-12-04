package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.AttachmentKind
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ConversationEntity
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class ChatRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("L'utilisateur doit être connecté avec Google.")

    fun observeConversations(userId: String): Flow<List<ConversationEntity>> =
        db.collection("users")
            .document(userId)
            .collection("conversations")
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(
                    ConversationEntity::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                )
            }

    fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessageEntity>> =
        db.collection("users")
            .document(userId)
            .collection("conversations")
            .document(conversationId)
            .collection("messages")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(
                    ChatMessageEntity::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                )
            }

    suspend fun createConversationWithFirstMessage(
        userId: String,
        titleSeed: String,
        role: String,
        text: String,
        attachmentNames: List<String>,
        attachmentKinds: List<AttachmentKind>,
        voiceDurationSec: Int? = null,
        hasError: Boolean = false,
    ): Result<Pair<String, String>> {
        val convRef = db.collection("users")
            .document(userId)
            .collection("conversations")
            .document()
        val msgRef = convRef.collection("messages").document()
        val docPath = convRef.path
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }

            val cleanTitle = titleSeed.trim()
                .replace(Regex("\\s+"), " ")
                .ifBlank { "Nouvelle conversation" }
                .take(120)
            val cleanText = text.take(50_000)
            val preview = cleanText.trim()
                .replace(Regex("\\s+"), " ")
                .ifBlank { attachmentNames.firstOrNull() ?: "Pièce jointe" }
                .take(240)
            val boundedNames = attachmentNames.take(8).map { it.take(160) }
            val boundedKinds = attachmentKinds.take(8).map { it.wireValue }

            val convPayload = mapOf(
                "userId" to uid,
                "title" to cleanTitle,
                "lastMessagePreview" to preview,
                "messageCount" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            val msgPayload = buildMap<String, Any> {
                put("userId", uid)
                put("conversationId", convRef.id)
                put("role", if (role == "model") "model" else "user")
                put("text", cleanText)
                put("attachmentNames", boundedNames)
                put("attachmentKinds", boundedKinds)
                if (voiceDurationSec != null) {
                    put("voiceDurationSec", voiceDurationSec.coerceIn(0, 7200).toLong())
                }
                put("hasError", hasError)
                put("createdAt", FieldValue.serverTimestamp())
            }

            val batch = db.batch()
            batch.set(convRef, convPayload)
            batch.set(msgRef, msgPayload)
            batch.commit().await()
            Result.success(convRef.id to msgRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun appendMessage(
        userId: String,
        conversationId: String,
        role: String,
        text: String,
        attachmentNames: List<String> = emptyList(),
        attachmentKinds: List<AttachmentKind> = emptyList(),
        voiceDurationSec: Int? = null,
        hasError: Boolean = false,
    ): Result<String> {
        val convRef = db.collection("users")
            .document(userId)
            .collection("conversations")
            .document(conversationId)
        val msgRef = convRef.collection("messages").document()
        val docPath = msgRef.path
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(conversationId.isNotBlank()) { "Identifiant de conversation invalide." }

            val cleanText = text.take(50_000)
            val preview = cleanText.trim()
                .replace(Regex("\\s+"), " ")
                .ifBlank { attachmentNames.firstOrNull() ?: "Message" }
                .take(240)
            val boundedNames = attachmentNames.take(8).map { it.take(160) }
            val boundedKinds = attachmentKinds.take(8).map { it.wireValue }

            val msgPayload = buildMap<String, Any> {
                put("userId", uid)
                put("conversationId", conversationId)
                put("role", if (role == "model") "model" else "user")
                put("text", cleanText)
                put("attachmentNames", boundedNames)
                put("attachmentKinds", boundedKinds)
                if (voiceDurationSec != null) {
                    put("voiceDurationSec", voiceDurationSec.coerceIn(0, 7200).toLong())
                }
                put("hasError", hasError)
                put("createdAt", FieldValue.serverTimestamp())
            }

            val convUpdate = mapOf(
                "lastMessagePreview" to preview,
                "messageCount" to FieldValue.increment(1L),
                "updatedAt" to FieldValue.serverTimestamp(),
            )

            val batch = db.batch()
            batch.set(msgRef, msgPayload)
            batch.update(convRef, convUpdate)
            batch.commit().await()
            Result.success(msgRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteConversation(userId: String, conversationId: String): Result<Unit> {
        val convRef = db.collection("users")
            .document(userId)
            .collection("conversations")
            .document(conversationId)
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(conversationId.isNotBlank()) { "Identifiant de conversation invalide." }

            val messagesSnap = convRef.collection("messages").get().await()
            val docs = messagesSnap.documents
            docs.chunked(400).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach { batch.delete(it.reference) }
                batch.commit().await()
            }
            convRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, convRef.path)
            Result.failure(e)
        }
    }
}
