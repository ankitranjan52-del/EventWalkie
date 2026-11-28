package com.finemark.eventwalkie

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.finemark.eventwalkie.service.WalkieForegroundService
import com.finemark.eventwalkie.service.WalkieState

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAllOfflinePermissions()

        setContent {
            val state by WalkieForegroundService.state.collectAsState()
            WalkieDashboard(
                state = state,
                onStartShift = { sendServiceAction(WalkieForegroundService.ACTION_START_SHIFT) },
                onStopShift = { sendServiceAction(WalkieForegroundService.ACTION_STOP_SHIFT) },
                onPttDown = {
                    vibrateClick()
                    sendServiceAction(WalkieForegroundService.ACTION_PTT_DOWN)
                },
                onPttUp = { sendServiceAction(WalkieForegroundService.ACTION_PTT_UP) },
                onSelectChannel = { ch ->
                    val intent = Intent(this, WalkieForegroundService::class.java).apply {
                        action = WalkieForegroundService.ACTION_SET_CHANNEL
                        putExtra(WalkieForegroundService.EXTRA_CHANNEL, ch)
                    }
                    startService(intent)
                },
                onSos = {
                    vibrateClick(120)
                    sendServiceAction(WalkieForegroundService.ACTION_SOS)
                },
                onToggleHub = { sendServiceAction(WalkieForegroundService.ACTION_TOGGLE_HUB) },
                onRequestBatteryExemption = { openBatteryExemption() }
            )
        }
    }

    private fun vibrateClick(durationMs: Long = 35) {
        @Suppress("DEPRECATION")
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun requestAllOfflinePermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, WalkieForegroundService::class.java).apply {
            this.action = action
        }
        if (action == WalkieForegroundService.ACTION_START_SHIFT) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun openBatteryExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
    }
}

@Composable
fun WalkieDashboard(
    state: WalkieState,
    onStartShift: () -> Unit,
    onStopShift: () -> Unit,
    onPttDown: () -> Unit,
    onPttUp: () -> Unit,
    onSelectChannel: (Byte) -> Unit,
    onSos: () -> Unit,
    onToggleHub: () -> Unit,
    onRequestBatteryExemption: () -> Unit
) {
    val channels = listOf(
        1.toByte() to "ALL",
        2.toByte() to "SEC",
        3.toByte() to "STAGE",
        4.toByte() to "POWER"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0E14))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Header & Channel Strip
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Text(
                text = "EVENTWALKIE • PEERS: ${state.peerCount}",
                color = Color(0xFF00E5FF),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = when {
                    !state.shiftActive -> "OFFLINE"
                    state.isTransmitting -> "TRANSMITTING..."
                    else -> "STANDBY • LOW POWER"
                },
                color = if (state.isTransmitting) Color(0xFFFF3D00) else Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold
            )
            if (state.lastAlert != null) {
                Spacer(Modifier.height(6.dp))
                Text(state.lastAlert, color = Color(0xFFFFAB00), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            if (state.localHubInfo != null) {
                Spacer(Modifier.height(6.dp))
                Text(state.localHubInfo, color = Color(0xFF69F0AE), fontSize = 12.sp)
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                channels.forEach { (chNum, label) ->
                    val selected = state.activeChannel == chNum
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color(0xFF00E5FF) else Color(0xFF1A1F2B))
                            .clickable { onSelectChannel(chNum) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "CH$chNum $label",
                            color = if (selected) Color.Black else Color.LightGray,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Tactile Push-to-Talk Button
        Box(
            modifier = Modifier
                .size(220.dp)
                .clip(CircleShape)
                .border(
                    width = 4.dp,
                    color = when {
                        !state.shiftActive -> Color(0xFF2C3344)
                        state.isTransmitting -> Color(0xFFFF6E40)
                        else -> Color(0xFF00E5FF)
                    },
                    shape = CircleShape
                )
                .background(
                    when {
                        !state.shiftActive -> Color(0xFF161B26)
                        state.isTransmitting -> Color(0xFFD50000)
                        else -> Color(0xFF00897B)
                    }
                )
                .pointerInput(state.shiftActive) {
                    if (!state.shiftActive) return@pointerInput
                    detectTapGestures(
                        onPress = {
                            onPttDown()
                            tryAwaitRelease()
                            onPttUp()
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (state.isTransmitting) "LIVE" else "HOLD TO TALK",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }

        // Bottom Controls
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            if (state.shiftActive) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onToggleHub,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF263238)),
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Text(if (state.localHubInfo != null) "STOP HUB" else "LOCAL HUB", fontSize = 12.sp)
                    }
                    Button(
                        onClick = onSos,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF6D00)),
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Text("SOS STROBE", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            Button(
                onClick = { if (state.shiftActive) onStopShift() else onStartShift() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.shiftActive) Color(0xFFC62828) else Color(0xFF2962FF)
                ),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                Text(if (state.shiftActive) "END SHIFT" else "START SHIFT", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = onRequestBatteryExemption) {
                Text("Enable Unrestricted Battery (Screen-Off Mode)", color = Color.Gray, fontSize = 12.sp)
            }
        }
    }
}
