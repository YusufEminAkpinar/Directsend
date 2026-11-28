package com.directsend.transfer.netcat

import android.app.Application
import android.content.Context
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.directsend.transfer.discovery.DiscoveredDevice
import com.directsend.transfer.discovery.NsdDiscoveryManager
import com.directsend.transfer.discovery.P2pWifiManager
import com.directsend.transfer.remote.RemoteRelayManager
import com.directsend.transfer.remote.RemoteTransferMode
import com.directsend.transfer.service.TransferService
import com.directsend.transfer.settings.UserSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

enum class AppScreen {
    SIMPLE_TRANSFER,
    SETTINGS,
    ADVANCED_NETCAT
}

data class PinConfirmationState(
    val promptText: String,
    val peerDeviceName: String,
    val isReceiver: Boolean,
    val onResult: (Boolean) -> Unit
)

data class NetcatUiState(
    val activeScreen: AppScreen = AppScreen.SIMPLE_TRANSFER,
    val port: String = "8080",
    val remoteHost: String = "",
    val role: ConnectionRole = ConnectionRole.SERVER,
    val localIps: List<NetworkInterfaceInfo> = emptyList(),
    val hasStoragePermission: Boolean = true,
    // Send state
    val sourceUri: Uri? = null,
    val sourceName: String? = null,
    val sourceIsDirectory: Boolean = false,
    val packAsTarOnSend: Boolean = false,
    // Receive state
    val targetDirUri: Uri? = null,
    val targetDirName: String? = "Downloads",
    val targetFileUri: Uri? = null,
    val targetFileName: String? = null,
    val extractTarOnReceive: Boolean = false,
    // Remote transfer state
    val remotePairingCode: String = RemoteRelayManager.generatePairingCode(),
    val remoteTransferMode: RemoteTransferMode = RemoteTransferMode.LIVE_RELAY,
    val pinConfirmation: PinConfirmationState? = null,
    // Transfer state
    val isTransferring: Boolean = false,
    val progress: TransferProgress? = null,
    val logs: List<String> = emptyList(),
    val errorMessage: String? = null,
    val statusMessage: String? = null
)

class NetcatViewModel(application: Application) : AndroidViewModel(application) {

    val userSettings = UserSettings(application)
    private val nsdDiscoveryManager = NsdDiscoveryManager(application)
    private val p2pWifiManager = P2pWifiManager(application)

    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = nsdDiscoveryManager.discoveredDevices
    val isSearchingNsd: StateFlow<Boolean> = nsdDiscoveryManager.isSearching

    val p2pPeers: StateFlow<List<WifiP2pDevice>> = p2pWifiManager.p2pPeers
    val isP2pSearching: StateFlow<Boolean> = p2pWifiManager.isSearching
    val p2pConnectionInfo: StateFlow<WifiP2pInfo?> = p2pWifiManager.connectionInfo
    val isP2pEnabled: StateFlow<Boolean> = p2pWifiManager.isP2pEnabled

    private val _uiState = MutableStateFlow(NetcatUiState())
    val uiState: StateFlow<NetcatUiState> = _uiState.asStateFlow()

    private var activeTransferJob: Job? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    init {
        refreshLocalIps()
        addLog("Netcat Android initialized.")

        // Set default receiving directory to Downloads
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()
        val downloadsUri = Uri.fromFile(downloadsDir)

        val initialScreen = if (userSettings.isAdvancedMode) AppScreen.ADVANCED_NETCAT else AppScreen.SIMPLE_TRANSFER

        _uiState.update {
            it.copy(
                activeScreen = initialScreen,
                targetDirUri = downloadsUri,
                targetDirName = "Downloads"
            )
        }
    }

    fun navigateTo(screen: AppScreen) {
        _uiState.update { it.copy(activeScreen = screen) }
    }

    fun toggleAdvancedMode(enabled: Boolean) {
        userSettings.isAdvancedMode = enabled
        if (enabled) {
            navigateTo(AppScreen.ADVANCED_NETCAT)
        } else {
            navigateTo(AppScreen.SIMPLE_TRANSFER)
        }
    }

