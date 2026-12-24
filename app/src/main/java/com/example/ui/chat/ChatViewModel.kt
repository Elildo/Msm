package com.example.ui.chat

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.ChatMessage
import com.example.data.model.ChatRoom
import com.example.data.model.UserProfile
import com.example.data.repository.ChatRepository
import com.example.ui.notification.NotificationHelper
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val repository: ChatRepository,
    val currentUserId: String,
    private val appContext: Context? = null
) : ViewModel() {

    private val _activeChatId = MutableStateFlow<String?>(null)
    val activeChatId: StateFlow<String?> = _activeChatId.asStateFlow()

    private val _activePeer = MutableStateFlow<UserProfile?>(null)
    val activePeer: StateFlow<UserProfile?> = _activePeer.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _isProcessingFile = MutableStateFlow(false)
    val isProcessingFile: StateFlow<Boolean> = _isProcessingFile.asStateFlow()

    private var lastTypingBroadcast: Boolean? = null
    private var profileSyncAttempted = false

    val myProfile: StateFlow<UserProfile?> = repository.observeUser(currentUserId)
        .catch { error ->
            if (isPureCancellation(error)) throw error
            Log.w("ChatVM", "Erro ao observar perfil", extractRootError(error))
            emit(null)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = null
        )

    val chatsState: StateFlow<UiState<List<ChatRoom>>> = repository.observeUserChats(currentUserId)
        .map<List<ChatRoom>, UiState<List<ChatRoom>>> { UiState.Success(it) }
        .catch { error ->
            if (isPureCancellation(error)) throw error
            val root = extractRootError(error)
            Log.w("ChatVM", "Erro ao observar conversas", root)
            emit(UiState.Error(root.message ?: "Não foi possível carregar suas conversas."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = UiState.Loading
        )

    val registeredUsers: StateFlow<List<UserProfile>> = repository.observeAllUsers()
        .map { all -> all.filter { it.userId != currentUserId } }
        .catch { error ->
            if (isPureCancellation(error)) throw error
            Log.w("ChatVM", "Erro ao listar contatos", extractRootError(error))
            emit(emptyList())
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptyList()
        )

    val activeChatRoom: StateFlow<ChatRoom?> = _activeChatId
        .flatMapLatest { chatId ->
            if (chatId == null) flowOf(null) else repository.observeChat(chatId)
        }
        .catch { error ->
            if (isPureCancellation(error)) throw error
            emit(null)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = null
        )

    val isPeerTyping: StateFlow<Boolean> = combine(activeChatRoom, _activePeer) { room, peer ->
        if (room != null && peer != null) {
            room.typingUserIds.contains(peer.userId)
        } else {
            false
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = false
    )

    val activeMessages: StateFlow<List<ChatMessage>> = _activeChatId
        .flatMapLatest { chatId ->
            if (chatId == null) {
                flowOf(emptyList())
            } else {
                repository.observeMessages(chatId, currentUserId)
                    .map { messages ->
                        messages.forEach { msg ->
                            if (msg.senderId != currentUserId && !msg.readByRecipient) {
                                viewModelScope.launch {
                                    repository.markMessageAsRead(msg.chatId, msg.id)
                                }
                            }
                        }
                        messages
                    }
            }
        }
        .catch { error ->
            if (isPureCancellation(error)) throw error
            Log.w("ChatVM", "Erro ao observar mensagens", extractRootError(error))
            emit(emptyList())
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptyList()
        )

    init {
        ensureUserProfileSynced()
        startIncomingNotificationMonitor()
    }

    private fun ensureUserProfileSynced() {
        if (profileSyncAttempted) return
        profileSyncAttempted = true
        val user = Firebase.auth.currentUser ?: return
        val displayName = user.displayName?.takeIf { it.isNotBlank() }
            ?: user.email?.substringBefore("@")?.takeIf { it.isNotBlank() }
            ?: "Usuário"
        val email = user.email.orEmpty()

        viewModelScope.launch {
            try {
                val existing = repository.getUserProfile(currentUserId)
                if (existing == null) {
                    val result = repository.saveUserProfile(
                        UserProfile(
                            userId = currentUserId,
                            displayName = displayName,
                            email = email,
                            statusText = "Disponível"
                        )
                    )
                    result.onFailure { e ->
                        if (isPureCancellation(e)) throw e
                        Log.w("ChatVM", "Não foi possível sincronizar o perfil", e)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatVM", "Falha inesperada ao sincronizar perfil", e)
            }
        }
    }

    private fun startIncomingNotificationMonitor() {
        viewModelScope.launch {
            var isInitialLoad = true
            val knownTimestamps = mutableMapOf<String, Long>()

            repository.observeUserChats(currentUserId)
                .catch { error ->
                    if (isPureCancellation(error)) throw error
                    Log.w("ChatVM", "Monitor de notificações pausado", extractRootError(error))
                }
                .collect { chatList ->
                    if (isInitialLoad) {
                        chatList.forEach { chat ->
                            chat.lastMessageTimestamp?.toDate()?.time?.let {
                                knownTimestamps[chat.chatId] = it
                            }
                        }
                        isInitialLoad = false
                        return@collect
                    }

                    chatList.forEach { chat ->
                        val prevTs = knownTimestamps[chat.chatId] ?: 0L
                        val currTs = chat.lastMessageTimestamp?.toDate()?.time ?: 0L
                        val fromPeer = chat.lastSenderId.isNotBlank() && chat.lastSenderId != currentUserId
                        if (currTs > prevTs && fromPeer && chat.lastMessageSnippet.isNotBlank()) {
                            knownTimestamps[chat.chatId] = currTs
                            if (_activeChatId.value != chat.chatId && appContext != null) {
                                val peerId = chat.participantIds.firstOrNull { it != currentUserId }
                                val peerName = if (peerId != null) {
                                    chat.participantNames[peerId] ?: "Nova mensagem"
                                } else {
                                    "Nova mensagem"
                                }
                                NotificationHelper.showNewMessageNotification(
                                    context = appContext,
                                    senderName = peerName,
                                    messagePreview = chat.lastMessageSnippet,
                                    chatId = chat.chatId
                                )
                            }
                        } else if (currTs > prevTs) {
                            knownTimestamps[chat.chatId] = currTs
                        }
                    }
                }
        }
    }

    fun updateProfile(displayName: String, statusText: String, onSaved: () -> Unit = {}) {
        val currentEmail = myProfile.value?.email ?: Firebase.auth.currentUser?.email.orEmpty()
        val safeName = displayName.trim()
        if (safeName.isEmpty()) {
            _statusMessage.value = "O nome não pode ficar vazio."
            return
        }
        viewModelScope.launch {
            try {
                val result = repository.saveUserProfile(
                    UserProfile(
                        userId = currentUserId,
                        displayName = safeName,
                        email = currentEmail,
                        statusText = statusText.trim().ifBlank { "Disponível" }
                    )
                )
                result.onSuccess {
                    _statusMessage.value = "Perfil atualizado!"
                    onSaved()
                }.onFailure { e ->
                    if (isPureCancellation(e)) throw e
                    Log.w("ChatVM", "Falha ao atualizar perfil", e)
                    _statusMessage.value = "Não foi possível salvar o perfil."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatVM", "Erro ao atualizar perfil", e)
                _statusMessage.value = "Erro ao salvar alterações."
            }
        }
    }

    fun openChat(chat: ChatRoom, peerProfile: UserProfile?) {
        val peerId = chat.participantIds.firstOrNull { it != currentUserId }
        val resolvedPeer = peerProfile ?: if (peerId != null) {
            UserProfile(
                userId = peerId,
                displayName = chat.participantNames[peerId] ?: "Contato"
            )
        } else {
            null
        }
        lastTypingBroadcast = null
        _activeChatId.value = chat.chatId
        _activePeer.value = resolvedPeer

        if (peerProfile == null && peerId != null) {
            viewModelScope.launch {
                try {
                    val fetched = repository.getUserProfile(peerId)
                    if (fetched != null && _activeChatId.value == chat.chatId) {
                        _activePeer.value = fetched
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    fun openChatById(chatId: String) {
        viewModelScope.launch {
            try {
                val chat = repository.getChat(chatId) ?: return@launch
                val peerId = chat.participantIds.firstOrNull { it != currentUserId }
                val peerProfile = if (peerId != null) repository.getUserProfile(peerId) else null
                openChat(chat, peerProfile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatVM", "Falha ao abrir conversa $chatId", e)
            }
        }
    }

    fun closeActiveChat() {
        val chatId = _activeChatId.value
        if (chatId != null && lastTypingBroadcast == true) {
            viewModelScope.launch {
                try {
                    repository.setTypingStatus(chatId, currentUserId, false)
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
        lastTypingBroadcast = null
        _activeChatId.value = null
        _activePeer.value = null
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    fun setTyping(isTyping: Boolean) {
        val chatId = _activeChatId.value ?: return
        if (lastTypingBroadcast == isTyping) return
        lastTypingBroadcast = isTyping
        viewModelScope.launch {
            try {
                repository.setTypingStatus(chatId, currentUserId, isTyping)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatVM", "Erro ao atualizar status de digitação", e)
            }
        }
    }

    fun startChatWithPeer(peer: UserProfile, onReady: () -> Unit) {
        viewModelScope.launch {
            try {
                val myName = myProfile.value?.displayName
                    ?: Firebase.auth.currentUser?.displayName
                    ?: "Eu"
                val result = repository.createOrGetChatRoom(
                    myUserId = currentUserId,
                    myDisplayName = myName,
                    peerUserId = peer.userId,
                    peerDisplayName = peer.displayName
                )
                result.onSuccess { chatId ->
                    val chat = repository.getChat(chatId)
                    if (chat != null) {
                        openChat(chat, peer)
                    } else {
                        _activeChatId.value = chatId
                        _activePeer.value = peer
                    }
                    onReady()
                }.onFailure { e ->
                    if (isPureCancellation(e)) throw e
                    _statusMessage.value = "Não foi possível abrir a conversa."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatVM", "Falha ao criar conversa", e)
                _statusMessage.value = "Não foi possível abrir a conversa."
            }
        }
    }

    fun sendTextMessage(text: String, replyToText: String = "", onSent: () -> Unit = {}) {
        val peer = _activePeer.value
        val chatId = _activeChatId.value
        if (peer == null || chatId == null || text.isBlank()) return

        viewModelScope.launch {
            try {
                val result = repository.sendTextMessage(
                    chatId = chatId,
                    senderId = currentUserId,
                    recipientId = peer.userId,
                    text = text,
                    replyToText = replyToText
                )
                result.onSuccess {
                    lastTypingBroadcast = false
                    onSent()
                }.onFailure { e ->
                    if (isPureCancellation(e)) throw e
                    _statusMessage.value = "Erro ao enviar mensagem: ${e.localizedMessage ?: "tente novamente"}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _statusMessage.value = "Erro ao enviar mensagem."
            }
        }
    }

    fun sendFile(
        fileBytes: ByteArray,
        fileName: String,
        fileType: String,
        onSent: () -> Unit = {}
    ) {
        val peer = _activePeer.value
        val chatId = _activeChatId.value
        if (peer == null || chatId == null || fileBytes.isEmpty()) return

        viewModelScope.launch {
            _isProcessingFile.value = true
            try {
                val result = withContext(Dispatchers.IO) {
                    repository.sendFileMessage(
                        chatId = chatId,
                        senderId = currentUserId,
                        recipientId = peer.userId,
                        fileBytes = fileBytes,
                        fileName = fileName,
                        fileType = fileType
                    )
                }
                result.onSuccess {
                    lastTypingBroadcast = false
                    onSent()
                }.onFailure { e ->
                    if (isPureCancellation(e)) throw e
                    _statusMessage.value = "Falha ao enviar arquivo: ${e.localizedMessage ?: "tente novamente"}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _statusMessage.value = "Falha ao processar arquivo."
            } finally {
                _isProcessingFile.value = false
            }
        }
    }

    suspend fun downloadFileBytes(message: ChatMessage): ByteArray? {
        _isProcessingFile.value = true
        return try {
            val result = withContext(Dispatchers.IO) {
                repository.downloadFileBytes(message)
            }
            result.getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ChatVM", "Falha ao baixar arquivo", e)
            null
        } finally {
            _isProcessingFile.value = false
        }
    }

    fun setReaction(messageId: String, currentEmoji: String, newEmoji: String) {
        val chatId = _activeChatId.value ?: return
        val toggledEmoji = if (currentEmoji == newEmoji) "" else newEmoji
        viewModelScope.launch {
            try {
                repository.setMessageReaction(chatId, messageId, toggledEmoji)
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun deleteMessage(message: ChatMessage) {
        viewModelScope.launch {
            try {
                val result = repository.deleteMessage(message)
                result.onFailure { e ->
                    if (isPureCancellation(e)) throw e
                    _statusMessage.value = "Não foi possível apagar a mensagem."
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private fun isPureCancellation(error: Throwable): Boolean {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        return firestoreError == null && error is CancellationException
    }

    private fun extractRootError(error: Throwable): Throwable {
        return generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull() ?: error
    }
}
