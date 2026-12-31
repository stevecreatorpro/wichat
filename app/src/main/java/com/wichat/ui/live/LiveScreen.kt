package com.wichat.ui.live

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.wichat.live.LiveController
import com.wichat.live.LiveMode
import com.wichat.live.LiveQuality
import com.wichat.live.LiveState
import com.wichat.live.LiveTicket
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class LiveViewModel @Inject constructor(val live: LiveController) : ViewModel()

private val hotspotPermissions: List<String> =
    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION) +
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.NEARBY_WIFI_DEVICES) else emptyList()

@Composable
fun LiveScreen(onBack: () -> Unit, vm: LiveViewModel = hiltViewModel()) {
    val live = vm.live
    val state by live.state.collectAsStateWithLifecycle()
    when (state.mode) {
        LiveMode.IDLE, LiveMode.ENDED -> StartPage(state, live, onBack)
        else -> OnAir(state, live, onBack)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StartPage(state: LiveState, live: LiveController, onBack: () -> Unit) {
    val context = LocalContext.current
    var title by rememberSaveable { mutableStateOf("") }
    var quality by rememberSaveable { mutableStateOf(LiveQuality.MEDIUM) }
    var front by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun granted(list: List<String>) = list.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    val toBroadcast = hotspotPermissions + Manifest.permission.CAMERA + Manifest.permission.RECORD_AUDIO
    fun go() {
        problem = null
        live.broadcast(title, quality, front)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(toBroadcast)) go() else problem = "To go live, WiChat needs the camera, microphone, precise location and nearby devices. Android requires the last two for creating a hotspot."
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult
        val ticket = LiveTicket.parse(text)
        if (ticket != null) { problem = null; live.watch(ticket) } else problem = "That isn't a WiChat live code."
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Live video") },
                navigationIcon = {
                    IconButton(onClick = { live.dismiss(); onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            state.notice?.let {
                Text(it, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp)).padding(16.dp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Text("Watch", style = MaterialTheme.typography.titleLarge)
            Text("Scan the code on the phone that is live, or on any phone passing it on. No internet needed.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                onClick = {
                    scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setPrompt("Scan a WiChat live code"))
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Scan a live code") }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            Text("Go live", style = MaterialTheme.typography.titleLarge)
            Text(
                "Your phone makes its own Wi-Fi hotspot, usually for 8 to 10 people. Viewers can open more hotspots so others can watch too.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(title, { title = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("What is it about?") }, singleLine = true)
            Text("Picture", style = MaterialTheme.typography.titleSmall)
            LiveQuality.entries.forEach { q -> FilterChip(selected = quality == q, onClick = { quality = q }, label = { Text(q.label) }) }
            Text("Lower quality reaches further and copes better with a crowd. WiChat also lowers it by itself when viewers can't keep up.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Start with", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !front, onClick = { front = false }, label = { Text("Back camera") })
                FilterChip(selected = front, onClick = { front = true }, label = { Text("Front camera") })
            }
            problem?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }) { Text("Open app permissions") }
            }
            Button(onClick = { if (granted(toBroadcast)) go() else ask.launch(toBroadcast.toTypedArray()) }, modifier = Modifier.fillMaxWidth()) {
                Text("Go live")
            }
            Text(
                "Uses a lot of battery. Messages to people nearby wait until the live video ends, because both need the same radio.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@SuppressLint("SourceLockedOrientationActivity") // The camera picture is set up for upright phones.
@Composable
private fun OnAir(state: LiveState, live: LiveController, onBack: () -> Unit) {
    val context = LocalContext.current
    val broadcasting = state.mode == LiveMode.BROADCASTING || state.mode == LiveMode.STARTING
    var showCode by rememberSaveable { mutableStateOf(true) }
    var askEnd by remember { mutableStateOf(false) }
    val askHotspot = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        showCode = true
        live.passOn()
    }

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        val before = (context as? Activity)?.requestedOrientation
        (context as? Activity)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            (context as? Activity)?.requestedOrientation = before ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    BackHandler { askEnd = true }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (state.width > 0) {
            val sideways = state.rotation % 180 != 0
            val ratio = if (sideways) state.height.toFloat() / state.width else state.width.toFloat() / state.height
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                key(state.videoEpoch) {
                    // The camera needs a surface of exactly its own size; the decoder sets its own.
                    Video(if (broadcasting) state.width to state.height else null, live::showOn, live::surfaceGone, Modifier.aspectRatio(ratio))
                }
            }
        } else {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(color = Color.White)
                Text(
                    when (state.mode) {
                        LiveMode.STARTING -> "Opening your hotspot…"
                        LiveMode.JOINING -> "Joining. If Android asks to connect to a Wi-Fi network, tap Connect."
                        else -> "Waiting for the picture…"
                    },
                    Modifier.padding(horizontal = 40.dp), color = Color.White, textAlign = TextAlign.Center,
                )
            }
        }

        Column(Modifier.align(Alignment.TopStart).fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).statusBarsPadding().padding(16.dp)) {
            Text(state.title.ifEmpty { "Live video" }, color = Color.White, style = MaterialTheme.typography.titleMedium)
            val people = { n: Int -> if (n == 1) "1 person" else "$n people" }
            Text(
                when {
                    broadcasting && state.audience > state.direct -> "Live to ${people(state.audience)}, ${state.direct} on your hotspot"
                    broadcasting -> "Live to ${people(state.audience)}"
                    state.ticket != null -> "You are passing this on to ${people(state.audience)}"
                    state.mode == LiveMode.WATCHING -> if (state.depth <= 1) "Watching straight from the broadcaster" else "Watching through ${state.depth - 1} other phone${if (state.depth > 2) "s" else ""}"
                    else -> ""
                },
                color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium,
            )
            state.notice?.let { Text(it, Modifier.padding(top = 8.dp), color = Color(0xFFFFD166)) }
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!broadcasting && state.mode == LiveMode.WATCHING && state.ticket == null) {
                if (state.canPassOn) OutlinedButton(
                    onClick = { showCode = true; askHotspot.launch(hotspotPermissions.toTypedArray()) },
                    enabled = !state.startingToPassOn, modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.startingToPassOn) "Opening your hotspot…" else "Help more people watch", color = Color.White) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (state.ticket != null) FilledTonalIconButton(onClick = { showCode = true }, Modifier.size(56.dp)) { Icon(Icons.Default.QrCode2, "Show the code to join") }
                if (state.mode == LiveMode.BROADCASTING) {
                    FilledTonalIconButton(onClick = live::flipCamera, Modifier.size(56.dp)) { Icon(Icons.Default.Cameraswitch, "Flip camera") }
                    FilledTonalIconButton(onClick = { live.setMuted(!state.muted) }, Modifier.size(56.dp)) {
                        Icon(if (state.muted) Icons.Default.MicOff else Icons.Default.Mic, if (state.muted) "Unmute" else "Mute")
                    }
                }
                Button(onClick = { askEnd = true }, modifier = Modifier.size(width = 112.dp, height = 56.dp)) { Text(if (broadcasting) "End" else "Leave") }
            }
        }

        val ticket = state.ticket
        if (ticket != null && showCode) CodeCard(state, ticket) { showCode = false }
    }

    if (askEnd) AlertDialog(
        onDismissRequest = { askEnd = false },
        title = { Text(if (broadcasting) "End the broadcast?" else "Stop watching?") },
        text = {
            Text(
                when {
                    broadcasting -> "It stops for everyone watching."
                    state.audience > 0 -> "The people watching through your phone lose the video too."
                    else -> "You can scan the code again to come back."
                }
            )
        },
        confirmButton = { TextButton(onClick = { askEnd = false; live.stop() }) { Text(if (broadcasting) "End broadcast" else "Stop watching") } },
        dismissButton = { TextButton(onClick = { askEnd = false; onBack() }) { Text("Keep it running") } },
    )
}

