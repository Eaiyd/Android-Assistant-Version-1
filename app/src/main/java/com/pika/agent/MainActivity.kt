package com.pika.agent

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private val BgObsidian = Color(0xFF090D16)
private val CardNavy = Color(0xFF121A2B)
private val CardBorder = Color(0xFF1E2B45)
private val AccentBlue = Color(0xFF38BDF8)
private val PrimaryBlue = Color(0xFF2563EB)
private val AccentEmerald = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val TextMuted = Color(0xFF94A3B8)

private val PikaDarkColors = darkColorScheme(
    primary = AccentBlue,
    onPrimary = Color(0xFF031525),
    secondary = AccentEmerald,
    background = BgObsidian,
    onBackground = Color(0xFFF1F5F9),
    surface = CardNavy,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1A2438),
    onSurfaceVariant = TextMuted
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val storage = PikaStorage(this)
        val apiClient = ApiClient(storage)
        setContent {
            MaterialTheme(colorScheme = PikaDarkColors) {
                Surface(modifier = Modifier.fillMaxSize(), color = BgObsidian) {
                    PikaApp(storage = storage, apiClient = apiClient)
                }
            }
        }
    }
}

private fun requiredRuntimePermissions(): List<String> {
    val perms = mutableListOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.CAMERA
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        perms.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    return perms
}

private fun missingRuntimePermissions(context: Context): List<String> =
    requiredRuntimePermissions().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(PowerManager::class.java)
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun isAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(context, AgentAccessibilityService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun isNotificationListenerEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        "enabled_notification_listeners"
    ) ?: return false
    return enabled.contains(context.packageName, ignoreCase = true)
}

private fun isVoskModelPresent(context: Context): Boolean {
    val dir = File(context.filesDir, "vosk-model")
    return dir.exists() && dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)
}

private data class NavTab(val label: String, val icon: ImageVector)

@Composable
private fun PikaApp(storage: PikaStorage, apiClient: ApiClient) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf(
        NavTab("Home", Icons.Rounded.Home),
        NavTab("API", Icons.Rounded.Key),
        NavTab("Style", Icons.Rounded.AutoAwesome),
        NavTab("Safety", Icons.Rounded.Security),
        NavTab("Phone", Icons.Rounded.PhoneAndroid)
    )

    val autoPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        val missing = missingRuntimePermissions(context)
        if (missing.isNotEmpty() && !storage.hasRequestedInitialPermissions) {
            storage.hasRequestedInitialPermissions = true
            autoPermLauncher.launch(missing.toTypedArray())
        }
    }

    Scaffold(
        containerColor = BgObsidian,
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0D1321)) {
                tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Color(0xFF031525),
                            selectedTextColor = AccentBlue,
                            indicatorColor = AccentBlue,
                            unselectedIconColor = TextMuted,
                            unselectedTextColor = TextMuted
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_foreground),
                    contentDescription = "Pika logo",
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF17223B))
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pika Agent",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    val configured = storage.getConfiguredSlotCount()
                    Text(
                        text = if (configured > 0) "$configured/5 API ready • \"${storage.wakeWord}\"" else "Tap API to connect a model",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (configured > 0) AccentEmerald else AccentAmber
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            when (selectedTab) {
                0 -> HomeTab(storage, onOpenApiTab = { selectedTab = 1 })
                1 -> ApiTab(storage, apiClient)
                2 -> StyleTab(storage)
                3 -> SafetyTab(storage)
                4 -> PhoneSetupTab()
            }
        }
    }
}