    fun respondPinConfirmation(accepted: Boolean) {
        _uiState.value.pinConfirmation?.let { state ->
            state.onResult(accepted)
            _uiState.update { it.copy(pinConfirmation = null) }
        }
    }

    fun setRemoteTransferMode(mode: RemoteTransferMode) {
        if (_uiState.value.isTransferring) {
            _uiState.update { it.copy(remoteTransferMode = mode) }
            return
        }
        // Live and Cloud Staging use different code formats (10-digit vs
        // channel + base32 key), so regenerate a matching code on switch.
        _uiState.update {
            it.copy(
                remoteTransferMode = mode,
                remotePairingCode = freshCodeFor(mode)
            )
        }
    }

    private fun freshCodeFor(mode: RemoteTransferMode): String =
        if (mode == RemoteTransferMode.UPLOAD_AND_CLOSE) {
            RemoteRelayManager.generateStagingCode().asText()
        } else {
            RemoteRelayManager.generatePairingCode()
        }

    fun checkStoragePermission(context: Context) {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        _uiState.update { it.copy(hasStoragePermission = granted) }
    }

    fun refreshLocalIps() {
        viewModelScope.launch {
            val ips = NetworkUtils.getLocalIpAddresses()
            _uiState.update { it.copy(localIps = ips) }
        }
    }

    fun refreshNsdDiscovery() {
        nsdDiscoveryManager.startDiscovery()
    }

    fun stopNsdDiscovery() {
        nsdDiscoveryManager.stopDiscovery()
    }

    fun startNsdAdvertising() {
        val portInt = userSettings.defaultPort.toIntOrNull() ?: 8080
        nsdDiscoveryManager.registerService(userSettings.deviceName, portInt)
    }

    fun stopNsdAdvertising() {
        nsdDiscoveryManager.unregisterService()
    }

    fun refreshP2pDiscovery() {
        p2pWifiManager.startDiscovery()
    }

    fun stopP2pDiscovery() {
        p2pWifiManager.stopDiscovery()
    }

    fun connectP2pAndSend(context: Context, device: WifiP2pDevice) {
        if (_uiState.value.sourceUri == null) {
            addLog("ERROR: Please pick a file or folder to send first.")
            return
        }
        addLog("Connecting to Wi-Fi Direct peer ${device.deviceName}...")
        p2pWifiManager.connectToDevice(
            device = device,
            onSuccess = {
                addLog("P2P connection initiated with ${device.deviceName}. Waiting for Group Owner IP...")
                viewModelScope.launch {
                    p2pConnectionInfo.collect { info ->
                        if (info?.groupOwnerAddress != null) {
                            val goIp = info.groupOwnerAddress.hostAddress ?: "192.168.49.1"
                            addLog("Connected to P2P Group Owner ($goIp)! Starting transfer...")
                            setRole(ConnectionRole.CLIENT)
                            setRemoteHost(goIp)
                            setPort(userSettings.defaultPort)
                            setPackAsTarOnSend(true)
                            startSend(context)
                        }
                    }
                }
            },
            onFailure = {
                addLog("ERROR: Failed to establish Wi-Fi Direct connection. Connecting to default P2P IP 192.168.49.1...")
                connectDirectP2pGo(context)
            }
        )
    }

    fun connectDirectP2pGo(context: Context, customIp: String = "192.168.49.1") {
        if (_uiState.value.sourceUri == null) {
            addLog("ERROR: Please pick a file or folder to send first.")
            return
        }
        addLog("Connecting directly to P2P Group Owner ($customIp)...")
        setRole(ConnectionRole.CLIENT)
        setRemoteHost(customIp)
        setPort(userSettings.defaultPort)
        setPackAsTarOnSend(true)
        startSend(context)
    }