@Composable
private fun CodeCard(state: LiveState, ticket: String, onClose: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(24.dp).background(Color.White, RoundedCornerShape(24.dp)).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Scan in WiChat to watch", color = Color.Black, style = MaterialTheme.typography.titleMedium)
            val image = remember(ticket) { qr(ticket) }
            Image(image, "Code to join the live video", Modifier.size(280.dp), filterQuality = FilterQuality.None)
            Text("Open WiChat, tap the camera at the top, then \"Scan a live code\".", color = Color.DarkGray,
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            Text("Older phones may need to join the Wi-Fi by hand first:\n${state.hotspotName}\nPassword: ${state.hotspotPassword}",
                color = Color.DarkGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            TextButton(onClick = onClose) { Icon(Icons.Default.Close, null); Text("Hide code") }
        }
    }
}

private fun qr(text: String) = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)).let { m ->
    Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565).apply {
        for (x in 0 until m.width) for (y in 0 until m.height) setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }.asImageBitmap()
}

/** [exact] is the buffer size to wait for before handing the surface over (camera preview). */
@Composable
private fun Video(exact: Pair<Int, Int>?, onSurface: (Surface) -> Unit, onGone: (Surface) -> Unit, modifier: Modifier) {
    val report by rememberUpdatedState(onSurface)
    val gone by rememberUpdatedState(onGone)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                exact?.let { (w, h) -> holder.setFixedSize(w, h) }
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) { if (exact == null) report(holder.surface) }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (exact != null && width == exact.first && height == exact.second) report(holder.surface)
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) = gone(holder.surface)
                })
            }
        },
    )
}
