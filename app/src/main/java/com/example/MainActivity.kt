package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.data.repository.ChatRepository
import com.example.ui.auth.AuthScreen
import com.example.ui.chat.ChatViewModel
import com.example.ui.chat.MainScreen
import com.example.ui.theme.MyApplicationTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {

    private val targetChatIdState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetChatIdState.value = intent?.getStringExtra("target_chat_id")
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                AppContent(
                    targetChatId = targetChatIdState.value,
                    onTargetChatOpened = { targetChatIdState.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val chatId = intent.getStringExtra("target_chat_id")
        if (chatId != null) {
            targetChatIdState.value = chatId
        }
    }
}

@Composable
fun AppContent(
    targetChatId: String? = null,
    onTargetChatOpened: () -> Unit = {}
) {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose {
            Firebase.auth.removeAuthStateListener(listener)
        }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(
            onAuthSuccess = {
                currentUser = Firebase.auth.currentUser
            }
        )
    } else {
        val uid = user.uid
        key(uid) {
            MainFeatureScreen(
                currentUserId = uid,
                targetChatId = targetChatId,
                onTargetChatOpened = onTargetChatOpened
            )
        }
    }
}

@Composable
fun MainFeatureScreen(
    currentUserId: String,
    targetChatId: String? = null,
    onTargetChatOpened: () -> Unit = {}
) {
    val context = LocalContext.current.applicationContext

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { _ -> }

        LaunchedEffect(Unit) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val viewModel: ChatViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val dbId = context.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(dbId)
                val repo = ChatRepository(db)
                ChatViewModel(
                    repository = repo,
                    currentUserId = currentUserId,
                    appContext = context
                )
            }
        }
    )

    LaunchedEffect(targetChatId) {
        if (!targetChatId.isNullOrBlank()) {
            viewModel.openChatById(targetChatId)
            onTargetChatOpened()
        }
    }

    MainScreen(
        viewModel = viewModel,
        onSignOut = {
            // FirebaseAuth.AuthStateListener reacts and updates currentUser
        }
    )
}