    fun startP2pReceive(context: Context) {
        p2pWifiManager.createGroup(
            onSuccess = {
                addLog("Wi-Fi Direct Group Owner created (192.168.49.1). Waiting for incoming P2P connection...")
                startLocalReceive(context)
            },
            onFailure = {
                addLog("Starting P2P listener on port ${userSettings.defaultPort}...")
                startLocalReceive(context)
            }
        )
    }

    fun generateNewPairingCode() {
        if (_uiState.value.isTransferring) return
        val newCode = freshCodeFor(_uiState.value.remoteTransferMode)
        _uiState.update { it.copy(remotePairingCode = newCode) }
    }

    fun sendToDiscoveredDevice(context: Context, device: DiscoveredDevice) {
        if (_uiState.value.sourceUri == null) {
            addLog("ERROR: Please pick a file or folder to send first.")
            return
        }
        setRole(ConnectionRole.CLIENT)
        setRemoteHost(device.hostAddress)
        setPort(device.port.toString())
        setPackAsTarOnSend(true) // Always pack as TAR in Simple mode to preserve filename
        addLog("Initiating local transfer to ${device.deviceName} (${device.hostAddress}:${device.port})...")
        startSend(context)
    }

    fun startLocalReceive(context: Context) {
        if (_uiState.value.targetDirUri == null && _uiState.value.targetFileUri == null) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            setTargetDir(Uri.fromFile(downloadsDir), "Downloads")
        }
        setRole(ConnectionRole.SERVER)
        setPort(userSettings.defaultPort)
        setExtractTarOnReceive(true) // Auto extract TAR in Simple mode
        addLog("Starting local server listener on port ${userSettings.defaultPort}...")
        startReceive(context)
    }

    fun startRemoteSend(context: Context) {
        val state = _uiState.value
        val sourceUri = state.sourceUri
        if (sourceUri == null) {
            addLog("ERROR: Please pick a file or folder to send first.")
            return
        }

        val mode = state.remoteTransferMode

        // Calculate exact size of file or folder tree
        val totalBytes = UriUtils.calculateTotalUriSize(context, sourceUri, state.sourceIsDirectory)

        // Cloud Staging size cap. Must not exceed the relay's own MAX_STORAGE_MB
        // (200 MB by default) or the upload is accepted here then rejected
        // mid-stream by the relay with a confusing late error.
        if (mode == RemoteTransferMode.UPLOAD_AND_CLOSE) {
            val maxCloudStagingBytes = 200L * 1024 * 1024 // keep in sync with relay.conf MAX_STORAGE_MB
            if (totalBytes > maxCloudStagingBytes) {
                val limitMessage = "Cloud Staging (Upload & Close) is limited to 200 MB. Switch to Live Direct Relay for larger files!"
                addLog("ERROR: $limitMessage")
                _uiState.update { it.copy(errorMessage = limitMessage) }
                return
            }
        }

        val vpsIp = userSettings.vpsRelayIp
        val code = state.remotePairingCode
        setRole(ConnectionRole.CLIENT)
        setRemoteHost(vpsIp)
        setPort(userSettings.vpsRelayPort)
        setPackAsTarOnSend(true)
        addLog("Initiating Remote Transfer ($mode) via VPS Relay ($vpsIp) using code: $code...")
        startTransferJob(
            context = context,
            direction = TransferDirection.SEND,
            port = userSettings.vpsRelayPort.toIntOrNull() ?: 8080,
            remoteHost = vpsIp,
            remotePairingCode = code,
            remoteTransferMode = mode
        )
    }

    fun startRemoteReceive(context: Context, inputCode: String) {
        if (_uiState.value.targetDirUri == null && _uiState.value.targetFileUri == null) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            setTargetDir(Uri.fromFile(downloadsDir), "Downloads")
        }
        val vpsIp = userSettings.vpsRelayIp
        setRole(ConnectionRole.CLIENT)
        setRemoteHost(vpsIp)
        setPort(userSettings.vpsRelayPort)
        setExtractTarOnReceive(true)
        addLog("Connecting to VPS Relay ($vpsIp) to receive remote transfer for code: $inputCode...")
        startTransferJob(
            context = context,
            direction = TransferDirection.RECEIVE,
            port = userSettings.vpsRelayPort.toIntOrNull() ?: 8080,
            remoteHost = vpsIp,
            remotePairingCode = inputCode,
            remoteTransferMode = RemoteTransferMode.LIVE_RELAY
        )
    }

    fun setPort(port: String) {
        _uiState.update { it.copy(port = port.filter { char -> char.isDigit() }) }
    }

    fun setRemoteHost(host: String) {
        _uiState.update { it.copy(remoteHost = host.trim()) }
    }

    fun setRole(role: ConnectionRole) {
        _uiState.update { it.copy(role = role) }
    }

    fun setSource(uri: Uri?, name: String?, isDirectory: Boolean) {
        _uiState.update {
            it.copy(
                sourceUri = uri,
                sourceName = name,
                sourceIsDirectory = isDirectory,
                packAsTarOnSend = if (isDirectory) true else it.packAsTarOnSend
            )
        }
        if (name != null) {
            addLog("Selected source ${if (isDirectory) "directory" else "file"}: $name")
        }
    }

    fun setPackAsTarOnSend(pack: Boolean) {
        _uiState.update { it.copy(packAsTarOnSend = pack) }
    }

    fun setTargetDir(uri: Uri?, name: String?) {
        _uiState.update {
            it.copy(
                targetDirUri = uri,
                targetDirName = name
            )
        }
        if (name != null) {
            addLog("Selected receive target directory: $name")
        }
    }

    fun setTargetFile(uri: Uri?, name: String?) {
        _uiState.update {
            it.copy(
                targetFileUri = uri,
                targetFileName = name
            )
        }
        if (name != null) {
            addLog("Selected receive target file: $name")
        }
    }

    fun setExtractTarOnReceive(extract: Boolean) {
        _uiState.update { it.copy(extractTarOnReceive = extract) }
    }

    fun addLog(msg: String) {
        val time = timeFormat.format(Date())
        val entry = "[$time] $msg"
        _uiState.update { state ->
            state.copy(logs = state.logs + entry)
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun startSend(context: Context) {
        val currentState = _uiState.value
        val portInt = currentState.port.toIntOrNull() ?: 8080

        if (currentState.role == ConnectionRole.CLIENT && currentState.remoteHost.isBlank()) {
            addLog("ERROR: Client mode requires a Remote Host IP address.")
            return
        }

        if (currentState.sourceUri == null) {
            addLog("ERROR: Please pick a file or directory to send.")
            return
        }

        startTransferJob(
            context = context,
            direction = TransferDirection.SEND,
            port = portInt,
            remoteHost = currentState.remoteHost
        )
    }

    fun startReceive(context: Context) {
        val currentState = _uiState.value
        val portInt = currentState.port.toIntOrNull() ?: 8080

        if (currentState.role == ConnectionRole.CLIENT && currentState.remoteHost.isBlank()) {
            addLog("ERROR: Client mode requires a Remote Host IP address.")
            return
        }

        if (currentState.extractTarOnReceive && currentState.targetDirUri == null && currentState.targetFileUri == null) {
            addLog("ERROR: TAR extraction requires selecting a target directory.")
            return
        }

        if (!currentState.extractTarOnReceive && currentState.targetDirUri == null && currentState.targetFileUri == null) {
            addLog("ERROR: Please pick a target file location or directory to receive data.")
            return
        }

        startTransferJob(
            context = context,
            direction = TransferDirection.RECEIVE,
            port = portInt,
            remoteHost = currentState.remoteHost
        )
    }

    private fun startTransferJob(
        context: Context,
        direction: TransferDirection,
        port: Int,
        remoteHost: String,
        remotePairingCode: String? = null,
        remoteTransferMode: RemoteTransferMode = RemoteTransferMode.LIVE_RELAY
    ) {
        activeTransferJob?.cancel()

        _uiState.update {
            it.copy(
                isTransferring = true,
                progress = TransferProgress(0, 0.0),
                errorMessage = null,
                statusMessage = null,
                pinConfirmation = null
            )
        }

        val state = _uiState.value

        addLog("Starting ${direction.name} operation (${state.role.name} mode)...")
        TransferService.start(context.applicationContext, "Starting ${direction.name} transfer...")

        activeTransferJob = viewModelScope.launch {
            try {
                NetcatTransferEngine.executeTransfer(
                    context = context,
                    role = state.role,
                    direction = direction,
                    port = port,
                    remoteHost = remoteHost,
                    remotePairingCode = remotePairingCode,
                    remoteTransferMode = remoteTransferMode,
                    sourceUri = state.sourceUri,
                    sourceIsDirectory = state.sourceIsDirectory,
                    packAsTarOnSend = state.packAsTarOnSend,
                    targetDirectoryUri = state.targetDirUri,
                    targetFileUri = state.targetFileUri,
                    extractTarOnReceive = state.extractTarOnReceive,
                    onLog = { msg -> addLog(msg) },
                    onProgress = { p ->
                        _uiState.update { it.copy(progress = p) }
                        TransferService.update(
                            context.applicationContext,
                            "Transferred: ${formatBytes(p.bytesTransferred)} | Speed: ${formatSpeed(p.speedBps)}"
                        )
                    },
                    onRequestTransferConfirmation = if (state.activeScreen == AppScreen.SIMPLE_TRANSFER) {
                        { promptText, peerName ->
                            suspendCancellableCoroutine { continuation ->
                                _uiState.update {
                                    it.copy(
                                        pinConfirmation = PinConfirmationState(
                                            promptText = promptText,
                                            peerDeviceName = peerName,
                                            isReceiver = (direction == TransferDirection.RECEIVE),
                                            onResult = { accepted ->
                                                if (continuation.isActive) {
                                                    continuation.resume(accepted)
                                                }
                                            }
                                        )
                                    )
                                }
                            }
                        }
                    } else null,
                    onSuccessMessage = { msg ->
                        _uiState.update { it.copy(statusMessage = msg) }
                    },
                    onNewPairingCode = { freshCode ->
                        _uiState.update { it.copy(remotePairingCode = freshCode) }
                    }
                )
            } catch (e: Exception) {
                val msg = e.message ?: e.toString()
                if (!msg.contains("StandaloneCoroutine", ignoreCase = true) &&
                    !msg.contains("JobCancellationException", ignoreCase = true) &&
                    !msg.contains("Socket closed", ignoreCase = true)
                ) {
                    _uiState.update { it.copy(errorMessage = msg) }
                }
            } finally {
                _uiState.update {
                    it.copy(isTransferring = false, pinConfirmation = null)
                }
                TransferService.stop(context.applicationContext)
            }
        }
    }

    fun cancelTransfer() {
        NetcatTransferEngine.cancelCurrentTransfer()
        activeTransferJob?.cancel()
        activeTransferJob = null
        _uiState.update {
            it.copy(
                isTransferring = false,
                progress = null,
                pinConfirmation = null
            )
        }
        addLog("Transfer cancelled by user.")
    }

    override fun onCleared() {
        super.onCleared()
        nsdDiscoveryManager.clear()
        p2pWifiManager.clear()
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val exp = (Math.log(bytes.toDouble()) / Math.log(1024.0)).toInt()
    val pre = "KMGTPE"[exp - 1]
    return String.format(Locale.getDefault(), "%.1f %cB", bytes / Math.pow(1024.0, exp.toDouble()), pre)
}

private fun formatSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 0) return "0 B/s"
    if (bytesPerSec < 1024) return String.format(Locale.getDefault(), "%.0f B/s", bytesPerSec)
    val exp = (Math.log(bytesPerSec) / Math.log(1024.0)).toInt()
    val pre = "KMGTPE"[exp - 1]
    return String.format(Locale.getDefault(), "%.1f %cB/s", bytesPerSec / Math.pow(1024.0, exp.toDouble()), pre)
}