@Composable
private fun PikaCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CardNavy),
        border = BorderStroke(1.dp, CardBorder)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun HomeTab(storage: PikaStorage, onOpenApiTab: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var status by remember { mutableStateOf(VoiceService.statusText) }
    var voiceState by remember { mutableStateOf(VoiceService.voiceState) }
    var transcript by remember { mutableStateOf(VoiceService.lastTranscript) }
    var reply by remember { mutableStateOf(VoiceService.lastReply) }
var lastWakeHeard by remember { mutableStateOf(VoiceService.lastWakeHeard) }
var lastSttEngine by remember { mutableStateOf(VoiceService.lastSttEngine) }
    var modelReady by remember { mutableStateOf(isVoskModelPresent(context)) }
    var isDownloading by remember { mutableStateOf(VoiceService.isDownloadingModel) }
    var downloadPct by remember { mutableIntStateOf(VoiceService.modelDownloadProgress) }

    var draftMode by remember { mutableStateOf(storage.draftMode) }
    var dryRun by remember { mutableStateOf(storage.dryRunMode) }
    var readNotifs by remember { mutableStateOf(storage.readNotificationsAloud) }
    var usage by remember { mutableIntStateOf(storage.getDailyApiUsage()) }
    var configuredCount by remember { mutableIntStateOf(storage.getConfiguredSlotCount()) }

    var missingPermsCount by remember { mutableIntStateOf(missingRuntimePermissions(context).size) }
    var batteryOk by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var a11yOk by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var notifOk by remember { mutableStateOf(isNotificationListenerEnabled(context)) }

    fun startVoiceService(action: String? = null) {
        val intent = Intent(context, VoiceService::class.java).apply {
            if (action != null) this.action = action
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun refreshAll() {
        missingPermsCount = missingRuntimePermissions(context).size
        batteryOk = isIgnoringBatteryOptimizations(context)
        a11yOk = isAccessibilityEnabled(context)
        notifOk = isNotificationListenerEnabled(context)
        configuredCount = storage.getConfiguredSlotCount()
        usage = storage.getDailyApiUsage()
        modelReady = isVoskModelPresent(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshAll()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        while (true) {
            status = VoiceService.statusText
            voiceState = VoiceService.voiceState
            transcript = VoiceService.lastTranscript
            reply = VoiceService.lastReply
            lastWakeHeard = VoiceService.lastWakeHeard
            lastSttEngine = VoiceService.lastSttEngine
            isDownloading = VoiceService.isDownloadingModel
            downloadPct = VoiceService.modelDownloadProgress
            modelReady = isVoskModelPresent(context)
            usage = storage.getDailyApiUsage()
            delay(500L)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshAll() }

    val pulseTransition = rememberInfiniteTransition(label = "orb")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = if (voiceState == VoiceState.COMMAND_LISTENING || voiceState == VoiceState.WAKE_LISTENING) 1.08f else 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val orbColor = when (voiceState) {
        VoiceState.WAKE_LISTENING -> AccentEmerald
        VoiceState.COMMAND_LISTENING -> AccentBlue
        VoiceState.THINKING -> Color(0xFF818CF8)
        VoiceState.SPEAKING -> Color(0xFF38BDF8)
        VoiceState.DOWNLOADING_MODEL -> AccentAmber
        else -> Color(0xFF334155)
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PikaCard {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(104.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(orbColor, PrimaryBlue.copy(alpha = 0.45f), Color.Transparent)
                                )
                            )
                            .clickable {
                                if (voiceState == VoiceState.STOPPED) startVoiceService()
                                else startVoiceService(VoiceService.ACTION_LISTEN_NOW)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(CardNavy),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Mic,
                                contentDescription = "Talk to Pika",
                                tint = orbColor,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = status,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Text(
                        text = "API calls today: $usage / ${storage.dailyBudgetCap}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                    val micOk = voiceState == VoiceState.WAKE_LISTENING || voiceState == VoiceState.COMMAND_LISTENING
                    val apiOk = configuredCount > 0
                    val healthLabel = buildString {
                        append(if (micOk && apiOk) "Ready" else "Setup")
                        append(" • ")
                        append(if (micOk) "Mic live" else "Mic idle")
                        append(" • ")
                        append(if (apiOk) "API ok" else "No API")
                    }
                    Text(
                        text = healthLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (micOk && apiOk) AccentEmerald else AccentAmber,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { startVoiceService() },
                            colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = Color.White)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Start")
                        }
                        OutlinedButton(onClick = { startVoiceService(VoiceService.ACTION_LISTEN_NOW) }) {
                            Icon(Icons.Rounded.Mic, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Listen")
                        }
                        OutlinedButton(onClick = { startVoiceService(VoiceService.ACTION_STOP_SERVICE) }) {
                            Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Stop")
                        }
                    }
                }
            }
        }

        // Offline Wake-Word Model Card (fixes hands-free & lock-screen wake word!)
        item {
            PikaCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (modelReady) "✓ Hands-Free Wake Model Ready" else "Enable Hands-Free Wake Word",
                            fontWeight = FontWeight.SemiBold,
                            color = if (modelReady) AccentEmerald else AccentAmber
                        )
                        Text(
                            text = if (modelReady) {
                                "Say \"${storage.wakeWord}\" anytime — even on the lock screen."
                            } else {
                                "Download the offline Vosk model (~40 MB) once so you never have to press Listen."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    }
                    if (!modelReady && !isDownloading) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { startVoiceService(VoiceService.ACTION_DOWNLOAD_MODEL) },
                            colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = Color(0xFF031525))
                        ) {
                            Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Get")
                        }
                    }
                }
                if (isDownloading) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { downloadPct / 100f },
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)),
                        color = AccentBlue
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("Downloading... $downloadPct%", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                }
            }
        }

        item {
            PikaCard {
                Text("Setup Checklist", fontWeight = FontWeight.SemiBold, color = Color.White)
                Spacer(Modifier.height(6.dp))
                SetupStatusRow(
                    label = "Mic / Call / Contacts / Notif",
                    ready = missingPermsCount == 0,
                    buttonText = "Allow",
                    onClick = {
                        val missing = missingRuntimePermissions(context)
                        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
                    }
                )
                SetupStatusRow(
                    label = "Battery Optimization Off",
                    ready = batteryOk,
                    buttonText = "Allow",
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                )
                SetupStatusRow(
                    label = "Accessibility (Screen Control)",
                    ready = a11yOk,
                    buttonText = "Enable",
                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                )
                SetupStatusRow(
                    label = "Notification Access",
                    ready = notifOk,
                    buttonText = "Enable",
                    onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                )
                SetupStatusRow(
                    label = "API Key Configured ($configuredCount/5)",
                    ready = configuredCount > 0,
                    buttonText = "Open API",
                    onClick = onOpenApiTab
                )
            }
        }

        item {
            PikaCard {
                ToggleRow("Draft Mode (confirm before send)", draftMode) {
                    draftMode = it; storage.draftMode = it
                }
                ToggleRow("Dry-Run Mode (log only)", dryRun) {
                    dryRun = it; storage.dryRunMode = it
                }
                ToggleRow("Read Messages Aloud", readNotifs) {
                    readNotifs = it; storage.readNotificationsAloud = it
                }
            }
        }

        item {
            PikaCard {
                Text("Last Heard", style = MaterialTheme.typography.labelMedium, color = AccentBlue)
                Text(transcript.ifBlank { "Waiting for voice..." }, color = Color.White)
                Spacer(Modifier.height(8.dp))
                Text("Last Reply", style = MaterialTheme.typography.labelMedium, color = AccentEmerald)
                Text(reply.ifBlank { "—" }, color = Color.White)
                if (lastWakeHeard.isNotBlank()) {
                    Text("Wake Mic Heard: $lastWakeHeard", style = MaterialTheme.typography.bodySmall, color = AccentBlue)
                }
                Text("STT Engine: $lastSttEngine", style = MaterialTheme.typography.labelSmall, color = TextMuted)
            }
        }
    }
}

