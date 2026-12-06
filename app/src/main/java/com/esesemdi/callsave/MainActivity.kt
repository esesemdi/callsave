package com.esesemdi.callsave

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Grey = Color(0xFF9A9A9A)
private val DimLine = Color(0xFF222222)
private val Warn = Color(0xFFFF5A4F)

private val colors = darkColorScheme(
    primary = Color.White,
    onPrimary = Color.Black,
    secondary = Color.White,
    onSecondary = Color.Black,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color(0xFF1A1A1A),
    onSurfaceVariant = Grey,
)

class MainActivity : ComponentActivity() {
    private val resumeTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = colors) {
                MainScreen(resumeTick.intValue)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick.intValue = resumeTick.intValue + 1
        CallRecorderService.instance?.ensureListening()
    }
}

private fun neededPermissions(): List<String> {
    val list = mutableListOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
    )
    if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
    return list
}

private fun missingPermissions(ctx: Context): List<String> =
    neededPermissions().filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

private fun isServiceEnabled(ctx: Context): Boolean {
    val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?: return false
    val mine = ComponentName(ctx, CallRecorderService::class.java)
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == mine }
}

private fun ignoresBatteryLimits(ctx: Context): Boolean {
    val pm = ctx.getSystemService(PowerManager::class.java) ?: return true
    return pm.isIgnoringBatteryOptimizations(ctx.packageName)
}

private fun formatDate(ms: Long): String =
    SimpleDateFormat("EEE d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(ms))

private fun formatDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

class Player {
    private var mp: MediaPlayer? = null
    var currentPath by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var position by mutableIntStateOf(0)
        private set
    var duration by mutableIntStateOf(0)
        private set

    fun toggle(file: File) {
        val existing = mp
        if (existing != null && currentPath == file.absolutePath) {
            if (playing) {
                existing.pause()
                playing = false
            } else {
                existing.start()
                playing = true
            }
            return
        }
        release()
        try {
            val m = MediaPlayer()
            m.setDataSource(file.absolutePath)
            m.prepare()
            m.setOnCompletionListener {
                playing = false
                position = 0
                it.seekTo(0)
            }
            m.start()
            mp = m
            currentPath = file.absolutePath
            duration = m.duration
            playing = true
        } catch (_: Exception) {
            release()
        }
    }

    fun seek(ms: Int) {
        mp?.seekTo(ms)
        position = ms
    }

    fun poll() {
        val m = mp ?: return
        if (playing) position = m.currentPosition
    }

    fun releaseIf(path: String) {
        if (currentPath == path) release()
    }

    fun release() {
        try { mp?.release() } catch (_: Exception) {}
        mp = null
        currentPath = null
        playing = false
        position = 0
        duration = 0
    }
}

@Composable
fun MainScreen(resumeTick: Int) {
    val ctx = LocalContext.current
    val changes by RecordingStore.changes.collectAsState()
    val recordingNow by CallRecorderService.recordingNow.collectAsState()
    var permTick by remember { mutableIntStateOf(0) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permTick++
        CallRecorderService.instance?.ensureListening()
    }

    val missing = remember(resumeTick, permTick) { missingPermissions(ctx) }
    val serviceOn = remember(resumeTick) { isServiceEnabled(ctx) }
    val batteryOk = remember(resumeTick) { ignoresBatteryLimits(ctx) }
    val recordings = remember(resumeTick, changes) { RecordingStore.list(ctx) }

    var autoRecord by remember { mutableStateOf(Prefs.autoRecord(ctx)) }
    var source by remember { mutableIntStateOf(Prefs.audioSource(ctx)) }
    var showSettings by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<Recording?>(null) }

    val player = remember { Player() }
    DisposableEffect(Unit) { onDispose { player.release() } }
    LaunchedEffect(player.playing) {
        while (player.playing) {
            player.poll()
            delay(200)
        }
    }

    val ready = missing.isEmpty() && serviceOn
    val status = when {
        recordingNow -> "Recording a call now."
        !ready -> "Not set up yet. Finish the steps below."
        !autoRecord -> "Auto-record is off."
        else -> "Ready. Calls are recorded automatically."
    }

    Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(vertical = 20.dp),
        ) {
            item {
                Column {
                    Text("callsave", color = Color.White, fontSize = 28.sp, fontFamily = FontFamily.Monospace)
                    Spacer(Modifier.height(6.dp))
                    Text(status, color = if (recordingNow) Warn else Grey, fontSize = 15.sp)
                    Spacer(Modifier.height(20.dp))
                }
            }

            if (!ready || !batteryOk) {
                item {
                  Column {
                    SetupSection(
                        missing = missing,
                        serviceOn = serviceOn,
                        batteryOk = batteryOk,
                        onPermissions = { permLauncher.launch(missing.toTypedArray()) },
                        onAppInfo = {
                            ctx.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                            )
                        },
                        onAccessibility = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        onBattery = {
                            try {
                                ctx.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${ctx.packageName}"),
                                    )
                                )
                            } catch (_: Exception) {
                                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        },
                    )
                    Spacer(Modifier.height(24.dp))
                  }
                }
            }

            item {
              Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { showSettings = !showSettings }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Settings", color = Color.White, fontSize = 18.sp, modifier = Modifier.weight(1f))
                    Text(if (showSettings) "−" else "+", color = Grey, fontSize = 20.sp)
                }
                if (showSettings) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Auto-record calls", color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Switch(
                            checked = autoRecord,
                            onCheckedChange = {
                                autoRecord = it
                                Prefs.setAutoRecord(ctx, it)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = Color.White,
                                uncheckedThumbColor = Grey,
                                uncheckedTrackColor = Color.Black,
                            ),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Audio source", color = Color.White, fontSize = 16.sp)
                    Text(
                        "If the other person is silent or very quiet in your recordings, try another source and make a test call.",
                        color = Grey,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    AudioSources.all.forEach { (value, label) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    source = value
                                    Prefs.setAudioSource(ctx, value)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(if (source == value) "●" else "○", color = Color.White, modifier = Modifier.width(28.dp))
                            Text(label, color = if (source == value) Color.White else Grey, fontSize = 15.sp)
                        }
                    }
                }
                HorizontalDivider(color = DimLine)
                Spacer(Modifier.height(20.dp))
                Text("Recordings", color = Color.White, fontSize = 18.sp)
                Spacer(Modifier.height(4.dp))
                if (recordings.isEmpty()) {
                    Text("No recordings yet.", color = Grey, fontSize = 15.sp, modifier = Modifier.padding(vertical = 12.dp))
                }
              }
            }

            items(recordings, key = { it.file.name }) { rec ->
                RecordingRow(
                    rec = rec,
                    player = player,
                    onShare = {
                        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", rec.file)
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("audio/mp4")
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        ctx.startActivity(Intent.createChooser(send, "Share recording"))
                    },
                    onDelete = { toDelete = rec },
                )
            }
        }
    }

    toDelete?.let { rec ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete recording?") },
            text = { Text("${rec.displayName}, ${formatDate(rec.start)}. This can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    player.releaseIf(rec.file.absolutePath)
                    RecordingStore.delete(rec)
                    toDelete = null
                }) { Text("Delete", color = Warn) }
            },
            dismissButton = {
                TextButton(onClick = { toDelete = null }) { Text("Cancel", color = Color.White) }
            },
            containerColor = Color(0xFF111111),
            titleContentColor = Color.White,
            textContentColor = Grey,
        )
    }
}

