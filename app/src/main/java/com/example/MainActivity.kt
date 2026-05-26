package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.telephony.SmsManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Date
import com.example.data.database.ActionHistoryEntity
import com.example.data.database.ContactEntity
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.viewmodel.AssistantUiState
import com.example.ui.viewmodel.AssistantViewModel
import com.example.ui.viewmodel.AssistantViewModel.PendingPlatformAction

class MainActivity : ComponentActivity() {
    private val viewModel: AssistantViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("main_scaffold")
                ) { innerPadding ->
                    AssistantAppScreen(
                        viewModel = viewModel,
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("NewApi")
@Composable
fun AssistantAppScreen(
    viewModel: AssistantViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lastQuery by viewModel.lastQuery.collectAsStateWithLifecycle()
    val spokenText by viewModel.spokenText.collectAsStateWithLifecycle()
    val isListening by viewModel.isListening.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val history by viewModel.actionHistory.collectAsStateWithLifecycle()
    val pendingAction by viewModel.pendingAction.collectAsStateWithLifecycle()

    // Screen tab selection
    var selectedTab by remember { mutableStateOf(0) }

    // State for Custom Contact addition dialog
    var showAddContactDialog by remember { mutableStateOf(false) }

    // Required Permissions list
    val requiredPermissions = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.SEND_SMS
    )

    // Request permissions launcher
    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
        onResult = { permissions ->
            val micGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
            val contactsGranted = permissions[Manifest.permission.READ_CONTACTS] ?: false
            if (contactsGranted) {
                viewModel.loadSystemContacts()
            }
            if (micGranted) {
                Toast.makeText(context, "Microphone enabled!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Microphone permission required for vocal commands.", Toast.LENGTH_SHORT).show()
            }
        }
    )

    // Check permissions helper
    fun checkAndRequestPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    // Direct platform execution on pending action signals from ViewModel
    LaunchedEffect(pendingAction) {
        when (val action = pendingAction) {
            is PendingPlatformAction.Call -> {
                viewModel.clearPendingAction()
                try {
                    val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
                    val callIntent = if (hasCallPerm) {
                        Intent(Intent.ACTION_CALL, Uri.parse("tel:${action.number}"))
                    } else {
                        Intent(Intent.ACTION_DIAL, Uri.parse("tel:${action.number}"))
                    }
                    context.startActivity(callIntent)
                } catch (e: Exception) {
                    Toast.makeText(context, "Failed to call: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
            is PendingPlatformAction.SendSms -> {
                viewModel.clearPendingAction()
                try {
                    val hasSmsPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
                    if (hasSmsPerm) {
                        val smsManager = context.getSystemService(SmsManager::class.java)
                        smsManager.sendTextMessage(action.number, null, action.body, null, null)
                        Toast.makeText(context, "SMS text dispatched directly to ${action.name}!", Toast.LENGTH_SHORT).show()
                    } else {
                        // Launch native intents
                        val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${action.number}")).apply {
                            putExtra("sms_body", action.body)
                        }
                        context.startActivity(smsIntent)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Failed to send SMS: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
            is PendingPlatformAction.SendWhatsApp -> {
                viewModel.clearPendingAction()
                try {
                    val cleanedPhone = action.number.replace("[^0-9+]".toRegex(), "")
                    val webUri = Uri.parse("https://api.whatsapp.com/send?phone=$cleanedPhone&text=${Uri.encode(action.body)}")
                    val whatsappIntent = Intent(Intent.ACTION_VIEW, webUri).apply {
                        setPackage("com.whatsapp")
                    }
                    try {
                        context.startActivity(whatsappIntent)
                    } catch (e: Exception) {
                        // Fallback Browser
                        val browserIntent = Intent(Intent.ACTION_VIEW, webUri)
                        context.startActivity(browserIntent)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Failed to launch WhatsApp: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
            PendingPlatformAction.None -> {}
        }
    }

    // Set up warning for prototype keys
    LaunchedEffect(Unit) {
        checkAndRequestPermissions()
        viewModel.loadSystemContacts()
    }

    // Outer background layout
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF0F172A), // Deep Slate Dark Primary Blue
                        Color(0xFF1E293B)  // Dark Blue Gray Secondary
                    )
                )
            )
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // Elegant Cosmic Banner Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "COSMIC SPEECH",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF06B6D4), // Teal neon marker
                        letterSpacing = 2.sp
                    )
                    Text(
                        text = "Voice Assistant",
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Black,
                        color = Color.White
                    )
                }

                IconButton(
                    onClick = { checkAndRequestPermissions() },
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = Color(0xFF1E293B),
                        contentColor = Color(0xFF06B6D4)
                    ),
                    modifier = Modifier.shadow(8.dp, CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = "Sync Android permissions"
                    )
                }
            }

            // Tab Navigation Bars
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
                contentColor = Color(0xFF06B6D4),
                indicator = { tabPositions ->
                    TabRowDefaults.Indicator(
                        modifier = Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                        color = Color(0xFF06B6D4),
                        height = 3.dp
                    )
                },
                divider = { HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp) },
                modifier = Modifier.padding(horizontal = 16.dp)
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = {
                        Text(
                            "Assistant",
                            fontWeight = if (selectedTab == 0) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp
                        )
                    },
                    selectedContentColor = Color(0xFF06B6D4),
                    unselectedContentColor = Color(0xFF94A3B8)
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Text(
                            "Contacts",
                            fontWeight = if (selectedTab == 1) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp
                        )
                    },
                    selectedContentColor = Color(0xFF06B6D4),
                    unselectedContentColor = Color(0xFF94A3B8)
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = {
                        Text(
                            "History Log",
                            fontWeight = if (selectedTab == 2) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp
                        )
                    },
                    selectedContentColor = Color(0xFF06B6D4),
                    unselectedContentColor = Color(0xFF94A3B8)
                )
            }

            // Centralized Content Views
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (selectedTab) {
                    0 -> AssistantDashboardView(
                        viewModel = viewModel,
                        uiState = uiState,
                        lastQuery = lastQuery,
                        spokenText = spokenText,
                        isListening = isListening
                    )
                    1 -> ContactsManagerView(
                        contacts = contacts,
                        onAddClick = { showAddContactDialog = true },
                        onDeleteClick = { id -> viewModel.deleteContact(id) }
                    )
                    2 -> HistoryLogsView(
                        history = history,
                        onClearClick = { viewModel.clearHistory() }
                    )
                }
            }
        }

        // Custom Contacts Adding Dialog popup
        if (showAddContactDialog) {
            AddContactDialog(
                onDismiss = { showAddContactDialog = false },
                onAddContact = { name, number ->
                    viewModel.addCustomContact(name, number)
                    showAddContactDialog = false
                    Toast.makeText(context, "Added $name to local testing list!", Toast.LENGTH_SHORT).show()
                }
            )
        }
    }
}