@Composable
private fun SetupStatusRow(
    label: String,
    ready: Boolean,
    buttonText: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            if (ready) {
                Icon(Icons.Rounded.CheckCircle, null, tint = AccentEmerald, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (ready) AccentEmerald else Color(0xFFE2E8F0)
            )
        }
        if (!ready) {
            TextButton(onClick = onClick) { Text(buttonText, color = AccentBlue) }
        }
    }
}

@Composable
private fun ApiTab(storage: PikaStorage, apiClient: ApiClient) {
    val scope = rememberCoroutineScope()
    var slotIndex by remember { mutableIntStateOf(storage.lastSelectedSlot) }

    var label by remember(slotIndex) { mutableStateOf(storage.getApiSlot(slotIndex).label) }
    var baseUrl by remember(slotIndex) { mutableStateOf(storage.getApiSlot(slotIndex).baseUrl) }
    var apiKey by remember(slotIndex) { mutableStateOf(storage.getApiSlot(slotIndex).apiKey) }
    var model by remember(slotIndex) { mutableStateOf(storage.getApiSlot(slotIndex).model) }
    var enabled by remember(slotIndex) { mutableStateOf(storage.getApiSlot(slotIndex).enabled) }
    var whisperEnabled by remember { mutableStateOf(storage.whisperEnabled) }
    var whisperBaseUrl by remember { mutableStateOf(storage.whisperBaseUrl.ifBlank { "https://api.groq.com/openai/v1" }) }
    var whisperApiKey by remember { mutableStateOf(storage.whisperApiKey) }
    var whisperModel by remember { mutableStateOf(storage.whisperModel.ifBlank { "whisper-large-v3-turbo" }) }
    var whisperFeedback by remember { mutableStateOf("") }

    var fetchedModels by remember(slotIndex) { mutableStateOf<List<String>>(emptyList()) }
    var feedback by remember { mutableStateOf("") }
    var savedBadge by remember { mutableStateOf("Saved ✓") }
    var budgetCapText by remember { mutableStateOf(storage.dailyBudgetCap.toString()) }

    fun persistCurrentSlot() {
        val updated = ApiSlot(slotIndex, label, baseUrl, apiKey, model, enabled)
        val ok = storage.saveApiSlot(updated)
        storage.lastSelectedSlot = slotIndex
        savedBadge = if (ok) "Saved ✓" else "Save failed"
    }

    LaunchedEffect(slotIndex, label, baseUrl, apiKey, model, enabled) {
        persistCurrentSlot()
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items((0 until PikaStorage.MAX_SLOTS).toList()) { idx ->
                    val slot = storage.getApiSlot(idx)
                    val isConfigured = slot.enabled && slot.baseUrl.isNotBlank() && slot.apiKey.isNotBlank() && slot.model.isNotBlank()
                    FilterChip(
                        selected = slotIndex == idx,
                        onClick = {
                            persistCurrentSlot()
                            slotIndex = idx
                            storage.lastSelectedSlot = idx
                        },
                        label = { Text(if (isConfigured) "Slot ${idx + 1} ✓" else "Slot ${idx + 1}") }
                    )
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Slot ${slotIndex + 1} Config", fontWeight = FontWeight.SemiBold, color = Color.White)
                        Text(savedBadge, style = MaterialTheme.typography.labelSmall, color = AccentEmerald)
                    }

                    ToggleRow("Enabled for failover", enabled) { enabled = it; persistCurrentSlot() }
                    OutlinedTextField(
                        value = label, onValueChange = { label = it },
                        label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = baseUrl, onValueChange = { baseUrl = it },
                        label = { Text("Base URL (e.g. https://api.openai.com/v1)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiKey, onValueChange = { apiKey = it },
                        label = { Text("API Key (stored encrypted)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = model, onValueChange = { model = it },
                        label = { Text("Model ID") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            persistCurrentSlot()
                            feedback = "Saved Slot ${slotIndex + 1}."
                        }) { Text("Save") }

                        OutlinedButton(onClick = {
                            persistCurrentSlot()
                            feedback = "Fetching models..."
                            scope.launch {
                                val res = apiClient.fetchModels(baseUrl, apiKey)
                                if (res.isSuccess) {
                                    fetchedModels = res.getOrThrow()
                                    if (model.isBlank() && fetchedModels.isNotEmpty()) {
                                        model = fetchedModels.first()
                                        persistCurrentSlot()
                                    }
                                    feedback = "Found ${fetchedModels.size} models."
                                } else {
                                    feedback = res.exceptionOrNull()?.message ?: "Fetch failed"
                                }
                            }
                        }) { Text("Fetch") }

                        OutlinedButton(onClick = {
                            persistCurrentSlot()
                            feedback = "Testing..."
                            scope.launch {
                                val res = apiClient.testConnection(baseUrl, apiKey, model)
                                feedback = if (res.isSuccess) "Connected: ${res.getOrThrow()}"
                                else res.exceptionOrNull()?.message ?: "Connect failed"
                            }
                        }) { Text("Connect") }
                    }

                    if (feedback.isNotBlank()) {
                        Text(feedback, style = MaterialTheme.typography.bodySmall, color = AccentBlue)
                    }

                    if (fetchedModels.isNotEmpty()) {
                        Text("Pick a model:", fontWeight = FontWeight.SemiBold, color = Color.White)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(fetchedModels.take(30)) { m ->
                                FilterChip(
                                    selected = model == m,
                                    onClick = { model = m; persistCurrentSlot() },
                                    label = { Text(m) }
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            PikaCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = budgetCapText,
                        onValueChange = {
                            val filtered = it.filter { ch -> ch.isDigit() }
                            budgetCapText = filtered
                            filtered.toIntOrNull()?.let { cap -> if (cap >= 1) storage.dailyBudgetCap = cap }
                        },
                        label = { Text("Daily API cap") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        val cap = budgetCapText.toIntOrNull() ?: 50
                        storage.dailyBudgetCap = cap
                        feedback = "Daily budget cap set to $cap."
                    }) { Text("Set") }
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Groq / OpenAI Whisper STT (Optional)", fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text(
                        "Faster Bangla, English & Banglish accuracy. Auto-falls back to Android STT.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                    ToggleRow("Enable Whisper STT", whisperEnabled) {
                        whisperEnabled = it
                        storage.whisperEnabled = it
                    }
                    OutlinedTextField(
                        value = whisperBaseUrl,
                        onValueChange = { whisperBaseUrl = it },
                        label = { Text("Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = whisperApiKey,
                        onValueChange = { whisperApiKey = it },
                        label = { Text("API Key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = whisperModel,
                        onValueChange = { whisperModel = it },
                        label = { Text("Model") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            storage.whisperEnabled = whisperEnabled
                            storage.whisperBaseUrl = whisperBaseUrl
                            storage.whisperApiKey = whisperApiKey
                            storage.whisperModel = whisperModel
                            whisperFeedback = "Saved Whisper settings."
                        }) { Text("Save Whisper") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                whisperFeedback = apiClient.testWhisperConnection(whisperBaseUrl, whisperApiKey, whisperModel)
                                    .fold({ it }, { "Failed: ${it.message}" })
                            }
                        }) { Text("Test Whisper") }
                    }
                    if (whisperFeedback.isNotBlank()) {
                        Text(whisperFeedback, style = MaterialTheme.typography.bodySmall, color = AccentBlue)
                    }
                }
            }
        }
    }
}

@Composable
private fun StyleTab(storage: PikaStorage) {
    val scope = rememberCoroutineScope()
    var langMode by remember { mutableStateOf(storage.replyLanguageMode) }
    var sampleText by remember { mutableStateOf("") }
    var sampleSender by remember { mutableStateOf("") }
    var contactName by remember { mutableStateOf("") }
    var contactNote by remember { mutableStateOf("") }
    var examples by remember { mutableStateOf<List<StyleExampleEntity>>(emptyList()) }
    var notes by remember { mutableStateOf<List<ContactNoteEntity>>(emptyList()) }

    fun refresh() {
        scope.launch {
            examples = storage.getStyleExamples(50)
            notes = storage.getAllContactNotes()
        }
    }
    LaunchedEffect(Unit) { refresh() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PikaCard {
                Text("Reply Language Mode", fontWeight = FontWeight.SemiBold, color = Color.White)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf("auto", "bn", "en", "banglish")) { mode ->
                        FilterChip(
                            selected = langMode == mode,
                            onClick = { langMode = mode; storage.replyLanguageMode = mode },
                            label = { Text(mode) }
                        )
                    }
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Add Style Example (${examples.size}/50)", fontWeight = FontWeight.SemiBold, color = Color.White)
                    OutlinedTextField(
                        value = sampleSender, onValueChange = { sampleSender = it },
                        label = { Text("Context / recipient (optional)") }, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = sampleText, onValueChange = { sampleText = it },
                        label = { Text("Your past reply") }, modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        if (sampleText.isNotBlank()) {
                            scope.launch {
                                val detected = ActionGuard.detectScriptLanguage(sampleText)
                                storage.addStyleExample(detected, sampleSender, sampleText)
                                sampleText = ""; sampleSender = ""; refresh()
                            }
                        }
                    }) { Text("Save Example") }
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Add Per-Contact Note", fontWeight = FontWeight.SemiBold, color = Color.White)
                    OutlinedTextField(
                        value = contactName, onValueChange = { contactName = it },
                        label = { Text("Contact name") }, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = contactNote, onValueChange = { contactNote = it },
                        label = { Text("Tone / relationship note") }, modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        if (contactName.isNotBlank() && contactNote.isNotBlank()) {
                            scope.launch {
                                storage.saveContactNote(contactName, contactNote, langMode)
                                contactName = ""; contactNote = ""; refresh()
                            }
                        }
                    }) { Text("Save Note") }
                }
            }
        }

        items(examples, key = { it.id }) { ex ->
            PikaCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("[${ex.language}] ${ex.senderName}", style = MaterialTheme.typography.labelSmall, color = AccentBlue)
                        Text(ex.sampleText, style = MaterialTheme.typography.bodySmall, color = Color.White)
                    }
                    TextButton(onClick = { scope.launch { storage.deleteStyleExample(ex.id); refresh() } }) {
                        Text("Del", color = AccentAmber)
                    }
                }
            }
        }

        items(notes, key = { it.contactKey }) { n ->
            PikaCard {
                Text("${n.displayName} (${n.preferredLanguage})", fontWeight = FontWeight.SemiBold, color = Color.White)
                Text(n.note, style = MaterialTheme.typography.bodySmall, color = TextMuted)
            }
        }
    }
}

