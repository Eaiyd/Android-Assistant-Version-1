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
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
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

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val storage = PikaStorage(this)
        val apiClient = ApiClient(storage)
        setContent {
            MaterialTheme {
                PikaApp(storage = storage, apiClient = apiClient)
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

@Composable
private fun PikaApp(storage: PikaStorage, apiClient: ApiClient) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Home", "API", "Style", "Safety", "HiOS")

    // Automatically ask for all missing runtime permissions when the app opens.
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
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { index, title ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Text(title.take(1), fontWeight = FontWeight.Bold) },
                        label = { Text(title) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_foreground),
                    contentDescription = "Pika logo",
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Pika Agent",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    val configured = storage.getConfiguredSlotCount()
                    Text(
                        text = if (configured > 0) "$configured API slot(s) configured" else "API not configured yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (configured > 0) Color(0xFF15803D) else Color(0xFFB45309)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            when (selectedTab) {
                0 -> HomeTab(storage, onOpenApiTab = { selectedTab = 1 })
                1 -> ApiTab(storage, apiClient)
                2 -> StyleTab(storage)
                3 -> SafetyTab(storage)
                4 -> HiOsTab()
            }
        }
    }
}

@Composable
private fun HomeTab(storage: PikaStorage, onOpenApiTab: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var status by remember { mutableStateOf(VoiceService.statusText) }
    var transcript by remember { mutableStateOf(VoiceService.lastTranscript) }
    var reply by remember { mutableStateOf(VoiceService.lastReply) }
    var draftMode by remember { mutableStateOf(storage.draftMode) }
    var dryRun by remember { mutableStateOf(storage.dryRunMode) }
    var readNotifs by remember { mutableStateOf(storage.readNotificationsAloud) }
    var usage by remember { mutableIntStateOf(storage.getDailyApiUsage()) }
    var configuredCount by remember { mutableIntStateOf(storage.getConfiguredSlotCount()) }

    var missingPermsCount by remember { mutableIntStateOf(missingRuntimePermissions(context).size) }
    var batteryOk by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var a11yOk by remember { mutableStateOf(isAccessibilityEnabled(context)) }
    var notifOk by remember { mutableStateOf(isNotificationListenerEnabled(context)) }

    fun refreshPermissions() {
        missingPermsCount = missingRuntimePermissions(context).size
        batteryOk = isIgnoringBatteryOptimizations(context)
        a11yOk = isAccessibilityEnabled(context)
        notifOk = isNotificationListenerEnabled(context)
        configuredCount = storage.getConfiguredSlotCount()
        usage = storage.getDailyApiUsage()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        while (true) {
            status = VoiceService.statusText
            transcript = VoiceService.lastTranscript
            reply = VoiceService.lastReply
            usage = storage.getDailyApiUsage()
            delay(1000L)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshPermissions() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Service Status", fontWeight = FontWeight.SemiBold)
                    Text(status, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    Text("Daily API calls: $usage / ${storage.dailyBudgetCap}")
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val intent = Intent(context, VoiceService::class.java)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                context.startForegroundService(intent)
                            } else {
                                context.startService(intent)
                            }
                        }) { Text("Start") }

                        OutlinedButton(onClick = {
                            val intent = Intent(context, VoiceService::class.java).apply {
                                action = VoiceService.ACTION_LISTEN_NOW
                            }
                            context.startService(intent)
                        }) { Text("Listen Now") }

                        OutlinedButton(onClick = {
                            val intent = Intent(context, VoiceService::class.java).apply {
                                action = VoiceService.ACTION_STOP_SERVICE
                            }
                            context.startService(intent)
                        }) { Text("Stop") }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Setup Checklist", fontWeight = FontWeight.SemiBold)

                    SetupStatusRow(
                        label = "Mic / Call / Contacts / Notif",
                        ready = missingPermsCount == 0,
                        buttonText = "Allow",
                        onClick = {
                            val missing = missingRuntimePermissions(context)
                            if (missing.isNotEmpty()) {
                                permLauncher.launch(missing.toTypedArray())
                            }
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
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    ToggleRow("Draft Mode (confirm before send)", draftMode) {
                        draftMode = it
                        storage.draftMode = it
                    }
                    ToggleRow("Dry-Run Mode (log only, no actions)", dryRun) {
                        dryRun = it
                        storage.dryRunMode = it
                    }
                    ToggleRow("Read Messages Aloud", readNotifs) {
                        readNotifs = it
                        storage.readNotificationsAloud = it
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Last Heard", fontWeight = FontWeight.SemiBold)
                    Text(transcript.ifBlank { "—" })
                    Spacer(Modifier.height(6.dp))
                    Text("Last Reply", fontWeight = FontWeight.SemiBold)
                    Text(reply.ifBlank { "—" })
                }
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
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = if (ready) "✓ $label" else "• $label",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = if (ready) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurface
        )
        if (!ready) {
            TextButton(onClick = onClick) { Text(buttonText) }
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

    var fetchedModels by remember(slotIndex) { mutableStateOf<List<String>>(emptyList()) }
    var feedback by remember { mutableStateOf("") }
    var savedBadge by remember { mutableStateOf("Saved") }
    var budgetCapText by remember { mutableStateOf(storage.dailyBudgetCap.toString()) }

    fun persistCurrentSlot() {
        val updated = ApiSlot(slotIndex, label, baseUrl, apiKey, model, enabled)
        val ok = storage.saveApiSlot(updated)
        storage.lastSelectedSlot = slotIndex
        savedBadge = if (ok) "Saved ✓" else "Save failed"
    }

    // Automatically persist whenever any field changes so config is never lost when leaving the tab or app.
    LaunchedEffect(slotIndex, label, baseUrl, apiKey, model, enabled) {
        persistCurrentSlot()
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Slot ${slotIndex + 1} Config", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = savedBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF15803D)
                        )
                    }

                    ToggleRow("Enabled for failover", enabled) {
                        enabled = it
                        persistCurrentSlot()
                    }
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("Label") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL (e.g. https://api.openai.com/v1)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("API Key (stored encrypted)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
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
                        }) { Text("Fetch Models") }

                        OutlinedButton(onClick = {
                            persistCurrentSlot()
                            feedback = "Testing connection..."
                            scope.launch {
                                val res = apiClient.testConnection(baseUrl, apiKey, model)
                                feedback = if (res.isSuccess) {
                                    "Connected: ${res.getOrThrow()}"
                                } else {
                                    res.exceptionOrNull()?.message ?: "Connect failed"
                                }
                            }
                        }) { Text("Connect") }
                    }

                    if (feedback.isNotBlank()) {
                        Text(feedback, style = MaterialTheme.typography.bodySmall)
                    }

                    if (fetchedModels.isNotEmpty()) {
                        Text("Pick a model:", fontWeight = FontWeight.SemiBold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(fetchedModels.take(30)) { m ->
                                FilterChip(
                                    selected = model == m,
                                    onClick = {
                                        model = m
                                        persistCurrentSlot()
                                    },
                                    label = { Text(m) }
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = budgetCapText,
                        onValueChange = {
                            val filtered = it.filter { ch -> ch.isDigit() }
                            budgetCapText = filtered
                            filtered.toIntOrNull()?.let { cap ->
                                if (cap >= 1) storage.dailyBudgetCap = cap
                            }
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

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Reply Language Mode", fontWeight = FontWeight.SemiBold)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(listOf("auto", "bn", "en", "banglish")) { mode ->
                            FilterChip(
                                selected = langMode == mode,
                                onClick = {
                                    langMode = mode
                                    storage.replyLanguageMode = mode
                                },
                                label = { Text(mode) }
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Add Style Example (${examples.size}/50)", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = sampleSender,
                        onValueChange = { sampleSender = it },
                        label = { Text("Context / recipient (optional)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = sampleText,
                        onValueChange = { sampleText = it },
                        label = { Text("Your past reply") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        if (sampleText.isNotBlank()) {
                            scope.launch {
                                val detected = ActionGuard.detectScriptLanguage(sampleText)
                                storage.addStyleExample(detected, sampleSender, sampleText)
                                sampleText = ""
                                sampleSender = ""
                                refresh()
                            }
                        }
                    }) { Text("Save Example") }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Add Per-Contact Note", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = contactName,
                        onValueChange = { contactName = it },
                        label = { Text("Contact name") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = contactNote,
                        onValueChange = { contactNote = it },
                        label = { Text("Tone/relationship note") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        if (contactName.isNotBlank() && contactNote.isNotBlank()) {
                            scope.launch {
                                storage.saveContactNote(contactName, contactNote, langMode)
                                contactName = ""
                                contactNote = ""
                                refresh()
                            }
                        }
                    }) { Text("Save Contact Note") }
                }
            }
        }

        items(examples, key = { it.id }) { ex ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("[${ex.language}] ${ex.senderName}", style = MaterialTheme.typography.labelSmall)
                        Text(ex.sampleText, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            storage.deleteStyleExample(ex.id)
                            refresh()
                        }
                    }) { Text("Del") }
                }
            }
        }

        items(notes, key = { it.contactKey }) { n ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text("${n.displayName} (${n.preferredLanguage})", fontWeight = FontWeight.SemiBold)
                    Text(n.note, style = MaterialTheme.typography.bodySmall)
                }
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

    fun refreshLogs() {
        scope.launch { logs = storage.getRecentLogs(60) }
    }
    LaunchedEffect(Unit) { refreshLogs() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Wake Word & Enrollment", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = wakeWord,
                        onValueChange = { wakeWord = it },
                        label = { Text("Wake word") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Sensitivity: ${(sensitivity * 100).toInt()}%")
                    Slider(value = sensitivity, onValueChange = { sensitivity = it }, valueRange = 0.1f..1.0f)
                    ToggleRow("Speaker check (optional)", speakerCheck) { speakerCheck = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            if (enrollCount < 10) {
                                enrollCount++
                                storage.enrollmentSamples = enrollCount
                            }
                        }) { Text("Record Sample ($enrollCount/10)") }
                        Button(onClick = {
                            storage.wakeWord = wakeWord
                            storage.wakeSensitivity = sensitivity
                            storage.speakerCheckEnabled = speakerCheck
                            context.startService(Intent(context, VoiceService::class.java).apply {
                                action = VoiceService.ACTION_RELOAD_WAKE
                            })
                            savedMsg = "Wake word updated."
                        }) { Text("Save") }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Lock Screen Secrets (Local Encrypted Only)", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = pin,
                        onValueChange = {
                            val clean = it.filter { c -> c.isDigit() }
                            pin = clean
                            storage.unlockPin = clean
                        },
                        label = { Text("Device PIN (never sent to API)") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            storage.unlockPassphrase = it
                        },
                        label = { Text("Spoken unlock passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = {
                        storage.unlockPin = pin
                        storage.unlockPassphrase = passphrase
                        savedMsg = "Unlock settings saved securely."
                    }) { Text("Save Unlock Secrets") }
                    if (savedMsg.isNotBlank()) Text(savedMsg, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Action Log (${logs.size})", fontWeight = FontWeight.SemiBold)
                TextButton(onClick = {
                    scope.launch {
                        storage.clearLogs()
                        refreshLogs()
                    }
                }) { Text("Clear") }
            }
        }

        items(logs, key = { it.id }) { log ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    val tag = when {
                        log.blocked -> "BLOCKED"
                        log.dryRun -> "DRY-RUN"
                        else -> "OK"
                    }
                    Text("${log.category} [$tag]", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    Text(log.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun HiOsTab() {
    val context = LocalContext.current
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tecno Camon 16 (HiOS) Survival Guide", fontWeight = FontWeight.Bold)
                    Text(
                        "1. Disable Battery Optimization for Pika.\n" +
                            "2. Enable Auto-start in Phone Master / HiOS App Management.\n" +
                            "3. Lock Pika in the Recents screen so HiOS doesn't kill it.\n" +
                            "4. Turn on Pika Screen Control in Accessibility.\n" +
                            "5. Turn on Pika Notification Reader in Notification Access.",
                        style = MaterialTheme.typography.bodyMedium
                    )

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
                    ) { Text("Open Battery Optimization") }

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
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
