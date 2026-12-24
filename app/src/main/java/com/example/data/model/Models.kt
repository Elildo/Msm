package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val email: String = "",
    val statusText: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toCreationMap(): Map<String, Any> = mapOf(
        "userId" to userId,
        "displayName" to displayName.take(80),
        "email" to email.take(120),
        "statusText" to statusText.ifBlank { "Disponível" }.take(140),
        "createdAt" to FieldValue.serverTimestamp(),
        "updatedAt" to FieldValue.serverTimestamp()
    )

    fun toUpdateMap(): Map<String, Any> = mapOf(
        "displayName" to displayName.take(80),
        "statusText" to statusText.take(140),
        "updatedAt" to FieldValue.serverTimestamp()
    )
}

@Keep
@IgnoreExtraProperties
data class ChatRoom(
    @DocumentId val id: String = "",
    val chatId: String = "",
    val participantIds: List<String> = emptyList(),
    val participantNames: Map<String, String> = emptyMap(),
    val lastMessageSnippet: String = "",
    val lastSenderId: String = "",
    @ServerTimestamp val lastMessageTimestamp: Timestamp? = null,
    val typingUserIds: List<String> = emptyList(),
    @ServerTimestamp val typingTimestamp: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toCreationMap(): Map<String, Any> = mapOf(
        "chatId" to chatId,
        "participantIds" to participantIds,
        "participantNames" to participantNames,
        "lastMessageSnippet" to lastMessageSnippet.take(200),
        "typingUserIds" to typingUserIds,
        "createdAt" to FieldValue.serverTimestamp(),
        "updatedAt" to FieldValue.serverTimestamp()
    )
}

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val chatId: String = "",
    val senderId: String = "",
    val recipientId: String = "",
    val participantIds: List<String> = emptyList(),
    val text: String = "",
    val replyToText: String = "",
    val fileType: String = "",
    val fileName: String = "",
    val fileSizeBytes: Long = 0L,
    val fileDataBase64: String = "",
    val totalChunks: Int = 1,
    val reactionEmoji: String = "",
    val readByRecipient: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class FileChunk(
    @DocumentId val id: String = "",
    val participantIds: List<String> = emptyList(),
    val chunkIndex: Int = 0,
    val totalChunks: Int = 1,
    val dataChunk: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
)