@Composable
private fun SafetyTab(storage: PikaStorage) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wakeWord by remember { mutableStateOf(storage.wakeWord) }
    var sensitivity by remember { mutableFloatStateOf(storage.wakeSensitivity) }
    var enrollCount by remember { mutableIntStateOf(storage.enrollmentSamples) }
    var speakerCheck by remember { mutableStateOf(storage.speakerCheckEnabled) }
    var pin by remember { mutableStateOf(storage.unlockPin) }
    var passphrase by remember { mutableStateOf(storage.unlockPassphrase) }
    var logs by remember { mutableStateOf<List<ActionLogEntity>>(emptyList()) }
    var savedMsg by remember { mutableStateOf("") }
    val v2Prefs = remember { context.getSharedPreferences(VoiceService.V2_PREFS, Context.MODE_PRIVATE) }
    var bubbleEnabled by remember { mutableStateOf(v2Prefs.getBoolean(VoiceService.KEY_BUBBLE_ENABLED, true)) }
    var lowBatteryGuard by remember { mutableStateOf(storage.lowBatteryGuard) }
    var ttsRate by remember { mutableFloatStateOf(v2Prefs.getFloat(VoiceService.KEY_TTS_RATE, 1.10f)) }
    var macros by remember { mutableStateOf<List<MacroEntity>>(emptyList()) }

    fun refreshLogs() { scope.launch { logs = storage.getRecentLogs(60) } }
    LaunchedEffect(Unit) { refreshLogs() }
    LaunchedEffect(Unit) { macros = storage.getAllMacros() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Wake Word & Calibration", fontWeight = FontWeight.SemiBold, color = Color.White)
                    OutlinedTextField(
                        value = wakeWord,
                        onValueChange = { wakeWord = it },
                        label = { Text("Wake word (e.g. pika)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Sensitivity: ${(sensitivity * 100).toInt()}%", color = TextMuted)
                    Slider(value = sensitivity, onValueChange = { sensitivity = it }, valueRange = 0.1f..1.0f)
                    ToggleRow("Speaker check (optional)", speakerCheck) { speakerCheck = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            if (enrollCount < 10) {
                                enrollCount++
                                storage.enrollmentSamples = enrollCount
                            }
                        }) { Text("Sample ($enrollCount/10)") }
                        Button(onClick = {
                            storage.wakeWord = wakeWord
                            storage.wakeSensitivity = sensitivity
                            storage.speakerCheckEnabled = speakerCheck
                            context.startService(Intent(context, VoiceService::class.java).apply {
                                action = VoiceService.ACTION_RELOAD_WAKE
                            })
                            savedMsg = "Wake word updated to '${storage.wakeWord}'."
                        }) { Text("Save") }
                    }
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Lock Screen Secrets (Local Encrypted Only)", fontWeight = FontWeight.SemiBold, color = Color.White)
                    OutlinedTextField(
                        value = pin,
                        onValueChange = {
                            val clean = it.filter { c -> c.isDigit() }
                            pin = clean; storage.unlockPin = clean
                        },
                        label = { Text("Device PIN (never sent to API)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it; storage.unlockPassphrase = it },
                        label = { Text("Spoken unlock passphrase") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        storage.unlockPin = pin
                        storage.unlockPassphrase = passphrase
                        savedMsg = "Unlock settings saved securely."
                    }) { Text("Save Secrets") }
                    if (savedMsg.isNotBlank()) Text(savedMsg, style = MaterialTheme.typography.bodySmall, color = AccentEmerald)
                }
            }
        }

        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Pika v2 Controls", fontWeight = FontWeight.SemiBold, color = Color.White)
                    ToggleRow("Floating Pika Bubble", bubbleEnabled) {
                        bubbleEnabled = it
                        v2Prefs.edit().putBoolean(VoiceService.KEY_BUBBLE_ENABLED, it).apply()
                        try {
                            context.startService(Intent(context, VoiceService::class.java).apply {
                                action = VoiceService.ACTION_UPDATE_BUBBLE
                            })
                        } catch (_: Exception) {}
                    }
                    if (!Settings.canDrawOverlays(context)) {
                        OutlinedButton(onClick = {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }) { Text("Grant Overlay Permission") }
                    }
                    ToggleRow("Low-Battery Guard (<15%)", lowBatteryGuard) {
                        lowBatteryGuard = it
                        storage.lowBatteryGuard = it
                    }
                    Text(
                        "Speech Speed: ${String.format(Locale.US, "%.2fx", ttsRate)}",
                        color = TextMuted
                    )
                    Slider(
                        value = ttsRate,
                        onValueChange = { ttsRate = it },
                        valueRange = 0.7f..1.5f,
                        onValueChangeFinished = {
                            v2Prefs.edit().putFloat(VoiceService.KEY_TTS_RATE, ttsRate).apply()
                            try {
                                context.startService(Intent(context, VoiceService::class.java).apply {
                                    action = VoiceService.ACTION_APPLY_TTS
                                })
                            } catch (_: Exception) {}
                        }
                    )
                    OutlinedButton(onClick = {
                        try {
                            context.startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
                        } catch (_: Exception) {}
                    }) { Text("Install / Update Bangla Voice (bn-BD)") }
                }
            }
        }

        item {
            Text("Saved Shortcuts (${macros.size})", fontWeight = FontWeight.SemiBold, color = Color.White)
        }

        items(macros, key = { it.normalizedCommand }) { macro ->
            PikaCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(macro.normalizedCommand, style = MaterialTheme.typography.bodySmall, color = Color.White)
                        Text("Used ${macro.successCount}x", style = MaterialTheme.typography.labelSmall, color = TextMuted)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            storage.deleteMacro(macro.normalizedCommand)
                            macros = storage.getAllMacros()
                        }
                    }) { Text("Delete", color = AccentAmber) }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Action Log (${logs.size})", fontWeight = FontWeight.SemiBold, color = Color.White)
                TextButton(onClick = { scope.launch { storage.clearLogs(); refreshLogs() } }) {
                    Text("Clear", color = AccentAmber)
                }
            }
        }

        items(logs, key = { it.id }) { log ->
            PikaCard {
                val color = when {
                    log.blocked -> AccentAmber
                    log.dryRun -> AccentBlue
                    else -> AccentEmerald
                }
                val tag = when {
                    log.blocked -> "BLOCKED"
                    log.dryRun -> "DRY-RUN"
                    else -> "OK"
                }
                Text("${log.category} [$tag]", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = color)
                Text(log.detail, style = MaterialTheme.typography.bodySmall, color = Color.White)
            }
        }
    }
}

