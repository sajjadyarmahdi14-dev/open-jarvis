package com.sajjad.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

/**
 * One-Time Permission Setup Wizard & Always-On Eye Control (v4.0.0).
 *
 * Tracks live status for Accessibility, Overlay, Microphone, Notification Access,
 * Camera, and session-scoped MediaProjection.
 */
@Composable
fun PermissionSetupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var alwaysOnEye by remember { mutableStateOf(AlwaysOnScreenContext.isAlwaysOnEyeEnabled) }

    val accessibilityOn = JarvisAccessibilityService.isServiceRunning()
    val overlayOn = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    val micOn = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val cameraOn = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val notifOn = JarvisNotificationListener.isConnected()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A1424),
        title = {
            Text(
                text = "ONE-TIME PERMISSION SETUP",
                color = Color(0xFF00E5FF),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Always-On Eye", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("Keeps local screen context ready (no idle API calls)", color = Color(0xFF9EB4CC), fontSize = 10.sp)
                    }
                    Switch(
                        checked = alwaysOnEye,
                        onCheckedChange = {
                            alwaysOnEye = it
                            AlwaysOnScreenContext.isAlwaysOnEyeEnabled = it
                        }
                    )
                }

                PermissionStatusRow("Accessibility (Invisible Hand)", accessibilityOn) {
                    openSafeSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS)
                }
                PermissionStatusRow("Overlay (HUD & Ghost Cursor)", overlayOn) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        openSafeSettings(
                            context,
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                    }
                }
                PermissionStatusRow("Notifications (Email / Chat)", notifOn) {
                    openSafeSettings(context, "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                }
                PermissionStatusRow("Microphone (Voice Input)", micOn) {
                    openSafeSettings(context, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                }
                PermissionStatusRow("Camera (Visual & Photo)", cameraOn) {
                    openSafeSettings(context, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                }

                Spacer(modifier = Modifier.height(4.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF102036), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Screen Capture & Email Note",
                        color = Color(0xFF00E5FF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "• Android requires granting MediaProjection screen capture once per session/reboot.\n" +
                            "• Notification Access reads incoming Gmail/SMS/Telegram alerts instantly. Reading older full email history requires an optional Google OAuth Client ID (never enter raw Gmail passwords).",
                        color = Color(0xFFB7CAE0),
                        fontSize = 10.sp
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                var sfxMuted by remember { mutableStateOf(JarvisSfxEngine.isMuted) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF102036), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Voice & Live Controls",
                        color = Color(0xFF00E5FF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Mute Jarvis Chimes (SFX)",
                            color = Color.White,
                            fontSize = 10.5.sp
                        )
                        Switch(
                            checked = sfxMuted,
                            onCheckedChange = { checked ->
                                sfxMuted = checked
                                JarvisSfxEngine.isMuted = checked
                            }
                        )
                    }
                    Text(
                        text = if (overlayOn) {
                            "● Dynamic Island & Spotlight Card: Ready"
                        } else {
                            "○ Dynamic Island & Spotlight Card: Grant Overlay permission"
                        },
                        color = if (overlayOn) Color(0xFF2EE59D) else Color(0xFFFFB74D),
                        fontSize = 10.sp
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "• Standard phone dialer & all on-device screen/app controls work natively. Autonomous AI-voiced outbound phone calls require an optional external SIP/telephony bridge (e.g., Twilio/Vapi).",
                        color = Color(0xFFB7CAE0),
                        fontSize = 9.5.sp
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                val poolKeys = remember { ApiKeyPool.listKeys(context) }
                val readyCount = poolKeys.count { it.isHealthy() }
                val cooldownCount = poolKeys.size - readyCount
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF102036), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "API Key Pool & Swarm Status",
                        color = Color(0xFF00E5FF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "● $readyCount READY  •  ○ $cooldownCount COOLDOWN  (${poolKeys.size} saved)",
                        color = if (readyCount > 0) Color(0xFF2EE59D) else Color(0xFFB7CAE0),
                        fontSize = 10.sp
                    )
                    Text(
                        text = "Fastest-key routing & hedged racing active automatically when multiple keys are added.",
                        color = Color(0xFFB7CAE0),
                        fontSize = 9.5.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done", color = Color(0xFF00E5FF))
            }
        }
    )
}

@Composable
private fun PermissionStatusRow(
    label: String,
    granted: Boolean,
    onFix: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0F1D30), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text(
                text = if (granted) "● Granted" else "○ Needs setup",
                color = if (granted) Color(0xFF2EE59D) else Color(0xFFFFB74D),
                fontSize = 10.sp
            )
        }
        if (!granted) {
            Spacer(modifier = Modifier.width(6.dp))
            Button(
                onClick = onFix,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text("Grant", color = Color(0xFF04101B), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun openSafeSettings(context: Context, action: String, data: Uri? = null) {
    try {
        val intent = Intent(action).apply {
            if (data != null) this.data = data
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Throwable) {}
}
