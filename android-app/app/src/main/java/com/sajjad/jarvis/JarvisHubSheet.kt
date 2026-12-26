package com.sajjad.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * OpenJarvis Control Center — quick permissions, API keys, HUD controls, protocols, and memory.
 *
 * Provides quick controls for:
 * 1. Always-On Permissions + Eye toggle
 * 2. Multi-Key API Pool (Add / Remove / Provider / Status / Latency)
 * 3. Live Overlays & SFX (Dynamic Island, Arc-Reactor, SFX Mute, Spotlight Preview)
 * 4. One-Tap Protocols (Focus, Stealth, Morning Briefing)
 * 5. Wake-on-LAN PC Profile (MAC, Broadcast IP, Save, Wake Now)
 * 6. Local Long-Term Memory (Add, List, Delete)
 */
@Composable
fun JarvisHubDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var testingKeyId by remember { mutableStateOf<String?>(null) }

    val accOn = JarvisAccessibilityService.instance != null
    val overlayOn = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    val micOn = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val notifOn = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    val camOn = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    var alwaysOnEye by remember { mutableStateOf(AlwaysOnScreenContext.isAlwaysOnEyeEnabled) }
    var islandEnabled by remember { mutableStateOf(DynamicIslandOverlay.getCurrentState() != DynamicIslandOverlay.IslandState.IDLE) }
    var reactorEnabled by remember { mutableStateOf(false) }
    var sfxMuted by remember { mutableStateOf(JarvisSfxEngine.isMuted) }
    var hubStatusBanner by remember { mutableStateOf<String?>(null) }

    // 4-Role AI Pipeline state (v9.0.0 — optional per-role overrides inheriting primary)
    var showRolePipeline by remember { mutableStateOf(false) }
    var expandedRoleId by remember { mutableStateOf<String?>(null) }
    var roleSlots by remember { mutableStateOf(AgentRoleConfig.loadAllSlots(context)) }
    val primaryCfgForUi = remember {
        val cfg = ServerConfig.loadDirectLlmConfig(context)
        RoleSlotConfig(cfg.provider, cfg.apiKey, cfg.model, cfg.customBaseUrl)
    }

    // Multi-Key Pool state
    var poolKeys by remember { mutableStateOf(ApiKeyPool.listKeys(context)) }
    var newKeyProvider by remember { mutableStateOf("google_ai") }
    var newKeyLabel by remember { mutableStateOf("") }
    var newKeyValue by remember { mutableStateOf("") }

    // Wake-on-LAN state
    val initialWol = remember { WakeOnLanHelper.loadProfile(context) }
    var wolMac by remember { mutableStateOf(initialWol?.macAddress ?: "") }
    var wolBroadcast by remember { mutableStateOf(initialWol?.broadcastIp ?: WakeOnLanHelper.DEFAULT_BROADCAST_IP) }

    // Local Memory state
    var memoryItems by remember { mutableStateOf(JarvisMemoryStore.recall("", context)) }
    var newMemoryText by remember { mutableStateOf("") }
    var learnedApps by remember {
        JarvisUserMemory.load(context)
        mutableStateOf(JarvisUserMemory.getPreferredAppsSnapshot())
    }
    var learnedPeople by remember { mutableStateOf(JarvisUserMemory.getRelationshipsSnapshot()) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = Color(0xFF00E5FF),
        unfocusedBorderColor = Color(0xFF28415E),
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White,
        focusedLabelColor = Color(0xFF00E5FF),
        unfocusedLabelColor = Color(0xFF8CA4BE)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0B1422),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "J.A.R.V.I.S. Control Hub",
                    color = Color(0xFF00E5FF),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = UnifiedAgentBrain.formatVisionStatusBadge(accOn),
                    color = Color(0xFF2EE59D),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                hubStatusBanner?.let { banner ->
                    Text(
                        text = banner,
                        color = Color(0xFF2EE59D),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF102A28), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    )
                }

                // 1. Live Overlays & SFX Controls
                HubSectionCard("Live Overlays & SFX") {
                    HubSwitchRow("Dynamic Island Pill", islandEnabled) { enabled ->
                        islandEnabled = enabled
                        if (enabled) {
                            DynamicIslandOverlay.show(context, DynamicIslandOverlay.IslandState.LISTENING, "Dynamic Island Ready")
                        } else {
                            DynamicIslandOverlay.hide()
                        }
                    }
                    HubSwitchRow("Arc-Reactor Ring + Diagnostics", reactorEnabled) { enabled ->
                        reactorEnabled = enabled
                        if (enabled) {
                            ArcReactorOverlay.show(context, showDiagnostics = true, status = "ONLINE")
                        } else {
                            ArcReactorOverlay.hide()
                        }
                    }
                    HubSwitchRow("Mute Jarvis Chimes (SFX)", sfxMuted) { muted ->
                        sfxMuted = muted
                        JarvisSfxEngine.isMuted = muted
                        if (!muted) JarvisSfxEngine.playActionDoneChime()
                    }
                    Button(
                        onClick = {
                            JarvisSfxEngine.playActionDoneChime()
                            SpotlightAnswerOverlay.show(
                                context = context,
                                question = "OpenJarvis Quick Status",
                                answer = "Dynamic Island, Arc-Reactor HUD, API Key Pool, Protocols, Wake-on-LAN, Memory, and Swarm agents are ready to use."
                            )
                            hubStatusBanner = "Spotlight Answer Card displayed over screen."
                        },
                        modifier = Modifier.fillMaxWidth().height(36.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E7490)),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Preview Spotlight Card", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                // 2. Quick Protocols
                HubSectionCard("Quick Protocols") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ProtocolChip("Focus", Modifier.weight(1f)) {
                            hubStatusBanner = ProtocolManager.execute(context, ProtocolManager.ProtocolKind.FOCUS, isFa = false)
                        }
                        ProtocolChip("Stealth", Modifier.weight(1f)) {
                            hubStatusBanner = ProtocolManager.execute(context, ProtocolManager.ProtocolKind.STEALTH, isFa = false)
                            sfxMuted = JarvisSfxEngine.isMuted
                        }
                        ProtocolChip("Briefing", Modifier.weight(1f)) {
                            val report = ProtocolManager.execute(context, ProtocolManager.ProtocolKind.MORNING_BRIEFING, isFa = false)
                            hubStatusBanner = report
                            SpotlightAnswerOverlay.show(context, "Morning Briefing", report)
                        }
                    }
                }

                // 3. Multi-Key API Pool (Full Add/Remove Form)
                HubSectionCard("Multi-Key API Pool (${poolKeys.size} saved)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf("google_ai" to "Google", "openrouter" to "OR", "groq" to "Groq", "custom" to "Custom").forEach { (id, label) ->
                            val selected = newKeyProvider == id
                            Button(
                                onClick = { newKeyProvider = id },
                                modifier = Modifier.weight(1f).height(30.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selected) Color(0xFF00E5FF) else Color(0xFF15263B)
                                ),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = if (selected) Color(0xFF04101B) else Color(0xFFB7CAE0),
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = newKeyLabel,
                        onValueChange = { newKeyLabel = it },
                        label = { Text("Label (e.g. Fast Key #1)", fontSize = 10.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newKeyValue,
                        onValueChange = { newKeyValue = it },
                        label = { Text("API Key", fontSize = 10.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val trimmed = newKeyValue.trim()
                            if (trimmed.isNotEmpty()) {
                                ApiKeyPool.addKey(
                                    provider = newKeyProvider,
                                    label = newKeyLabel.trim().ifBlank { "$newKeyProvider key" },
                                    apiKey = trimmed,
                                    context = context
                                )
                                poolKeys = ApiKeyPool.listKeys(context)
                                newKeyLabel = ""
                                newKeyValue = ""
                                JarvisSfxEngine.playActionDoneChime()
                                hubStatusBanner = "Added API key to pool (${poolKeys.size} total)."
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("+ Add Key to Pool", color = Color(0xFF04101B), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    poolKeys.forEach { entry ->
                        val masked = if (entry.apiKey.length > 8) "${entry.apiKey.take(4)}…${entry.apiKey.takeLast(4)}" else "••••"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0F1D30), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${entry.label} (${entry.provider})", color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                                Text("$masked • ${entry.statusBadge()} • ${entry.avgLatencyMs}ms", color = if (entry.isHealthy()) Color(0xFF2EE59D) else Color(0xFFFFB74D), fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                                if (entry.lastModel.isNotBlank() || entry.lastErrorMsg.isNotBlank()) {
                                    val detail = if (entry.lastErrorCode != 0) "HTTP ${entry.lastErrorCode} • ${entry.lastModel} • ${entry.lastErrorMsg}" else "OK • ${entry.lastModel}"
                                    Text(detail.take(72), color = if (entry.lastErrorCode == 0) Color(0xFF8CE9C0) else Color(0xFFFCA5A5), fontSize = 8.5.sp, fontFamily = FontFamily.Monospace)
                                }
                            }
                            TextButton(
                                enabled = testingKeyId != entry.id,
                                onClick = {
                                    testingKeyId = entry.id
                                    scope.launch {
                                        val probe = withContext(Dispatchers.IO) {
                                            DirectLlmClient.probeKeyConnection(
                                                provider = entry.provider,
                                                apiKey = entry.apiKey,
                                                baseUrl = entry.baseUrl
                                            )
                                        }
                                        ApiKeyPool.recordProbeResult(
                                            id = entry.id,
                                            ok = probe.ok,
                                            httpCode = probe.httpCode,
                                            model = probe.model,
                                            latencyMs = probe.latencyMs,
                                            errorMsg = probe.errorMessage,
                                            context = context
                                        )
                                        poolKeys = ApiKeyPool.listKeys(context)
                                        testingKeyId = null
                                        hubStatusBanner = if (probe.ok) {
                                            "OK • ${probe.provider} • ${probe.model} • ${probe.latencyMs}ms"
                                        } else {
                                            "HTTP ${probe.httpCode} • ${probe.model} • ${probe.latencyMs}ms • ${probe.errorMessage.take(60)}"
                                        }
                                    }
                                }
                            ) {
                                Text(if (testingKeyId == entry.id) "..." else "Test", color = Color(0xFF00E5FF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            TextButton(onClick = {
                                ApiKeyPool.removeKey(entry.id, context)
                                poolKeys = ApiKeyPool.listKeys(context)
                            }) {
                                Text("×", color = Color(0xFFF87171), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // 4. Wake-on-LAN PC Profile
                HubSectionCard("Wake-on-LAN PC Control") {
                    OutlinedTextField(
                        value = wolMac,
                        onValueChange = { wolMac = it },
                        label = { Text("MAC (AA:BB:CC:DD:EE:FF)", fontSize = 10.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = wolBroadcast,
                        onValueChange = { wolBroadcast = it },
                        label = { Text("Broadcast IP", fontSize = 10.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = {
                                if (WakeOnLanHelper.isValidMac(wolMac)) {
                                    WakeOnLanHelper.saveProfile(context, WakeOnLanHelper.PcProfile(wolMac.trim(), wolBroadcast.trim()))
                                    hubStatusBanner = "Saved PC profile: ${wolMac.trim()}"
                                } else {
                                    hubStatusBanner = "Invalid MAC format (use AA:BB:CC:DD:EE:FF)."
                                }
                            },
                            modifier = Modifier.weight(1f).height(34.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A5F)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Save PC", color = Color.White, fontSize = 11.sp)
                        }
                        Button(
                            onClick = {
                                val prof = WakeOnLanHelper.loadProfile(context)
                                    ?: if (WakeOnLanHelper.isValidMac(wolMac)) WakeOnLanHelper.PcProfile(wolMac.trim(), wolBroadcast.trim()) else null
                                if (prof != null) {
                                    val sent = WakeOnLanHelper.sendMagicPacket(prof)
                                    hubStatusBanner = if (sent) "Wake-on-LAN packet sent!" else "Failed to send UDP packet."
                                } else {
                                    hubStatusBanner = "Enter a valid MAC address first."
                                }
                            },
                            modifier = Modifier.weight(1f).height(34.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Wake PC", color = Color(0xFF04101B), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // 5. Local Long-Term Memory
                HubSectionCard("Local Memory (${memoryItems.size})") {
                    OutlinedTextField(
                        value = newMemoryText,
                        onValueChange = { newMemoryText = it },
                        label = { Text("Note to remember locally", fontSize = 10.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            if (newMemoryText.trim().isNotEmpty()) {
                                JarvisMemoryStore.remember(newMemoryText.trim(), context)
                                memoryItems = JarvisMemoryStore.recall("", context)
                                newMemoryText = ""
                                hubStatusBanner = "Saved to local encrypted memory."
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A5F)),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Save Memory", color = Color.White, fontSize = 11.sp)
                    }
                    memoryItems.take(5).forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0F1D30), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(item.text, color = Color(0xFFE2E8F0), fontSize = 10.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = {
                                JarvisMemoryStore.forget(item.text, context)
                                memoryItems = JarvisMemoryStore.recall("", context)
                            }) {
                                Text("×", color = Color(0xFFF87171), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // 5b. Learned Preferences & People (v8.0.0)
                HubSectionCard("Learned Preferences (${learnedApps.size + learnedPeople.size})") {
                    if (learnedApps.isEmpty() && learnedPeople.isEmpty()) {
                        Text(
                            "Say 'my music app is Spotify' or 'my boss is Ali' to teach Jarvis.",
                            color = Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    } else {
                        learnedApps.entries.forEach { (cat, app) ->
                            Text("App ($cat): $app", color = Color(0xFFE2E8F0), fontSize = 10.sp)
                        }
                        learnedPeople.entries.forEach { (alias, person) ->
                            Text("Person ($alias): $person", color = Color(0xFFE2E8F0), fontSize = 10.sp)
                        }
                        TextButton(onClick = {
                            JarvisUserMemory.clearAll(context)
                            learnedApps = emptyMap()
                            learnedPeople = emptyMap()
                            hubStatusBanner = "Cleared learned preferences."
                        }) {
                            Text("Clear Learned", color = Color(0xFFF87171), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // 6. Always-On Permissions Quick Check
                HubSectionCard("Always-On Permissions") {
                    HubSwitchRow("Always-On Screen Eye", alwaysOnEye) {
                        alwaysOnEye = it
                        AlwaysOnScreenContext.isAlwaysOnEyeEnabled = it
                    }
                    HubPermRow("Accessibility", accOn) { openHubSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS) }
                    HubPermRow("Overlay (Island / Arc-Reactor)", overlayOn) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            openHubSettings(context, Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                        }
                    }
                    HubPermRow("Microphone", micOn) {
                        openHubSettings(context, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    }
                    HubPermRow("Notifications (Email Reader)", notifOn) {
                        openHubSettings(context, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    }
                    HubPermRow("Camera", camOn) {
                        openHubSettings(context, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    }
                }

                // 6b. 4-Role AI Pipeline (v9.0.0 — optional per-role API Key/Provider/Model; inherits Primary when blank)
                HubSectionCard("4-Role AI Pipeline") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Voice · Planner · Vision · Context",
                            color = Color(0xFF9EB4CA),
                            fontSize = 10.sp
                        )
                        TextButton(onClick = { showRolePipeline = !showRolePipeline }) {
                            Text(
                                text = if (showRolePipeline) "Hide" else "Configure",
                                color = Color(0xFF00E5FF),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (showRolePipeline) {
                        Text(
                            text = "Leave API key blank to inherit your Primary key. Add a separate key to isolate 429 quota or pick a specialized model.",
                            color = Color(0xFF8CA4BE),
                            fontSize = 9.5.sp
                        )
                        AgentRole.values().forEach { role ->
                            val isExpanded = expandedRoleId == role.id
                            val currentSlot = roleSlots[role] ?: RoleSlotConfig()
                            var draftProvider by remember(role.id, currentSlot.provider) { mutableStateOf(currentSlot.provider) }
                            var draftKey by remember(role.id, currentSlot.apiKey) { mutableStateOf(currentSlot.apiKey) }
                            var draftModel by remember(role.id, currentSlot.model) { mutableStateOf(currentSlot.model) }
                            val isCustom = AgentRoleConfig.hasDedicatedSlot(role, roleSlots)

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF0C1A2B), RoundedCornerShape(8.dp))
                                    .border(1.dp, if (isCustom) Color(0xFF00E5FF) else Color(0xFF1F3854), RoundedCornerShape(8.dp))
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(role.displayName, color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = AgentRoleConfig.activeSlotSummary(role, roleSlots, primaryCfgForUi),
                                            color = if (isCustom) Color(0xFF2EE59D) else Color(0xFF8CA4BE),
                                            fontSize = 9.sp
                                        )
                                    }
                                    TextButton(onClick = { expandedRoleId = if (isExpanded) null else role.id }) {
                                        Text(
                                            text = if (isExpanded) "Done" else "Edit",
                                            color = Color(0xFF7DD3FC),
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                                if (isExpanded) {
                                    OutlinedTextField(
                                        value = draftProvider,
                                        onValueChange = { draftProvider = it },
                                        label = { Text("Provider (blank = Primary)", fontSize = 9.5.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = fieldColors
                                    )
                                    OutlinedTextField(
                                        value = draftKey,
                                        onValueChange = { draftKey = it },
                                        label = { Text("API Key (blank = inherit Primary)", fontSize = 9.5.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = fieldColors
                                    )
                                    OutlinedTextField(
                                        value = draftModel,
                                        onValueChange = { draftModel = it },
                                        label = { Text("Model override (optional)", fontSize = 9.5.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = fieldColors
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                AgentRoleConfig.saveSlot(
                                                    context,
                                                    role,
                                                    RoleSlotConfig(
                                                        provider = draftProvider.trim(),
                                                        apiKey = draftKey.trim(),
                                                        model = draftModel.trim()
                                                    )
                                                )
                                                roleSlots = AgentRoleConfig.loadAllSlots(context)
                                                expandedRoleId = null
                                                Toast.makeText(context, "${role.shortLabel} role saved", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.weight(1f).height(32.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text("Save", color = Color(0xFF04101B), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                        Button(
                                            onClick = {
                                                AgentRoleConfig.clearSlot(context, role)
                                                roleSlots = AgentRoleConfig.loadAllSlots(context)
                                                draftProvider = ""
                                                draftKey = ""
                                                draftModel = ""
                                                expandedRoleId = null
                                                Toast.makeText(context, "${role.shortLabel} reset to Primary", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.weight(1f).height(32.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A5F)),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text("Reset", color = Color(0xFF7DD3FC), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 7. On-Device Diagnostics (v8.6.0 — zero cloud, redacted keys)
                HubSectionCard("Diagnostics") {
                    Button(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("OpenJarvis Diagnostics", JarvisDiagnostics.dump()))
                            Toast.makeText(context, "Diagnostics copied (${JarvisDiagnostics.size()} entries)", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth().height(36.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E3A5F)),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Copy Diagnostics (${JarvisDiagnostics.size()})", color = Color(0xFF7DD3FC), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun HubSectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF102036), RoundedCornerShape(10.dp))
            .border(1.dp, Color(0xFF1F3854), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(text = title, color = Color(0xFF00E5FF), fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun HubSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, color = Color.White, fontSize = 11.sp)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ProtocolChip(label: String, modifier: Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(34.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF15314F)),
        shape = RoundedCornerShape(8.dp)
    ) {
        Text(text = label, color = Color(0xFF7DD3FC), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HubPermRow(label: String, granted: Boolean, onGrant: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = Color.White, fontSize = 10.5.sp)
            Text(
                text = if (granted) "● Granted" else "○ Needs setup",
                color = if (granted) Color(0xFF2EE59D) else Color(0xFFFFB74D),
                fontSize = 9.5.sp
            )
        }
        if (!granted) {
            Spacer(modifier = Modifier.width(6.dp))
            Button(
                onClick = onGrant,
                modifier = Modifier.height(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text("Grant", color = Color(0xFF04101B), fontSize = 9.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun openHubSettings(context: Context, action: String, data: Uri? = null) {
    try {
        val intent = Intent(action).apply {
            if (data != null) this.data = data
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Throwable) {}
}
