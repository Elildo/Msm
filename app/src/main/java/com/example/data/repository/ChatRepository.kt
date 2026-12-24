package com.example.data.repository

import android.content.Context
import android.util.Base64
import com.example.R
import com.example.data.OperationType
import com.example.data.handleFirestoreError
import com.example.data.model.ChatMessage
import com.example.data.model.ChatRoom
import com.example.data.model.UserProfile
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class ChatRepository(private val db: FirebaseFirestore) {

    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private val auth = Firebase.auth

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("Usuário deve estar autenticado para acessar o Firestore.")
    }

    fun observeUser(userId: String): Flow<UserProfile?> {
        val docRef = db.collection("users").document(userId)
        return docRef.snapshots()
            .map { it.toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
            .catch { e ->
                if (e is CancellationException) throw e
                handleFirestoreError(e, OperationType.GET, docRef.path)
                throw e
            }
    }

    suspend fun saveUserProfile(profile: UserProfile): Result<Unit> {
        val uid = try {
            requireUserId()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        val docRef = db.collection("users").document(uid)
        return try {
            val snapshot = docRef.get().await()
            if (snapshot.exists()) {
                val safeDisplayName = profile.displayName.trim().ifBlank { "Usuário" }.take(80)
                val safeStatus = profile.statusText.trim().take(140)
                val existingStatus = snapshot.getString("statusText")
                val existingName = snapshot.getString("displayName")
                if (existingName != safeDisplayName || existingStatus != safeStatus) {
                    docRef.update(
                        mapOf(
                            "displayName" to safeDisplayName,
                            "statusText" to safeStatus,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            } else {
                val fullProfile = profile.copy(
                    userId = uid,
                    displayName = profile.displayName.trim().ifBlank { "Usuário" }.take(80),
                    statusText = profile.statusText.trim().ifBlank { "Disponível" }.take(140)
                )
                docRef.set(fullProfile.toCreationMap()).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docRef.path)
            Result.failure(e)
        }
    }

    fun observeAllUsers(): Flow<List<UserProfile>> {
        val colRef = db.collection("users")
        return colRef.snapshots()
            .map { snapshot ->
                snapshot.documents.mapNotNull {
                    it.toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }.sortedBy { it.displayName.lowercase() }
            }
            .catch { e ->
                if (e is CancellationException) throw e
                handleFirestoreError(e, OperationType.LIST, colRef.path)
                throw e
            }
    }

    fun observeUserChats(userId: String): Flow<List<ChatRoom>> {
        val colRef = db.collection("chats")
        return colRef
            .whereArrayContains("participantIds", userId)
            .snapshots()
            .map { snapshot ->
                snapshot.documents.mapNotNull {
                    it.toObject(ChatRoom::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }.sortedByDescending {
                    it.lastMessageTimestamp ?: it.updatedAt ?: it.createdAt ?: Timestamp(0, 0)
                }
            }
            .catch { e ->
                if (e is CancellationException) throw e
                handleFirestoreError(e, OperationType.LIST, colRef.path)
                throw e
            }
    }

    suspend fun createOrGetChatRoom(
        myUserId: String,
        myDisplayName: String,
        peerUserId: String,
        peerDisplayName: String
    ): Result<String> {
        if (myUserId == peerUserId) {
            return Result.failure(IllegalArgumentException("Não é possível criar conversa consigo mesmo."))
        }
        val sortedUids = listOf(myUserId, peerUserId).sorted()
        val chatId = "chat_${sortedUids[0]}_${sortedUids[1]}"
        val docRef = db.collection("chats").document(chatId)

        return try {
            val querySnapshot = db.collection("chats")
                .whereArrayContains("participantIds", myUserId)
                .get()
                .await()
            val found = querySnapshot.documents.firstOrNull { it.id == chatId }
            if (found == null) {
                val newChat = ChatRoom(
                    chatId = chatId,
                    participantIds = listOf(sortedUids[0], sortedUids[1]),
                    participantNames = mapOf(
                        myUserId to myDisplayName.ifBlank { "Usuário" },
                        peerUserId to peerDisplayName.ifBlank { "Contato" }
                    ),
                    lastMessageSnippet = "Conversa iniciada",
                    typingUserIds = emptyList()
                )
                docRef.set(newChat.toCreationMap()).await()
            }
            Result.success(chatId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docRef.path)
            Result.failure(e)
        }
    }

    fun observeChat(chatId: String): Flow<ChatRoom?> {
        val docRef = db.collection("chats").document(chatId)
        return docRef.snapshots()
            .map { it.toObject(ChatRoom::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) }
            .catch { e ->
                if (e is CancellationException) throw e
                handleFirestoreError(e, OperationType.GET, docRef.path)
                emit(null)
            }
    }

    suspend fun getChat(chatId: String): ChatRoom? {
        val docRef = db.collection("chats").document(chatId)
        return try {
            docRef.get().await()
                .toObject(ChatRoom::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, docRef.path)
            null
        }
    }

    suspend fun getUserProfile(userId: String): UserProfile? {
        val docRef = db.collection("users").document(userId)
        return try {
            docRef.get().await()
                .toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, docRef.path)
            null
        }
    }

    suspend fun setTypingStatus(chatId: String, userId: String, isTyping: Boolean) {
        val chatDocRef = db.collection("chats").document(chatId)
        try {
            val updateOp = if (isTyping) {
                mapOf(
                    "typingUserIds" to FieldValue.arrayUnion(userId),
                    "typingTimestamp" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            } else {
                mapOf(
                    "typingUserIds" to FieldValue.arrayRemove(userId),
                    "typingTimestamp" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            }
            chatDocRef.update(updateOp).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, chatDocRef.path)
        }
    }

    fun observeMessages(chatId: String, currentUserId: String): Flow<List<ChatMessage>> {
        val colRef = db.collection("chats").document(chatId).collection("messages")
        return colRef
            .whereArrayContains("participantIds", currentUserId)
            .snapshots()
            .map { snapshot ->
                snapshot.documents.mapNotNull { doc ->
                    doc.toObject(ChatMessage::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }.sortedBy { it.createdAt ?: Timestamp(0, 0) }
            }
            .catch { e ->
                if (e is CancellationException) throw e
                handleFirestoreError(e, OperationType.LIST, colRef.path)
                throw e
            }
    }

    suspend fun sendTextMessage(
        chatId: String,
        senderId: String,
        recipientId: String,
        text: String,
        replyToText: String = ""
    ): Result<Unit> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Result.success(Unit)
        val safeText = trimmed.take(4000)

        val chatDocRef = db.collection("chats").document(chatId)
        val msgDocRef = chatDocRef.collection("messages").document()
        val sortedUids = listOf(senderId, recipientId).sorted()

        val payload = mutableMapOf<String, Any>(
            "chatId" to chatId,
            "senderId" to senderId,
            "recipientId" to recipientId,
            "participantIds" to listOf(sortedUids[0], sortedUids[1]),
            "text" to safeText,
            "readByRecipient" to false,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        if (replyToText.isNotBlank()) {
            payload["replyToText"] = replyToText.trim().take(300)
        }

        val snippet = safeText.replace('\n', ' ').take(120)

        return try {
            val batch = db.batch()
            batch.set(msgDocRef, payload)
            batch.update(
                chatDocRef,
                mapOf(
                    "lastMessageSnippet" to snippet,
                    "lastSenderId" to senderId,
                    "lastMessageTimestamp" to FieldValue.serverTimestamp(),
                    "typingUserIds" to FieldValue.arrayRemove(senderId),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, msgDocRef.path)
            Result.failure(e)
        }
    }

    suspend fun sendFileMessage(
        chatId: String,
        senderId: String,
        recipientId: String,
        fileBytes: ByteArray,
        fileName: String,
        fileType: String,
        caption: String = ""
    ): Result<Unit> {
        if (fileBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Arquivo vazio."))
        }
        val chatDocRef = db.collection("chats").document(chatId)
        val msgDocRef = chatDocRef.collection("messages").document()
        val sortedUids = listOf(senderId, recipientId).sorted()

        val encoded = Base64.encodeToString(fileBytes, Base64.NO_WRAP)
        val chunkSize = 500_000
        val isChunked = encoded.length > chunkSize
        val chunks: List<String> = if (isChunked) {
            val list = ArrayList<String>((encoded.length + chunkSize - 1) / chunkSize)
            var start = 0
            while (start < encoded.length) {
                val end = (start + chunkSize).coerceAtMost(encoded.length)
                list.add(encoded.substring(start, end))
                start = end
            }
            list
        } else {
            emptyList()
        }
        val totalChunks = if (isChunked) chunks.size else 1
        val storedData = if (isChunked) "[CHUNKED]" else encoded

        val safeName = fileName.ifBlank { "arquivo" }.take(200)
        val safeType = fileType.ifBlank { "document" }.take(50)

        val payload = mutableMapOf<String, Any>(
            "chatId" to chatId,
            "senderId" to senderId,
            "recipientId" to recipientId,
            "participantIds" to listOf(sortedUids[0], sortedUids[1]),
            "text" to caption.trim().take(4000),
            "fileType" to safeType,
            "fileName" to safeName,
            "fileSizeBytes" to fileBytes.size.toLong(),
            "fileDataBase64" to storedData,
            "readByRecipient" to false,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        if (totalChunks > 1) payload["totalChunks"] = totalChunks

        val labelPrefix = when (safeType) {
            "image" -> "Foto"
            "audio" -> "Áudio"
            "video" -> "Vídeo"
            else -> "Arquivo"
        }
        val snippet = "$labelPrefix: $safeName".take(150)

        return try {
            val batch = db.batch()
            batch.set(msgDocRef, payload)
            if (isChunked) {
                for (index in chunks.indices) {
                    val chunkDocRef = msgDocRef.collection("chunks").document("chunk_$index")
                    batch.set(
                        chunkDocRef,
                        mapOf(
                            "participantIds" to listOf(sortedUids[0], sortedUids[1]),
                            "chunkIndex" to index,
                            "totalChunks" to totalChunks,
                            "dataChunk" to chunks[index],
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
            }
            batch.update(
                chatDocRef,
                mapOf(
                    "lastMessageSnippet" to snippet,
                    "lastSenderId" to senderId,
                    "lastMessageTimestamp" to FieldValue.serverTimestamp(),
                    "typingUserIds" to FieldValue.arrayRemove(senderId),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, msgDocRef.path)
            Result.failure(e)
        }
    }

    suspend fun downloadFileBytes(message: ChatMessage): Result<ByteArray> {
        return try {
            val fullBase64 = if (message.totalChunks > 1 || message.fileDataBase64 == "[CHUNKED]") {
                val uid = requireUserId()
                val chunksCol = db.collection("chats")
                    .document(message.chatId)
                    .collection("messages")
                    .document(message.id)
                    .collection("chunks")
                val snapshot = chunksCol
                    .whereArrayContains("participantIds", uid)
                    .get()
                    .await()
                snapshot.documents
                    .sortedBy { it.getLong("chunkIndex") ?: 0L }
                    .mapNotNull { it.getString("dataChunk") }
                    .joinToString("")
            } else {
                message.fileDataBase64
            }

            if (fullBase64.isBlank()) {
                return Result.failure(IllegalStateException("Conteúdo do arquivo indisponível."))
            }
            val bytes = Base64.decode(fullBase64, Base64.DEFAULT)
            Result.success(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "chats/${message.chatId}/messages/${message.id}")
            Result.failure(e)
        }
    }

    suspend fun setMessageReaction(chatId: String, messageId: String, emoji: String): Result<Unit> {
        val docRef = db.collection("chats").document(chatId).collection("messages").document(messageId)
        return try {
            docRef.update(
                mapOf(
                    "reactionEmoji" to emoji.take(16),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun markMessageAsRead(chatId: String, messageId: String) {
        val docRef = db.collection("chats").document(chatId).collection("messages").document(messageId)
        try {
            docRef.update(
                mapOf(
                    "readByRecipient" to true,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
        }
    }

    suspend fun deleteMessage(message: ChatMessage): Result<Unit> {
        val uid = try {
            requireUserId()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        if (message.senderId != uid) {
            return Result.failure(SecurityException("Você só pode apagar suas próprias mensagens."))
        }
        val msgDocRef = db.collection("chats")
            .document(message.chatId)
            .collection("messages")
            .document(message.id)

        return try {
            if (message.totalChunks > 1 || message.fileDataBase64 == "[CHUNKED]") {
                val chunksSnapshot = msgDocRef.collection("chunks")
                    .whereArrayContains("participantIds", uid)
                    .get()
                    .await()
                val batch = db.batch()
                for (chunkDoc in chunksSnapshot.documents) {
                    batch.delete(chunkDoc.reference)
                }
                batch.delete(msgDocRef)
                batch.commit().await()
            } else {
                msgDocRef.delete().await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, msgDocRef.path)
            Result.failure(e)
        }
    }
}
