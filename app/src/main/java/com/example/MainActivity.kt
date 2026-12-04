package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.GeminiChatService
import com.example.auth.authStateFlow
import com.example.data.repository.ChatRepository
import com.example.security.configureAppCheck
import com.example.ui.LumenViewModel
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.LumenChatScreen
import com.example.ui.theme.LumenTheme
import com.example.voice.LanguageDetector
import com.example.voice.VoiceEngine
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure App Check with launch intent before any UI, ViewModels, or Firebase operations
        configureAppCheck(this, intent)

        enableEdgeToEdge()

        setContent {
            LumenTheme {
                LumenAppNavigation()
            }
        }
    }
}

@Composable
fun LumenAppNavigation(auth: FirebaseAuth = Firebase.auth) {
    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = {})
    } else {
        key(user.uid) {
            LumenAuthenticatedShell(user = user)
        }
    }
}

@Composable
private fun LumenAuthenticatedShell(user: FirebaseUser) {
    val lumenViewModel: LumenViewModel = viewModel(
        key = user.uid,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                val repository = ChatRepository(db = db, auth = Firebase.auth)
                val geminiService = GeminiChatService(appContext = app)
                val languageDetector = LanguageDetector(context = app)
                val voiceEngine = VoiceEngine(context = app, languageDetector = languageDetector)
                LumenViewModel(
                    userId = user.uid,
                    appContext = app,
                    repository = repository,
                    geminiService = geminiService,
                    languageDetector = languageDetector,
                    voiceEngine = voiceEngine,
                )
            }
        },
    )

    LumenChatScreen(
        currentUser = user,
        viewModel = lumenViewModel,
    )
}