@Composable
private fun SetupSection(
    missing: List<String>,
    serviceOn: Boolean,
    batteryOk: Boolean,
    onPermissions: () -> Unit,
    onAppInfo: () -> Unit,
    onAccessibility: () -> Unit,
    onBattery: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Setup", color = Color.White, fontSize = 18.sp)
        if (missing.isNotEmpty()) {
            Text(
                "Allow microphone, phone, call log, contacts and notifications. If nothing pops up, open App info and allow them under Permissions.",
                color = Grey,
                fontSize = 14.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SetupButton("Allow permissions", onPermissions)
                SetupButton("App info", onAppInfo)
            }
        }
        if (!serviceOn) {
            Text(
                "Turn on \"callsave call recorder\" in Accessibility. If it's greyed out, open App info, tap ⋮ at the top right, choose Allow restricted settings, then try again.",
                color = Grey,
                fontSize = 14.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SetupButton("Accessibility", onAccessibility)
                SetupButton("App info", onAppInfo)
            }
        }
        if (!batteryOk) {
            Text(
                "Recommended: let callsave run without battery limits so the phone doesn't stop it.",
                color = Grey,
                fontSize = 14.sp,
            )
            SetupButton("Remove battery limits", onBattery)
        }
    }
}

@Composable
private fun SetupButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) {
        Text(label, color = Color.White)
    }
}

@Composable
private fun RecordingRow(rec: Recording, player: Player, onShare: () -> Unit, onDelete: () -> Unit) {
    val active = player.currentPath == rec.file.absolutePath
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { player.toggle(rec.file) }
            .padding(vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (active && player.playing) "❚❚" else "▶",
                color = Color.White,
                fontSize = 16.sp,
                modifier = Modifier.width(32.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(rec.displayName, color = Color.White, fontSize = 17.sp)
                val direction = when (rec.incoming) {
                    true -> "↙ "
                    false -> "↗ "
                    null -> ""
                }
                Text(
                    "$direction${formatDate(rec.start)} · ${formatDuration(rec.durationMs)}",
                    color = Grey,
                    fontSize = 13.sp,
                )
                if (rec.name != null && rec.number != null) {
                    Text(rec.number, color = Grey, fontSize = 13.sp)
                }
                if (rec.source >= 0) {
                    Text("Source: ${AudioSources.label(rec.source)}", color = Grey, fontSize = 12.sp)
                }
                if (rec.silent) {
                    Text("No audio detected", color = Warn, fontSize = 13.sp)
                }
            }
            TextButton(onClick = onShare) { Text("Share", color = Color.White, fontSize = 14.sp) }
            TextButton(onClick = onDelete) { Text("Delete", color = Grey, fontSize = 14.sp) }
        }
        if (active) {
            Slider(
                value = player.position.toFloat().coerceAtMost(player.duration.coerceAtLeast(1).toFloat()),
                onValueChange = { player.seek(it.toInt()) },
                valueRange = 0f..player.duration.coerceAtLeast(1).toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color(0xFF444444),
                ),
            )
            Text(
                "${formatDuration(player.position.toLong())} / ${formatDuration(player.duration.toLong())}",
                color = Grey,
                fontSize = 12.sp,
            )
        }
    }
    HorizontalDivider(color = DimLine)
}