@Composable
private fun PhoneSetupTab() {
    val context = LocalContext.current
    val brand = Build.MANUFACTURER.lowercase(Locale.ROOT)
    val oemTip = when {
        brand.contains("tecno") || brand.contains("infinix") || brand.contains("itel") ->
            "Detected HiOS/XOS: Open Phone Master → App Management → Auto-start Management → enable Pika, and lock Pika in Recents."
        brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
            "Detected MIUI/HyperOS: App Info → Autostart ON, Battery Saver → No restrictions, and lock Pika in Recents."
        brand.contains("samsung") ->
            "Detected Samsung One UI: App Info → Battery → Unrestricted, and add Pika to Never sleeping apps."
        brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ->
            "Detected ColorOS/OxygenOS: App Info → Battery Usage → Allow background activity & Auto-launch."
        brand.contains("vivo") ->
            "Detected FuntouchOS: App Info → Battery → High background power consumption ON, and allow Autostart."
        else ->
            "Standard Android: Turn off Battery Optimization for Pika and enable Accessibility & Notification Access below."
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PikaCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Universal Phone Setup (${Build.MANUFACTURER.uppercase(Locale.ROOT)} • Android ${Build.VERSION.RELEASE})",
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(oemTip, style = MaterialTheme.typography.bodySmall, color = TextMuted)
                    Spacer(Modifier.height(4.dp))
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val pm = context.getSystemService(PowerManager::class.java)
                            val intent = if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                            } else {
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            }
                            context.startActivity(intent)
                        }
                    ) { Text("Disable Battery Optimization") }

                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            context.startActivity(intent)
                        }
                    ) { Text("Open App Info / Auto-Start") }

                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    ) { Text("Open Accessibility Settings") }

                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                    ) { Text("Open Notification Access") }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Color.White)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