@Composable
fun AssistantDashboardView(
    viewModel: AssistantViewModel,
    uiState: AssistantUiState,
    lastQuery: String,
    spokenText: String,
    isListening: Boolean
) {
    val context = LocalContext.current
    var manualInputText by remember { mutableStateOf("") }

    // Dynamic scale listener breathing pulse
    val infiniteTransition = rememberInfiniteTransition()
    val pulseSizeMultiplier by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isListening) 1.25f else 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isListening) 800 else 1800, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        )
    )

    val glowAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = if (isListening) 0.8f else 0.45f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isListening) 800 else 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        )
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        // Large Premium Core Listening Station / Pulsing Orb
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(190.dp)
                .graphicsLayer {
                    scaleX = pulseSizeMultiplier
                    scaleY = pulseSizeMultiplier
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    if (isListening) {
                        viewModel.stopListening()
                    } else {
                        // Request mic check as safety precautions and start listening
                        val micPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                        if (micPermission == PackageManager.PERMISSION_GRANTED) {
                            viewModel.startListening(context)
                        } else {
                            Toast.makeText(context, "Microphone permission needed! Grant via header icon.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .testTag("microphone_pulsing_orb")
        ) {
            // Outermost neon cloud atmosphere
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = if (isListening) {
                                listOf(Color(0xFFEC4899).copy(alpha = glowAlpha), Color.Transparent)
                            } else {
                                listOf(Color(0xFF06B6D4).copy(alpha = glowAlpha), Color.Transparent)
                            }
                        )
                    )
            )

            // Dynamic core active sphere
            Box(
                modifier = Modifier
                    .size(110.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            colors = if (isListening) {
                                listOf(Color(0xFFF43F5E), Color(0xFFD946EF)) // Bright Crimson Magenta Hot Speech
                            } else {
                                listOf(Color(0xFF06B6D4), Color(0xFF3B82F6)) // Dynamic Cyan Blue calm
                            }
                        )
                    )
                    .shadow(16.dp, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isListening) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Microphone processing active",
                        tint = Color.White,
                        modifier = Modifier.size(48.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardVoice,
                        contentDescription = "Tap to speak",
                        tint = Color.White,
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Verbal instruction prompt message
        Text(
            text = if (isListening) "Listening carefully... speak now!" else "Tap the orb to speak",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = if (isListening) Color(0xFFEC4899) else Color(0xFF94A3B8),
            textAlign = TextAlign.Center
        )

        AnimatedVisibility(
            visible = isListening && spokenText.isNotBlank(),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut()
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF334155).copy(alpha = 0.5f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 16.dp, end = 16.dp)
            ) {
                Text(
                    text = spokenText,
                    fontSize = 15.sp,
                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                    color = Color.White,
                    modifier = Modifier.padding(16.dp),
                    textAlign = TextAlign.Center
                )
            }
        }

        Spacer(modifier = Modifier.height(30.dp))

        // Manual command typed entry box
        OutlinedTextField(
            value = manualInputText,
            onValueChange = { manualInputText = it },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("command_input_field"),
            placeholder = { Text("Or Type: 'tell me the weather in Paris', 'call Mum'...", color = Color(0xFF64748B)) },
            leadingIcon = { Icon(Icons.Default.Terminal, contentDescription = "CLI terminal", tint = Color(0xFF06B6D4)) },
            trailingIcon = {
                if (manualInputText.isNotBlank()) {
                    IconButton(
                        onClick = {
                            viewModel.processCommand(manualInputText)
                            manualInputText = ""
                        },
                        modifier = Modifier.testTag("submit_command_button")
                    ) {
                        Icon(Icons.Default.Send, contentDescription = "Submit written action", tint = Color(0xFF06B6D4))
                    }
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = Color(0xFF06B6D4),
                unfocusedBorderColor = Color(0xFF334155),
                focusedContainerColor = Color(0xFF1E293B),
                unfocusedContainerColor = Color(0xFF1E293B)
            ),
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(
                imeAction = ImeAction.Search,
                keyboardType = KeyboardType.Text
            ),
            keyboardActions = KeyboardActions(onSearch = {
                if (manualInputText.isNotBlank()) {
                    viewModel.processCommand(manualInputText)
                    manualInputText = ""
                }
            })
        )

        Spacer(modifier = Modifier.height(24.dp))

        // State Feedback Panels / Execution Outputs Card Details
        HorizontalDivider(color = Color(0xFF334155), thickness = 1.dp)

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = "CURRENT PROCESS",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF64748B),
            letterSpacing = 1.5.sp,
            modifier = Modifier.align(Alignment.Start)
        )

        Spacer(modifier = Modifier.height(10.dp))

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(4.dp, RoundedCornerShape(16.dp))
                .testTag("process_card"),
            colors = CardDefaults.cardColors(
                containerColor = Color(0xFF1E293B)
            ),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, Color(0xFF334155))
        ) {
            Column(
                modifier = Modifier.padding(20.dp)
            ) {
                when (uiState) {
                    is AssistantUiState.Idle -> {
                        Text(
                            text = "Awaiting input command.",
                            fontSize = 15.sp,
                            color = Color(0xFF94A3B8),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
                        )
                    }
                    is AssistantUiState.Listening -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color(0xFFEC4899),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "Capturing microphone broadcast...",
                                fontSize = 15.sp,
                                color = Color(0xFFEC4899),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    is AssistantUiState.Parsing -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color(0xFFF59E0B),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "Gemini AI extracting actions intent...",
                                fontSize = 15.sp,
                                color = Color(0xFFF59E0B),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    is AssistantUiState.Executing -> {
                        val state = uiState as AssistantUiState.Executing
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color(0xFF10B981),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = state.actionDesc,
                                fontSize = 15.sp,
                                color = Color(0xFF10B981),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    is AssistantUiState.Success -> {
                        val state = uiState as AssistantUiState.Success
                        Row(
                            verticalAlignment = Alignment.Top
                        ) {
                            val actionIcon = when (state.actionType) {
                                "CALL" -> Icons.Default.Call
                                "SMS" -> Icons.Default.Sms
                                "WHATSAPP" -> Icons.Default.ChatBubble
                                "TIME" -> Icons.Default.AccessTime
                                "WEATHER" -> Icons.Default.Cloud
                                else -> Icons.Default.CheckCircle
                            }
                            Icon(
                                imageVector = actionIcon,
                                contentDescription = "Action type icon",
                                tint = Color(0xFF10B981),
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Command Executed: ${state.actionType}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF10B981)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = state.responseMessage,
                                    fontSize = 15.sp,
                                    color = Color.White
                                )
                                if (lastQuery.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Query: \"$lastQuery\"",
                                        fontSize = 12.sp,
                                        color = Color(0xFF64748B)
                                    )
                                }
                            }
                        }
                    }
                    is AssistantUiState.Error -> {
                        val state = uiState as AssistantUiState.Error
                        Row(
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Command process failure warning",
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Vocal Action Error",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFFEF4444)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = state.errorMessage,
                                    fontSize = 14.sp,
                                    color = Color(0xFFF87171)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ContactsManagerView(
    contacts: List<ContactEntity>,
    onAddClick: () -> Unit,
    onDeleteClick: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Quick Directory",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Define mock names to trigger dial commands",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
            }

            Button(
                onClick = onAddClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF06B6D4)
                ),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.testTag("add_contact_button")
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add contact icon")
                Spacer(modifier = Modifier.width(4.dp))
                Text("Add Test", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (contacts.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Outlined.People,
                        contentDescription = "Empty list",
                        modifier = Modifier.size(64.dp),
                        tint = Color(0xFF334155)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "No contacts defined yet.",
                        color = Color(0xFF64748B),
                        fontSize = 14.sp
                    )
                    Text(
                        "Click 'Add Test' above to define mock names!",
                        color = Color(0xFF475569),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("contacts_list"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(contacts, key = { it.id }) { contact ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF1E293B)
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF334155)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = contact.name.take(1).uppercase(),
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF06B6D4),
                                        fontSize = 18.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = contact.name,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            fontSize = 15.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (contact.isSystem) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Box(
                                                modifier = Modifier
                                                    .background(Color(0xFF0369A1), RoundedCornerShape(4.dp))
                                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                                            ) {
                                                Text("OS", fontSize = 8.sp, color = Color.White, fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                    Text(
                                        text = contact.phoneNumber,
                                        color = Color(0xFF94A3B8),
                                        fontSize = 13.sp
                                    )
                                }
                            }

                            if (!contact.isSystem) {
                                IconButton(
                                    onClick = { onDeleteClick(contact.id) },
                                    colors = IconButtonDefaults.iconButtonColors(
                                        contentColor = Color(0xFFEF4444)
                                    )
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete contact")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryLogsView(
    history: List<ActionHistoryEntity>,
    onClearClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Action History Logger",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Trace log of extracted voice command actions",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
            }

            if (history.isNotEmpty()) {
                TextButton(
                    onClick = onClearClick,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFEF4444))
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear all logs")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Clear Log", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (history.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Outlined.History,
                        contentDescription = "Empty logs",
                        modifier = Modifier.size(64.dp),
                        tint = Color(0xFF334155)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "History logs are empty.",
                        color = Color(0xFF64748B),
                        fontSize = 14.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("history_list"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(history, key = { it.id }) { action ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF1E293B)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFF334155).copy(alpha = 0.5f))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val (color, icon) = when (action.intentType) {
                                        "CALL" -> Color(0xFF3B82F6) to Icons.Default.Call
                                        "SMS" -> Color(0xFF10B981) to Icons.Default.Sms
                                        "WHATSAPP" -> Color(0xFF14B8A6) to Icons.Default.ChatBubble
                                        "TIME" -> Color(0xFF8B5CF6) to Icons.Default.AccessTime
                                        "WEATHER" -> Color(0xFFF59E0B) to Icons.Default.Cloud
                                        else -> Color(0xFF94A3B8) to Icons.Default.HelpOutline
                                    }
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = "Intent type",
                                        tint = color,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = action.intentType,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        color = color
                                    )
                                }

                                Text(
                                    text = SimpleDateFormat("h:mm a, MMM d", Locale.getDefault()).format(Date(action.timestamp)),
                                    fontSize = 10.sp,
                                    color = Color(0xFF64748B)
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            Text(
                                text = "Spoken/Typed: \"${action.rawText}\"",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White
                            )

                            Spacer(modifier = Modifier.height(4.dp))

                            Text(
                                text = "Result: ${action.responseMessage}",
                                fontSize = 13.sp,
                                color = Color(0xFF94A3B8)
                            )
                        }
                    }
                }
            }
        }
    }
}

// Dialog form for creating contacts
@Composable
fun AddContactDialog(
    onDismiss: () -> Unit,
    onAddContact: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Add Test Contact", color = Color.White, fontWeight = FontWeight.Bold)
        },
        containerColor = Color(0xFF1E293B),
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Creating local contacts allows checking target names correctly in browsers or fresh emulators with blank SIM registries.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Display Name (e.g. Mum, John)", color = Color(0xFF64748B)) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF06B6D4),
                        unfocusedBorderColor = Color(0xFF334155)
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("dialog_name_field")
                )

                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    label = { Text("Phone Number", color = Color(0xFF64748B)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF06B6D4),
                        unfocusedBorderColor = Color(0xFF334155)
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("dialog_phone_field")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (name.isNotBlank() && phone.isNotBlank()) onAddContact(name, phone) },
                enabled = name.isNotBlank() && phone.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF06B6D4)),
                modifier = Modifier.testTag("dialog_confirm_button")
            ) {
                Text("Save", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF64748B))
            ) {
                Text("Cancel")
            }
        }
    )
}
