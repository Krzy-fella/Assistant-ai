package com.example.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.api.GeminiContent
import com.example.data.api.GeminiPart
import com.example.data.api.GeminiRequest
import com.example.data.api.RetrofitClient
import com.example.data.database.ActionHistoryEntity
import com.example.data.database.AppDatabase
import com.example.data.database.ContactEntity
import com.example.data.repository.ContactRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface AssistantUiState {
    object Idle : AssistantUiState
    object Listening : AssistantUiState
    object Parsing : AssistantUiState
    data class Executing(val actionDesc: String) : AssistantUiState
    data class Success(val responseMessage: String, val actionType: String) : AssistantUiState
    data class Error(val errorMessage: String) : AssistantUiState
}

class AssistantViewModel(application: Application) : AndroidViewModel(application), TextToSpeech.OnInitListener {

    private val db = AppDatabase.getDatabase(application)
    private val dao = db.assistantDao()
    private val contactRepository = ContactRepository(application, dao)

    // Current app state
    private val _uiState = MutableStateFlow<AssistantUiState>(AssistantUiState.Idle)
    val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

    // Last processed visual query or result text
    private val _lastQuery = MutableStateFlow("")
    val lastQuery: StateFlow<String> = _lastQuery.asStateFlow()

    // Speech-to-text text
    private val _spokenText = MutableStateFlow("")
    val spokenText: StateFlow<String> = _spokenText.asStateFlow()

    // System cached contacts loaded from Android Contacts Contract
    private val _systemContactsList = MutableStateFlow<List<ContactEntity>>(emptyList())
    
    // Combined contacts (Room Custom + Android System Contacts)
    val contacts: StateFlow<List<ContactEntity>> = contactRepository.getCombinedContactsFlow(emptyList())
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    // Log History Flow
    val actionHistory: StateFlow<List<ActionHistoryEntity>> = dao.getActionHistory()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    // Direct platform execution request details (for intents in UI layer)
    sealed interface PendingPlatformAction {
        data class Call(val number: String, val name: String) : PendingPlatformAction
        data class SendSms(val number: String, val name: String, val body: String) : PendingPlatformAction
        data class SendWhatsApp(val number: String, val name: String, val body: String) : PendingPlatformAction
        object None : PendingPlatformAction
    }

    private val _pendingAction = MutableStateFlow<PendingPlatformAction>(PendingPlatformAction.None)
    val pendingAction: StateFlow<PendingPlatformAction> = _pendingAction.asStateFlow()

    // Text To Speech
    private var tts: TextToSpeech? = null
    private val _isTtsReady = MutableStateFlow(false)

