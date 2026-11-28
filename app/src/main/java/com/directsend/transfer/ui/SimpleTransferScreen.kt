package com.directsend.transfer.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.p2p.WifiP2pDevice
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.directsend.transfer.ads.AdBanner
import com.directsend.transfer.ads.AdManager
import com.directsend.transfer.discovery.DiscoveredDevice
import com.directsend.transfer.netcat.NetcatViewModel
import com.directsend.transfer.remote.RemoteRelayManager
import com.directsend.transfer.remote.RemoteTransferMode
import java.util.Locale

enum class TransferMethod {
    LOCAL_DISCOVERY,
    // OFFLINE_P2P, // Commented out for future implementation
    REMOTE_CODE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimpleTransferScreen(
    viewModel: NetcatViewModel,
    onPickSendFile: () -> Unit,
    onPickSendDirectory: () -> Unit,
    onPickReceiveDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    onRequestNearbyPermissions: () -> Unit = {},
    onRequestCameraPermission: ((() -> Unit) -> Unit) = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    val allDiscoveredDevices by viewModel.discoveredDevices.collectAsState()
    val isSearchingNsd by viewModel.isSearchingNsd.collectAsState()

    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val isPremium = viewModel.userSettings.isPremium

    // Filter out user's own device from nearby list
    val ownDeviceName = viewModel.userSettings.deviceName
    val ownIps = uiState.localIps.map { it.ipAddress }
    val filteredDiscoveredDevices = allDiscoveredDevices.filterNot { device ->
        device.deviceName.equals(ownDeviceName, ignoreCase = true) || ownIps.contains(device.hostAddress)
    }

    var selectedTabIndex by remember { mutableIntStateOf(0) } // 0 = SEND, 1 = RECEIVE
    var transferMethod by remember { mutableStateOf(TransferMethod.LOCAL_DISCOVERY) }
    var inputRemoteCode by remember { mutableStateOf("") }
    var showQrDialog by remember { mutableStateOf(false) }
    var showCameraXDialog by remember { mutableStateOf(false) }

    fun parseAndSetQrCode(rawValue: String?) {
        when (val parsed = RemoteRelayManager.parseQr(rawValue)) {
            is RemoteRelayManager.ParsedQr.Live -> inputRemoteCode = parsed.code
            is RemoteRelayManager.ParsedQr.Staging -> inputRemoteCode = parsed.code.asText()
            null -> Toast.makeText(context, "Invalid QR Code", Toast.LENGTH_SHORT).show()
        }
    }

    fun launchQrScannerWithFallback() {
        var gmsAttempted = false
        try {
            val activity = context.findActivity()
            if (activity != null) {
                val options = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                    .build()
                val scanner = com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(activity, options)
                gmsAttempted = true
                scanner.startScan()
                    .addOnSuccessListener { barcode ->
                        parseAndSetQrCode(barcode.rawValue)
                    }
                    .addOnFailureListener { e ->
                        Log.w("DirectSend", "GmsBarcodeScanner failed ($e). Falling back to CameraX ML Kit...", e)
                        // Fallback to CameraX ML Kit Scanner
                        onRequestCameraPermission {
                            showCameraXDialog = true
                        }
                    }
            }
        } catch (e: Exception) {
            Log.w("DirectSend", "GmsBarcodeScanner exception ($e). Falling back to CameraX ML Kit...", e)
        }

        if (!gmsAttempted) {
            // Fallback directly to CameraX ML Kit
            onRequestCameraPermission {
                showCameraXDialog = true
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("DirectSend", fontWeight = FontWeight.Bold)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings"
                        )
                    }
                }
            )
        },
        bottomBar = {
            // Google AdMob Banner Ad at bottom of Simple Transfer Screen (Hidden if Premium)
            AdBanner(isPremium = isPremium)
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Storage Access Banner if permission missing
            if (!uiState.hasStoragePermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Storage Access Required",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "All Files Access is required to read and save files properly.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = onRequestStoragePermission,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Text("Grant Permission")
                        }
                    }
                }
            }

            // Tab Row: SEND vs RECEIVE
            TabRow(
                selectedTabIndex = selectedTabIndex,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.clip(RoundedCornerShape(12.dp))
            ) {
                Tab(
                    selected = selectedTabIndex == 0,
                    onClick = { selectedTabIndex = 0 },
                    text = { Text("SEND", fontWeight = FontWeight.Bold, fontSize = 16.sp) }
                )
                Tab(
                    selected = selectedTabIndex == 1,
                    onClick = { selectedTabIndex = 1 },
                    text = { Text("RECEIVE", fontWeight = FontWeight.Bold, fontSize = 16.sp) }
                )
            }

            // Transfer Method Chips (Local vs Remote)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Mode:",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FilterChip(
                    selected = transferMethod == TransferMethod.LOCAL_DISCOVERY,
                    onClick = { transferMethod = TransferMethod.LOCAL_DISCOVERY },
                    label = { Text("Local (Wi-Fi)") }
                )

                FilterChip(
                    selected = transferMethod == TransferMethod.REMOTE_CODE,
                    onClick = { transferMethod = TransferMethod.REMOTE_CODE },
                    label = { Text("Remote") }
                )
            }

            // TAB CONTENT
            if (selectedTabIndex == 0) {
                // ==================== SEND TAB ====================
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "1. Select Item to Send",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onPickSendFile,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Pick File")
                            }
                            OutlinedButton(
                                onClick = onPickSendDirectory,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Pick Folder")
                            }
                        }

                        if (uiState.sourceName != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            text = uiState.sourceName ?: "",
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                        Text(
                                            text = if (uiState.sourceIsDirectory) "Folder" else "File",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Step 2: Destination Device
                if (transferMethod == TransferMethod.LOCAL_DISCOVERY) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "2. Select Nearby Device (Wi-Fi)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                IconButton(onClick = { viewModel.refreshNsdDiscovery() }) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Refresh"
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            if (filteredDiscoveredDevices.isEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(vertical = 16.dp)
                                ) {
                                    if (isSearchingNsd) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(24.dp),
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Text(
                                            text = "Searching for nearby devices on local network...",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.outline
                                        )
                                    } else {
                                        Text(
                                            text = "No nearby devices found. Make sure the receiving device is in 'RECEIVE' mode on same Wi-Fi.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.outline
                                        )
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    filteredDiscoveredDevices.forEach { device: DiscoveredDevice ->
                                        DiscoveredDeviceCard(
                                            device = device,
                                            onSend = {
                                                AdManager.showInterstitial(context, isPremium = isPremium) {
                                                    viewModel.sendToDiscoveredDevice(context, device)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // REMOTE TRANSFER MODE SELECTOR
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "2. Select Remote Mode",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(8.dp))

                            FilterChip(
                                selected = uiState.remoteTransferMode == RemoteTransferMode.LIVE_RELAY,
                                onClick = { viewModel.setRemoteTransferMode(RemoteTransferMode.LIVE_RELAY) },
                                label = {
                                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                        Text("Live Direct Relay (Recommended)", fontWeight = FontWeight.Bold)
                                        Text(
                                            "Fastest. End to end encrypted with no file stored on server. Both devices must keep the app open.",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            FilterChip(
                                selected = uiState.remoteTransferMode == RemoteTransferMode.UPLOAD_AND_CLOSE,
                                onClick = { viewModel.setRemoteTransferMode(RemoteTransferMode.UPLOAD_AND_CLOSE) },
                                label = {
                                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                        Text("Upload & Close (Cloud Staging)", fontWeight = FontWeight.Bold)
                                        Text(
                                            "You can upload now and close the app. End to end encrypted. Files are auto deleted upon download or 1 hour.",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    // REMOTE CODE MODE FOR SENDER
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "3. Remote Transfer Code",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = "Share this code or QR with the receiving device:",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(12.dp))

                            val currentCode = uiState.remotePairingCode
                            Text(
                                text = RemoteRelayManager.formatDisplayCode(currentCode),
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                                letterSpacing = 2.sp
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        clipboardManager.setText(AnnotatedString(currentCode))
                                        Toast.makeText(context, "Code copied to clipboard", Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Icon(imageVector = Icons.Default.Share, contentDescription = null)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Copy")
                                }
                                OutlinedButton(onClick = { showQrDialog = true }) {
                                    Text("Show QR")
                                }
                                OutlinedButton(
                                    onClick = { viewModel.generateNewPairingCode() },
                                    enabled = !uiState.isTransferring
                                ) {
                                    Text("New Code")
                                }
                            }

                            Spacer(modifier = Modifier.height(16.dp))

                            Button(
                                onClick = {
                                    AdManager.showInterstitial(context, isPremium = isPremium) {
                                        viewModel.startRemoteSend(context)
                                    }
                                },
                                enabled = uiState.sourceUri != null && !uiState.isTransferring,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(imageVector = Icons.AutoMirrored.Filled.Send, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    if (uiState.remoteTransferMode == RemoteTransferMode.UPLOAD_AND_CLOSE)
                                        "UPLOAD & CLOSE"
                                    else
                                        "START REMOTE TRANSFER"
                                )
                            }
                        }
                    }
                }
            } else {
                // ==================== RECEIVE TAB ====================
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "1. Destination Folder",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = onPickReceiveDirectory,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Select Target Directory")
                        }

                        if (uiState.targetDirName != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Saving into: ${uiState.targetDirName}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                if (transferMethod == TransferMethod.LOCAL_DISCOVERY) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "2. Local Receiving Status (Wi-Fi)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(12.dp))

                            if (uiState.isTransferring) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Listening for incoming connections...",
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            } else {
                                Text(
                                    text = "Tap 'START RECEIVING' to listen for incoming files on local Wi-Fi.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            val devName = viewModel.userSettings.deviceName
                            Text(
                                text = "Visible to senders as '$devName'",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )

                            Spacer(modifier = Modifier.height(16.dp))

                            if (uiState.isTransferring) {
                                Button(
                                    onClick = { viewModel.cancelTransfer() },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("STOP RECEIVING")
                                }
                            } else {
                                Button(
                                    onClick = {
                                        AdManager.showInterstitial(context, isPremium = isPremium) {
                                            viewModel.startLocalReceive(context)
                                        }
                                    },
                                    enabled = uiState.targetDirUri != null,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("START RECEIVING")
                                }
                            }
                        }
                    }
                } else {
                    // REMOTE CODE MODE FOR RECEIVER
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "2. Enter Remote Transfer Code",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = inputRemoteCode,
                                    // Keep letters + digits so both a 10-digit live code and a
                                    // longer Cloud Staging code (channel + base32 key) can be typed.
                                    onValueChange = { inputRemoteCode = it.filter { c -> c.isLetterOrDigit() }.uppercase() },
                                    label = { Text("Transfer Code") },
                                    placeholder = { Text("e.g. 1234567890") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true
                                )

                                Spacer(modifier = Modifier.width(8.dp))

                                OutlinedButton(
                                    onClick = {
                                        launchQrScannerWithFallback()
                                    },
                                    modifier = Modifier.padding(top = 8.dp)
                                ) {
                                    Text("Scan QR")
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            Button(
                                onClick = {
                                    AdManager.showInterstitial(context, isPremium = isPremium) {
                                        viewModel.startRemoteReceive(context, inputRemoteCode)
                                    }
                                },
                                enabled = RemoteRelayManager.isCompleteReceiveCode(inputRemoteCode) && uiState.targetDirUri != null && !uiState.isTransferring,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("CONNECT & RECEIVE")
                            }
                        }
                    }
                }
            }

            // ACTIVE TRANSFER PROGRESS CARD
            if (uiState.isTransferring && uiState.progress != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = if (selectedTabIndex == 0) "Sending file..." else "Receiving file...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        uiState.progress?.let { p ->
                            if (p.currentFileName.isNotEmpty() && p.currentFileName != "done" && p.currentFileName != "received_file") {
                                Text(
                                    text = p.currentFileName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                            }

                            Text(
                                text = "Transferred: ${formatBytes(p.bytesTransferred)} | Speed: ${formatSpeed(p.speedBps)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        // Progress bar positioned directly above the Cancel Transfer button!
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

                        Spacer(modifier = Modifier.height(12.dp))

                        Button(
                            onClick = { viewModel.cancelTransfer() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Text("Cancel Transfer")
                        }
                    }
                }
            }

            // TRANSFER CONFIRMATION DIALOG (EMOJI-FREE)
            uiState.pinConfirmation?.let { confirmState ->
                AlertDialog(
                    onDismissRequest = { viewModel.respondPinConfirmation(false) },
                    title = {
                        Text(
                            text = "Incoming File Transfer",
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp
                        )
                    },
                    text = {
                        Text(
                            text = confirmState.promptText,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Start
                        )
                    },
                    confirmButton = {
                        Button(onClick = { viewModel.respondPinConfirmation(true) }) {
                            Text("Confirm")
                        }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = { viewModel.respondPinConfirmation(false) }) {
                            Text("Decline")
                        }
                    }
                )
            }

            // Error Dialog
            if (uiState.errorMessage != null) {
                AlertDialog(
                    onDismissRequest = { viewModel.clearError() },
                    title = { Text("Transfer Failed", fontWeight = FontWeight.Bold) },
                    text = { Text(uiState.errorMessage ?: "") },
                    confirmButton = {
                        Button(onClick = { viewModel.clearError() }) {
                            Text("OK")
                        }
                    }
                )
            }

            // Success Dialog
            if (uiState.statusMessage != null) {
                AlertDialog(
                    onDismissRequest = { viewModel.clearStatus() },
                    title = { Text("Transfer Completed", fontWeight = FontWeight.Bold) },
                    text = { Text(uiState.statusMessage ?: "") },
                    confirmButton = {
                        Button(onClick = { viewModel.clearStatus() }) {
                            Text("Done")
                        }
                    }
                )
            }

            // Sender QR Code Dialog
            if (showQrDialog) {
                val currentCode = uiState.remotePairingCode
                val qrBitmap = remember(currentCode) {
                    QrUtils.generateQrBitmap(RemoteRelayManager.encodeQr(currentCode), 512)
                }
                AlertDialog(
                    onDismissRequest = { showQrDialog = false },
                    title = { Text("Scan QR Code", fontWeight = FontWeight.Bold) },
                    text = {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            qrBitmap?.let { bmp ->
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Pairing Code QR",
                                    modifier = Modifier.size(220.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = RemoteRelayManager.formatDisplayCode(currentCode),
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    },
                    confirmButton = {
                        Button(onClick = { showQrDialog = false }) {
                            Text("Close")
                        }
                    }
                )
            }

            // Embedded CameraX + ML Kit QR Scanner Fallback Dialog
            if (showCameraXDialog) {
                CameraXQrScannerDialog(
                    onQrCodeScanned = { rawValue ->
                        parseAndSetQrCode(rawValue)
                        showCameraXDialog = false
                    },
                    onDismiss = { showCameraXDialog = false }
                )
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
private fun DiscoveredDeviceCard(
    device: DiscoveredDevice,
    onSend: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.deviceName,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${device.hostAddress}:${device.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Button(
                onClick = onSend,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Send", maxLines = 1)
            }
        }
    }
}

@Composable
private fun P2pDeviceCard(
    device: WifiP2pDevice,
    onSend: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.deviceName.ifBlank { "Wi-Fi Direct Peer" },
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Address: ${device.deviceAddress}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Button(
                onClick = onSend,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Connect & Send", maxLines = 1)
            }
        }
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
