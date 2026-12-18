package dev.zhcode.app

import android.Manifest
import android.app.Activity.RESULT_OK
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.zhcode.app.engine.EngineHealth
import dev.zhcode.app.engine.EngineWebView
import dev.zhcode.app.guard.GuardService
import dev.zhcode.app.termux.TermuxRelay
import dev.zhcode.app.vpn.TunnelKeeper

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xff9fe5cd), background = Color(0xff0e1117), surface = Color(0xff171c24))) {
                Workbench()
            }
        }
    }
}

@Composable
private fun Workbench(model: WorkbenchViewModel = viewModel()) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val watching by GuardService.running.collectAsStateWithLifecycle()
    val guard by GuardService.status.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(2) }
    var chatOpened by rememberSaveable { mutableStateOf(false) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var fileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        fileCallback = null
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.message(if (granted) "Command access granted. Setup can now start." else "Command access was denied. You can allow it in Android app settings.")
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { /* Foreground work remains visible in Android's active apps panel if declined. */ }
    val configPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { model.importTunnel(it) } }
    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) model.connectTunnel() else model.message("VPN permission was declined; the route was not changed.")
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val id = exportId
        if (uri != null && id != null) model.exportSession(id, uri)
        exportId = null
    }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { model.importSession(it) } }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { if (state.message.isNotBlank()) snackbar.showSnackbar(state.message) }
    DisposableEffect(Unit) { onDispose { fileCallback?.onReceiveValue(null) } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Surface(tonalElevation = 2.dp) {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("ZH Code · ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleMedium)
                    Text(state.engine.label, style = MaterialTheme.typography.labelMedium,
                        color = if (state.engine == EngineHealth.READY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        bottomBar = {
            NavigationBar {
                listOf("Chat", "Guard", "Setup").forEachIndexed { index, title ->
                    NavigationBarItem(selected = tab == index, onClick = {
                        tab = index
                        if (index == 0 && state.engine == EngineHealth.READY && !chatOpened && !state.busy) model.openWorkbench()
                    }, icon = { Text(listOf("◇", "◎", "☷")[index]) }, label = { Text(title) })
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (chatOpened) {
                EngineWebView(model.token, state.browserUrl ?: "http://127.0.0.1:4097", tab == 0, Modifier.fillMaxSize(),
                    chooseFile = { params, callback ->
                        fileCallback?.onReceiveValue(null)
                        fileCallback = callback
                        runCatching { filePicker.launch(params.createIntent()) }.onFailure {
                            callback.onReceiveValue(null); fileCallback = null; model.message("No document picker is available.")
                        }
                    }, onDownload = { _, _ -> model.message("Use Sessions backup in Setup to export your conversations.") }, onMessage = model::message)
            }
            if (tab == 0 && !chatOpened) {
                Panel {
                    Text("Your coding workbench", style = MaterialTheme.typography.headlineSmall)
                    Text("Chat, tools, projects, providers, extensions and terminals are served by your local engine.")
                    if (state.engine == EngineHealth.READY) Button(onClick = model::openWorkbench, enabled = !state.busy) { Text("Open workbench") }
                    else Button(onClick = { tab = 2 }) { Text("Finish setup") }
                }
            }
            if (tab == 1) Panel {
                Text("Guard", style = MaterialTheme.typography.headlineSmall)
                InfoCard("Guard card") {
                    Text(guard.card.headline, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${guard.card.wallTypeLabel} · free hops ${guard.hopsSpent}/2",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(guard.card.reason, style = MaterialTheme.typography.bodySmall)
                    Text("Next: ${guard.card.nextAction}", style = MaterialTheme.typography.bodyMedium)
                }
                InfoCard("Route") {
                    Text(if (!state.tunnel.up) "Tunnel disconnected" else if (state.lane?.tunnelVerified == true) "WARP egress verified · proof expires after two minutes" else "WireGuard connected · egress unverified")
                    Text("Received ${state.tunnel.received} B · sent ${state.tunnel.sent} B")
                    val tunnelHealth = TunnelKeeper.evaluate(
                        state.tunnel.up,
                        state.tunnel.lastHandshakeAtMs,
                        state.tunnel.connectedAtMs,
                        System.currentTimeMillis(),
                    )
                    Text(tunnelHealth.label, style = MaterialTheme.typography.bodySmall)
                    Text("A handshake or an open proxy port alone does not prove the provider route.", style = MaterialTheme.typography.bodySmall)
                    if (state.warpRegistered) {
                        val identityText = buildString {
                            append("WARP identity saved")
                            state.warpIpv6?.let { append(" · $it") }
                            if (state.warpSpares > 0) {
                                append(" · ${state.warpSpares} spare${if (state.warpSpares == 1) "" else "s"} ready")
                            }
                            if (state.warpBurned > 0) {
                                append(" · ${state.warpBurned} used addresses remembered")
                            }
                            if (state.warpPendingDelete > 0) {
                                append(" · ${state.warpPendingDelete} retired awaiting deletion")
                            }
                        }
                        Text(identityText)
                    }
                    Button(onClick = model::registerWarp, enabled = !state.busy && !state.tunnel.up) { Text("Register WARP automatically") }
                    Text("Automatic registration encrypts the keys and token on this device. A replaced identity is deleted when Cloudflare is reachable. While the WARP route is healthy and idle, the guard may park one validated spare for a faster hop.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { configPicker.launch(arrayOf("*/*")) }, enabled = !state.busy && !state.tunnel.up) { Text("Import WireGuard / WARP config") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val request = VpnService.prepare(context)
                            if (request == null) model.connectTunnel() else vpnPermission.launch(request)
                        }, enabled = state.hasTunnel && !state.tunnel.up && !state.busy) { Text("Connect") }
                        OutlinedButton(onClick = model::disconnectTunnel, enabled = state.tunnel.up && !state.busy) { Text("Disconnect") }
                    }
                    OutlinedButton(onClick = {
                        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        GuardService.repair(context)
                    }, enabled = state.tunnel.up && state.lane?.mode == "warp" && state.engine == EngineHealth.READY && !state.busy) { Text("Repair route (fresh WARP address)") }
                    Text("One-tap repair disconnects, registers a fresh WARP identity, reconnects and waits for a fresh route proof. It pauses while a turn is active and does not spend free-hop budget.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = model::verifyTunnel, enabled = state.tunnel.up && state.lane?.mode == "warp" && !state.busy) { Text("Verify egress") }
                }
                InfoCard("Lane") {
                    val lane = state.lane
                    Text(if (lane?.ok == true) "${lane.mode} · ${if (lane.paused) "paused" else "accepting requests"}" else "Not connected")
                    Text("Active ${(lane?.active ?: 1).minus(1).coerceAtLeast(0)} · connections ${lane?.connections ?: 0} · errors ${lane?.errors ?: 0}")
                    val topHosts = lane?.hosts?.sortedByDescending { it.connections }?.take(3)
                    if (topHosts != null && topHosts.isNotEmpty()) {
                        Text(
                            "Hosts: " + topHosts.joinToString(" · ") {
                                "${it.host} ${it.connections} conn ${it.errors} err"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { model.control(if (lane?.paused == true) "resume" else "pause") }, enabled = lane != null && !state.busy) { Text(if (lane?.paused == true) "Resume" else "Pause new requests") }
                    }
                    Text("Pausing lets existing streams finish.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { model.control("direct") }, enabled = !state.busy && lane != null) { Text("Direct route") }
                        OutlinedButton(onClick = { model.control("warp") }, enabled = !state.busy && state.tunnel.up) { Text("WARP IPv6") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Require WARP IPv6 for provider hosts", Modifier.weight(1f))
                        Switch(checked = lane?.strict == true, enabled = lane != null && !state.busy,
                            onCheckedChange = { model.control(if (it) "strict-on" else "strict-off") })
                    }
                }
                InfoCard("Watchdog") {
                    Text("${if (watching) "Running" else "Stopped"} · engine events ${guard.eventStream}")
                    Button(onClick = {
                        if (watching) GuardService.stop(context) else {
                            if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            GuardService.start(context)
                        }
                    }) { Text(if (watching) "Stop watchdog" else "Start watchdog") }
                    if (guard.wallCount > 0) {
                        Text("Walls ${guard.wallCount} · last ${guard.wallType ?: "none"} → ${guard.decision ?: "idle"}")
                    }
                    if (guard.reason.isNotBlank()) {
                        Text(guard.reason, style = MaterialTheme.typography.bodySmall)
                    }
                    if (guard.hopState.isNotBlank()) {
                        Text(guard.hopState, style = MaterialTheme.typography.bodySmall)
                    }
                    if (guard.keeperState.isNotBlank()) {
                        Text("Tunnel keeper: ${guard.keeperState}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (guard.laneKeeperState.isNotBlank()) {
                        Text("Lane keeper: ${guard.laneKeeperState}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (guard.engineKeeperState.isNotBlank()) {
                        Text("Engine keeper: ${guard.engineKeeperState}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Held prompts ${guard.heldCount} · ready ${guard.resumableCount} · free hops ${guard.hopsSpent}/2")
                    if (guard.lastProofAtMs > 0L) {
                        Text("Last route proof ${guard.lastProofSource ?: "verified"}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (!guard.lastResumedSession.isNullOrBlank()) {
                        Text("Last resumed session ${guard.lastResumedSession}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (!guard.lastError.isNullOrBlank()) {
                        Text("Guard note: ${guard.lastError}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    Text("The guard watches authenticated engine wall events and keeps bounded policy state across restarts. It holds only text-only free-limit prompts and replays one only while the lane is idle and a fresh route proof shows a different tunnel address. Attachments, agents and skills are never replayed automatically.", style = MaterialTheme.typography.bodySmall)
                    Text("When the policy asks for a hop while the WARP tunnel is connected and the lane is idle with no active session, the guard registers a fresh identity, reconnects and waits for a fresh route proof before counting the hop. If the WireGuard handshake goes stale while idle, the keeper reconnects the same identity with bounded backoff; it never registers a new identity on its own.", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (tab == 2) Panel {
                Text("Set up your phone", style = MaterialTheme.typography.headlineSmall)
                Text("Your existing ZappCode engine and conversations stay in their own installation.")
                InfoCard("1 · Termux") {
                    Text(if (state.termuxInstalled) "Installed" else "Install the official F-Droid build of Termux.")
                    OutlinedButton(onClick = {
                        val intent = context.packageManager.getLaunchIntentForPackage("com.termux")
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))
                        runCatching { context.startActivity(intent) }.onFailure { model.message("No app can open this link.") }
                    }) { Text(if (state.termuxInstalled) "Open Termux" else "Get Termux") }
                }
                InfoCard("2 · Command access") {
                    Text(if (state.relayAllowed) "Android permission granted" else "Allow ZH Code to send commands to Termux.")
                    Button(onClick = { permission.launch(TermuxRelay.PERMISSION) }, enabled = state.termuxInstalled && !state.relayAllowed) { Text("Allow command access") }
                    Text("Copy this setup line, paste it in Termux and press Enter once.")
                    OutlinedButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Termux setup", TERMUX_SETUP))
                        model.message("Setup line copied. Paste it in Termux and press Enter.")
                    }) { Text("Copy setup line") }
                }
                InfoCard("3 · Local engine") {
                    Text(state.engine.label)
                    state.lane?.hostStage?.takeIf { it.isNotBlank() }?.let { stage ->
                        Text("Host: ${stage.replace('_', ' ')}")
                        if ((state.lane?.downloadTotal ?: 0) > 0) {
                            Text("${(state.lane?.downloadedBytes ?: 0) / 1_000_000} / ${(state.lane?.downloadTotal ?: 0) / 1_000_000} MB")
                        }
                    }
                    Text("Setup builds the ZH lane and installs the verified engine. First setup can take several minutes.")
                    Button(onClick = model::installHost, enabled = state.termuxInstalled && state.relayAllowed && !state.busy) { Text("Install / repair host") }
                    OutlinedButton(onClick = model::startHost, enabled = state.termuxInstalled && state.relayAllowed && !state.busy) { Text("Start installed host") }
                    Text("Diagnostics: engine 127.0.0.1:4097 · lane 127.0.0.1:41989. Detailed stages and logs are in Termux at ~/.zh/status and ~/.zh/serve.log.", style = MaterialTheme.typography.bodySmall)
                }
                if (state.engine == EngineHealth.READY) Button(onClick = { tab = 0; model.openWorkbench() }, enabled = !state.busy) { Text("Start coding") }
                InfoCard("Sessions backup") {
                    Text("Export or import one session as JSON (up to 32 MB). Backups contain conversation text. Import parents before child sessions.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { model.sessions() }, enabled = state.engine == EngineHealth.READY && !state.busy) { Text("List sessions") }
                        OutlinedButton(onClick = { importPicker.launch(arrayOf("application/json", "text/plain")) }, enabled = state.engine == EngineHealth.READY && !state.busy) { Text("Import") }
                    }
                    state.sessions.forEach { session ->
                        OutlinedButton(onClick = { exportId = session.id; exportPicker.launch("ZH-${session.id}.json") }, enabled = !state.busy) {
                            Text(session.title, maxLines = 2)
                        }
                    }
                    if (state.nextSessionPage != null) TextButton(onClick = { model.sessions(next = true) }, enabled = !state.busy) { Text("Next page") }
                }
                if (state.message.isNotBlank()) InfoCard("Last operation") { Text(state.message) }
                InfoCard("About") {
                    Text("ZH Code ${BuildConfig.VERSION_NAME} · OpenCode engine 2.4.1")
                    Text("Open source. Device identity stays in app-private storage. No analytics.")
                    OutlinedButton(onClick = model::checkUpdates, enabled = !state.busy) { Text("Check for updates") }
                    state.update?.takeIf { state.updateNewer }?.let { update ->
                        val sizeMb = (update.sizeBytes + 1_048_575) / 1_048_576
                        Text("Update ${update.versionName} available · ${sizeMb} MB")
                        if (update.notes.isNotBlank()) {
                            Text(
                                update.notes.take(800),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 10,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (state.updateReady) {
                            Button(onClick = model::installUpdate, enabled = !state.busy) { Text("Install update") }
                        } else {
                            Button(onClick = model::downloadUpdate, enabled = !state.busy) { Text("Download update") }
                        }
                        Text("The APK comes only from the pinned GitHub release feed and must match its published SHA-256 before the installer opens.", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/stunxzayan/ZH-Code"))) }) { Text("Source and updates") }
                }
            }
        }
    }
    LaunchedEffect(state.browserUrl) { if (state.browserUrl != null) chatOpened = true }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

@Composable
private fun InfoCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

private const val TERMUX_SETUP = "mkdir -p ~/.termux; touch ~/.termux/termux.properties; grep -qxF 'allow-external-apps=true' ~/.termux/termux.properties || printf '\\nallow-external-apps=true\\n' >> ~/.termux/termux.properties; termux-reload-settings"