    // Speech Recognizer
    private var speechRecognizer: SpeechRecognizer? = null
    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    init {
        // Initialize TTS
        tts = TextToSpeech(application, this)
        
        // Initial sync of device contact list
        loadSystemContacts()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            _isTtsReady.value = true
        } else {
            Log.e("AssistantViewModel", "TTS initialization failed")
        }
    }

    fun speak(text: String) {
        if (_isTtsReady.value) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, null)
        }
    }

    fun loadSystemContacts() {
        viewModelScope.launch {
            val systemList = contactRepository.fetchSystemContacts()
            _systemContactsList.value = systemList
            refreshCombinedContactsFlow()
        }
    }

    private fun refreshCombinedContactsFlow() {
        // Force refresh stateIn values mapping
        viewModelScope.launch {
            contactRepository.getCombinedContactsFlow(_systemContactsList.value).collect {
                // Update internal flow values
            }
        }
    }

    // Add and delete custom test contacts via Room DB
    fun addCustomContact(name: String, number: String) {
        viewModelScope.launch {
            contactRepository.insertCustomContact(name, number)
            loadSystemContacts() // Trigger refresh
        }
    }

    fun deleteContact(id: Int) {
        viewModelScope.launch {
            contactRepository.deleteContact(id)
            loadSystemContacts() // Trigger refresh
        }
    }

    // Save history log
    private fun logAction(rawText: String, intentType: String, status: String, response: String) {
        viewModelScope.launch {
            dao.insertAction(
                ActionHistoryEntity(
                    rawText = rawText,
                    intentType = intentType,
                    status = status,
                    responseMessage = response
                )
            )
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            dao.clearHistory()
        }
    }

    // Processes a typed or spoken text query
    fun processCommand(command: String) {
        _lastQuery.value = command
        if (command.isBlank()) return

        _uiState.value = AssistantUiState.Parsing
        
        viewModelScope.launch {
            val apiKey = BuildConfig.GEMINI_API_KEY
            if (apiKey.isBlank() || apiKey == "MY_GEMINI_API_KEY") {
                val errorMsg = "Gemini API key is missing. Please configure it in the AI Studio Secrets panel."
                _uiState.value = AssistantUiState.Error(errorMsg)
                speak(errorMsg)
                logAction(command, "UNKNOWN", "FAILED", errorMsg)
                return@launch
            }

            try {
                val systemPrompt = """
                    You are a voice-activated commands extractor for an Android assistant. Your objective is parsing spoken/typed sentences and returning a strictly structural JSON payload. Extract variables exactly.
                    You format outputs ONLY in raw JSON. Never include markdown triple backticks or explanations! Valid result fields:
                    - "intent": "CALL", "WHATSAPP", "SMS", "TIME", "WEATHER", or "UNKNOWN"
                    - "contact_name": The exact name of the recipient if calling/messaging, null otherwise.
                    - "message": Extracted exact sentence body of the communication, null otherwise.
                    - "location": Text representing city/country for weather check, null otherwise.
                    - "spoken_response": A beautiful, descriptive voice assistant response speaking back what action is starting (e.g. "Drafting an SMS to Jane.").

                    Command scenarios:
                    1. "call john" -> { "intent": "CALL", "contact_name": "john", "message": null, "location": null, "spoken_response": "Calling john now." }
                    2. "send sms to Mum saying I am on my way" -> { "intent": "SMS", "contact_name": "Mum", "message": "I am on my way", "location": null, "spoken_response": "Drafting sms to Mum." }
                    3. "tell me the time" -> { "intent": "TIME", "contact_name": null, "message": null, "location": null, "spoken_response": "Fetching local system time..." }
                    4. "what is the weather in Paris France" -> { "intent": "WEATHER", "contact_name": null, "message": null, "location": "Paris", "spoken_response": "Checking the weather in Paris..." }
                    5. "whatsapp Alex say hey lets meet at 5" -> { "intent": "WHATSAPP", "contact_name": "Alex", "message": "hey lets meet at 5", "location": null, "spoken_response": "Opening WhatsApp to message Alex." }
                    
                    Respond strictly with raw JSON:
                """.trimIndent()

                val request = GeminiRequest(
                    contents = listOf(
                        GeminiContent(
                            parts = listOf(
                                GeminiPart(text = "$systemPrompt\nCommand to parse: \"$command\"")
                            )
                        )
                    )
                )

                val response = withContext(Dispatchers.IO) {
                    RetrofitClient.geminiService.parseVoiceCommand(apiKey, request)
                }

                val resultJson = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                if (resultJson == null) {
                    _uiState.value = AssistantUiState.Error("Received empty response from parsing engine")
                    return@launch
                }

                parseAndExecuteIntent(command, resultJson)

            } catch (e: Exception) {
                val err = "Error contacting Gemini: ${e.localizedMessage}"
                _uiState.value = AssistantUiState.Error(err)
                speak("Sorry, I had trouble parsing that command.")
                logAction(command, "UNKNOWN", "FAILED", err)
            }
        }
    }

    private suspend fun parseAndExecuteIntent(rawText: String, jsonString: String) {
        val cleanedJson = jsonString.trim()
            .replace("^```json".toRegex(), "")
            .replace("^```".toRegex(), "")
            .replace("```$".toRegex(), "")
            .trim()

        try {
            val obj = JSONObject(cleanedJson)
            val intent = obj.optString("intent", "UNKNOWN").uppercase()
            val contactName = obj.optString("contact_name", "").takeIf { it != "null" } ?: ""
            val message = obj.optString("message", "").takeIf { it != "null" } ?: ""
            val location = obj.optString("location", "").takeIf { it != "null" } ?: ""
            var spokenResponse = obj.optString("spoken_response", "Processing request...")

            _uiState.value = AssistantUiState.Executing(spokenResponse)

            when (intent) {
                "TIME" -> {
                    val timeString = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                    val response = "It is currently $timeString."
                    _uiState.value = AssistantUiState.Success(response, "TIME")
                    speak(response)
                    logAction(rawText, "TIME", "SUCCESS", response)
                }
                "WEATHER" -> {
                    if (location.isBlank()) {
                        val response = "Please specify a location to check the weather."
                        _uiState.value = AssistantUiState.Success(response, "WEATHER")
                        speak(response)
                        logAction(rawText, "WEATHER", "SUCCESS", response)
                    } else {
                        val weatherReport = fetchWeatherReport(location)
                        _uiState.value = AssistantUiState.Success(weatherReport, "WEATHER")
                        speak(weatherReport)
                        logAction(rawText, "WEATHER", "SUCCESS", weatherReport)
                    }
                }
                "CALL", "SMS", "WHATSAPP" -> {
                    if (contactName.isBlank()) {
                        val fallbackResponse = "I got the message but didn't catch the contact name. Who would you like to target?"
                        _uiState.value = AssistantUiState.Success(fallbackResponse, intent)
                        speak(fallbackResponse)
                        logAction(rawText, intent, "FAILED", fallbackResponse)
                        return
                    }

                    // Look up contact in local database or system list
                    val currentContactsList = contacts.value
                    val queryName = contactName.lowercase()
                    val match = currentContactsList.find { it.name.lowercase() == queryName }
                        ?: currentContactsList.find { it.name.lowercase().contains(queryName) }

                    if (match != null) {
                        val details = "Action ready for ${match.name} (${match.phoneNumber})"
                        _uiState.value = AssistantUiState.Success("$spokenResponse\nReady to trigger details: $details", intent)
                        speak(spokenResponse)
                        logAction(rawText, intent, "SUCCESS", "$spokenResponse ($details)")

                        // Signal MainActivity UI layer to launch standard intents (Call/SMS/WhatsApp)
                        when (intent) {
                            "CALL" -> _pendingAction.value = PendingPlatformAction.Call(match.phoneNumber, match.name)
                            "SMS" -> _pendingAction.value = PendingPlatformAction.SendSms(match.phoneNumber, match.name, message)
                            "WHATSAPP" -> _pendingAction.value = PendingPlatformAction.SendWhatsApp(match.phoneNumber, match.name, message)
                        }
                    } else {
                        val response = "I couldn't find a contact named '$contactName' in your lists. Try adding them in the Contacts tab below first."
                        _uiState.value = AssistantUiState.Success(response, intent)
                        speak(response)
                        logAction(rawText, intent, "FAILED", response)
                    }
                }
                else -> {
                    val defaultResponse = spokenResponse.takeIf { it.isNotBlank() }
                        ?: "I'm not sure how to execute that voice command yet. Try saying: 'What is the time' or 'Call Jane'."
                    _uiState.value = AssistantUiState.Success(defaultResponse, "UNKNOWN")
                    speak(defaultResponse)
                    logAction(rawText, "UNKNOWN", "SUCCESS", defaultResponse)
                }
            }
        } catch (e: Exception) {
            val errMsg = "Parsing failed: ${e.localizedMessage}"
            _uiState.value = AssistantUiState.Error(errMsg)
            speak("I had trouble understanding the extracted action parameters.")
            logAction(rawText, "UNKNOWN", "FAILED", errMsg)
        }
    }

    private suspend fun fetchWeatherReport(location: String): String = withContext(Dispatchers.IO) {
        try {
            // 1. Geocoding search from Open-Meteo
            val geoResponse = RetrofitClient.weatherService.searchLocation(location)
            val firstGeo = geoResponse.results?.firstOrNull()
                ?: return@withContext "I could not find a place named '$location'."

            // 2. Fetch temperatures
            val weather = RetrofitClient.weatherService.getForecast(firstGeo.latitude, firstGeo.longitude)
            val hourly = weather.current_weather
                ?: return@withContext "I fetched place details for ${firstGeo.name} but couldn't load actual forecast data."

            val codename = when (hourly.weathercode) {
                0 -> "clear skies"
                1, 2, 3 -> "mainly clear and partly cloudy skies"
                45, 48 -> "foggy air"
                51, 53, 55 -> "drizzly rain"
                61, 63, 65 -> "showers of rain"
                71, 73, 75 -> "falling snow"
                80, 81, 82 -> "moderate rain showers"
                95, 96, 99 -> "thunderstorms development"
                else -> "cloudy conditions"
            }

            "In ${firstGeo.name}, ${firstGeo.country ?: ""}, it is currently $codename with a temperature of ${hourly.temperature}°C, and windspeed is ${hourly.windspeed} km/h."
        } catch (e: Exception) {
            "I could not load the weather for $location right now."
        }
    }

    // Consumer handles intent triggers externally
    fun clearPendingAction() {
        _pendingAction.value = PendingPlatformAction.None
    }

    // Active Speech Recognition controls
    fun startListening(context: Context) {
        _spokenText.value = ""
        _isListening.value = true
        _uiState.value = AssistantUiState.Listening

        viewModelScope.launch {
            try {
                if (speechRecognizer == null) {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                }

                speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        Log.d("VoiceAssistant", "Speech recognizer ready")
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        _isListening.value = false
                    }

                    override fun onError(error: Int) {
                        _isListening.value = false
                        val errorDescription = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                            SpeechRecognizer.ERROR_CLIENT -> "Client-side error"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient permissions"
                            SpeechRecognizer.ERROR_NETWORK -> "Network issue"
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
                            SpeechRecognizer.ERROR_NO_MATCH -> "No vocal match found"
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recog busy"
                            SpeechRecognizer.ERROR_SERVER -> "Server connection error"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timing timeout"
                            else -> "Vocal error code: $error"
                        }
                        
                        _spokenText.value = "[Voice Input Offline: Try typing in the field below]"
                        _uiState.value = AssistantUiState.Error("Voice Recognition: $errorDescription. Type commands below instead!")
                        speak("Please try typing your command.")
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull() ?: ""
                        if (text.isNotBlank()) {
                            _spokenText.value = text
                            processCommand(text)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull() ?: ""
                        if (text.isNotBlank()) {
                            _spokenText.value = "$text..."
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                speechRecognizer?.startListening(intent)

            } catch (e: Exception) {
                _isListening.value = false
                _uiState.value = AssistantUiState.Error("Start listening failed: ${e.localizedMessage}")
            }
        }
    }

    fun stopListening() {
        speechRecognizer?.stopListening()
        _isListening.value = false
    }

    override fun onCleared() {
        super.onCleared()
        speechRecognizer?.destroy()
        tts?.shutdown()
    }
}
