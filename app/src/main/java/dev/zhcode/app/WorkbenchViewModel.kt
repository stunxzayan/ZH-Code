package dev.zhcode.app

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.zhcode.app.engine.DeviceIdentity
import dev.zhcode.app.engine.EngineClient
import dev.zhcode.app.engine.EngineHealth
import dev.zhcode.app.engine.readBounded
import dev.zhcode.app.engine.SessionSummary
import dev.zhcode.app.engine.SessionTransfer
import dev.zhcode.app.lane.LaneClient
import dev.zhcode.app.lane.LaneStatus
import dev.zhcode.app.termux.PayloadServer
import dev.zhcode.app.termux.TermuxRelay
import dev.zhcode.app.update.UpdateClient
import dev.zhcode.app.update.UpdateInfo
import dev.zhcode.app.vpn.TunnelController
import dev.zhcode.app.vpn.TunnelSnapshot
import dev.zhcode.app.vpn.WarpConfig
import dev.zhcode.app.vpn.WarpProvider
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class WorkbenchState(
    val engine: EngineHealth = EngineHealth.UNAVAILABLE,
    val lane: LaneStatus? = null,
    val termuxInstalled: Boolean = false,
    val relayAllowed: Boolean = false,
    val busy: Boolean = false,
    val message: String = "",
    val hasTunnel: Boolean = false,
    val tunnel: TunnelSnapshot = TunnelSnapshot(),
    val warpRegistered: Boolean = false,
    val warpIpv6: String? = null,
    val warpPendingDelete: Int = 0,
    val warpSpares: Int = 0,
    val warpBurned: Int = 0,
    val browserUrl: String? = null,
    val sessions: List<SessionSummary> = emptyList(),
    val nextSessionPage: String? = null,
    val update: UpdateInfo? = null,
    val updateNewer: Boolean = false,
    val updateReady: Boolean = false,
)

class WorkbenchViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    val token = DeviceIdentity.token(app)
    private val tunnel = TunnelController.get(app)
    private val warp = WarpProvider.get(app)
    private val mutable = MutableStateFlow(WorkbenchState())
    val state = mutable.asStateFlow()
    private var payload: PayloadServer? = null
    private var pendingUpdateFile: File? = null
    private var pendingUpdateCode: Long = 0L

    init {
        viewModelScope.launch {
            refreshWarpStatus()
            if (state.value.warpPendingDelete > 0) {
                cleanupWarp()
            }
        }
        viewModelScope.launch {
            while (isActive) {
                val installed = runCatching { app.packageManager.getPackageInfo("com.termux", 0); true }.getOrDefault(false)
                val allowed = ContextCompat.checkSelfPermission(app, TermuxRelay.PERMISSION) == PackageManager.PERMISSION_GRANTED
                val engine = EngineClient.health(token)
                val lane = LaneClient.laneStatus()
                val snapshot = try { tunnel.snapshot() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { TunnelSnapshot() }
                mutable.update { it.copy(engine = engine, lane = lane, termuxInstalled = installed, relayAllowed = allowed, hasTunnel = tunnel.hasConfig(), tunnel = snapshot) }
                delay(3000)
            }
        }
    }

    fun installHost() = action {
        check(state.value.termuxInstalled && state.value.relayAllowed) { "Install Termux and allow command access first" }
        payload?.close()
        payload = withContext(Dispatchers.IO) { PayloadServer(app) }
        check(TermuxRelay.relay(app, payload!!.command(token))) { "Termux refused the setup command" }
        "Setup sent to Termux. The connection will turn green after the engine authenticates."
    }

    fun startHost() = action {
        check(TermuxRelay.startHost(app, token)) { "Termux refused the start command" }
        "Start requested. Waiting for the authenticated engine."
    }

    fun openWorkbench() = action {
        val url = EngineClient.browserUrl(token)
        mutable.update { it.copy(browserUrl = url) }
        "Workbench connected."
    }

    fun sessions(next: Boolean = false) = action {
        val page = SessionTransfer.list(token, if (next) state.value.nextSessionPage else null)
        mutable.update { it.copy(sessions = page.sessions, nextSessionPage = page.next) }
        if (page.sessions.isEmpty()) "No sessions found." else "Choose a session to export."
    }

    fun exportSession(id: String, uri: Uri) = action {
        require(id.matches(Regex("ses[A-Za-z0-9_-]+")))
        val response = EngineClient.request(token, "/api/experimental/session/$id/export", limit = SessionTransfer.MAX_BYTES)
        val transcript = SessionTransfer.validate(response.toString()).toString().toByteArray()
        withContext(Dispatchers.IO) {
            app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(transcript) } ?: error("Could not write the backup file")
        }
        "Session exported. Store the backup somewhere private; it contains the conversation."
    }

    fun importSession(uri: Uri) = action {
        val transcript = withContext(Dispatchers.IO) {
            val text = app.contentResolver.openInputStream(uri)?.use { it.readBounded(SessionTransfer.MAX_BYTES).toString(Charsets.UTF_8) }
                ?: error("Could not read the selected backup")
            SessionTransfer.validate(text).toString().toByteArray()
        }
        EngineClient.request(token, "/api/experimental/session/import", "POST", transcript)
        "Session imported. Existing sessions were kept."
    }

    fun control(command: String) = action {
        if (command in setOf("direct", "warp")) requireIdle()
        check(TermuxRelay.control(app, command)) { "Termux refused the command" }
        "Change requested; the status card will confirm it."
    }

    fun importTunnel(uri: Uri) = action {
        val text = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri)?.use { it.readBounded(65536).toString(Charsets.UTF_8) }
                ?: error("Could not open the selected config")
        }
        tunnel.importConfig(text)
        mutable.update { it.copy(hasTunnel = true) }
        "Tunnel saved. Only Termux will use it."
    }

    fun registerWarp() = action {
        requireIdle()
        check(!tunnel.isUp()) { "Disconnect the tunnel before registering a new WARP identity" }
        val identity = warp.registerFresh()
        try {
            tunnel.importConfig(WarpConfig.build(identity))
        } catch (error: Exception) {
            refreshWarpStatus()
            throw error
        }
        refreshWarpStatus()
        mutable.update { it.copy(hasTunnel = true) }
        viewModelScope.launch { cleanupWarp() }
        "WARP identity registered and config encrypted. Connect the tunnel to use it."
    }

    private suspend fun refreshWarpStatus() {
        val status = warp.status()
        mutable.update {
            it.copy(
                warpRegistered = status.registered,
                warpIpv6 = status.ipv6,
                warpPendingDelete = status.pendingDelete,
                warpSpares = status.spares,
                warpBurned = status.burned,
            )
        }
    }

    private suspend fun cleanupWarp() {
        try {
            warp.cleanupPending(limit = 2)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retry on next launch; retired identities stay encrypted in the queue.
        }
        refreshWarpStatus()
    }

    fun connectTunnel() = action {
        requireIdle()
        check(TermuxRelay.control(app, "invalidate-proof")) { "Termux command permission is required" }
        tunnel.connect()
        "Tunnel connected. Egress verification is still required."
    }

    fun disconnectTunnel() = action {
        requireIdle()
        check(TermuxRelay.control(app, "invalidate-proof")) { "Termux command permission is required" }
        tunnel.disconnect()
        "Tunnel disconnected."
    }

    fun verifyTunnel() = action {
        check(state.value.tunnel.up && state.value.lane?.mode == "warp") { "Connect the tunnel and choose WARP IPv6 first" }
        check(TermuxRelay.verify(app, tunnel.expectedIpv6())) { "Termux refused the route probe" }
        "Route probe sent. Verification requires the exact tunnel IPv6 and a WARP response."
    }

    private suspend fun requireIdle() {
        check(state.value.lane?.active?.let { it <= 1 } != false) { "Wait for current lane connections to finish before changing the route" }
        if (state.value.engine == EngineHealth.READY) {
            val active = EngineClient.request(token, "/api/session/active").getJSONObject("data")
            check(active.length() == 0) { "A coding session is running. Let it finish before changing the route." }
        }
    }

    fun checkUpdates() = action {
        val check = UpdateClient.check(BuildConfig.VERSION_CODE.toLong())
        val previous = pendingUpdateFile
        if (previous != null && (!check.newer || pendingUpdateCode != check.info.versionCode)) {
            withContext(Dispatchers.IO) { previous.delete() }
            pendingUpdateFile = null
            pendingUpdateCode = 0L
            mutable.update { it.copy(updateReady = false) }
        }
        if (check.newer) {
            mutable.update { it.copy(update = check.info, updateNewer = true) }
            "Update ${check.info.versionName} is available."
        } else {
            mutable.update { it.copy(update = null, updateNewer = false, updateReady = false) }
            "ZH Code ${BuildConfig.VERSION_NAME} is up to date."
        }
    }

    fun downloadUpdate() = action {
        val info = state.value.update ?: error("Check for updates first")
        check(state.value.updateNewer) { "No newer update is selected" }
        val destination = File(app.cacheDir, "updates/zh-code-update.apk")
        val verified = UpdateClient.download(info, destination)
        pendingUpdateFile = verified
        pendingUpdateCode = info.versionCode
        mutable.update { it.copy(updateReady = true) }
        "Update ${info.versionName} downloaded and verified. Tap Install update."
    }

    fun installUpdate() = action {
        val info = state.value.update ?: error("Check for updates first")
        check(state.value.updateReady) { "Download the update first" }
        val file = pendingUpdateFile ?: error("Download the update again")
        val cacheRoot = File(app.cacheDir, "updates").canonicalFile
        check(file.canonicalFile.parentFile == cacheRoot) {
            "Update file is outside the private update cache"
        }
        try {
            withContext(Dispatchers.IO) { UpdateClient.verifyDownloaded(info, file) }
        } catch (failure: Exception) {
            pendingUpdateFile = null
            pendingUpdateCode = 0L
            withContext(Dispatchers.IO) { runCatching { file.delete() } }
            mutable.update { it.copy(updateReady = false) }
            throw IllegalStateException("Downloaded update is missing or changed. Download it again.", failure)
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${app.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(settings) }
            error("Allow installs from ZH Code in settings, then tap Install update again.")
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        check(runCatching { app.startActivity(intent) }.isSuccess) {
            "No package installer is available on this device."
        }
        "Installer opened. Confirm the update; your data stays in place."
    }

    fun message(text: String) { mutable.update { it.copy(message = text) } }

    private fun action(block: suspend () -> String) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true) }
        viewModelScope.launch {
            try { message(block()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { message(error.message ?: "The operation failed. Check Setup and diagnostics.") }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    override fun onCleared() { payload?.close(); super.onCleared() }
}
