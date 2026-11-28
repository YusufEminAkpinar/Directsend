package com.directsend.transfer.netcat

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedNetcatScreen(
    viewModel: NetcatViewModel,
    onNavigateBack: () -> Unit,
    onPickSendFile: () -> Unit,
    onPickSendDirectory: () -> Unit,
    onPickReceiveDirectory: () -> Unit,
    onPickReceiveFile: () -> Unit,
    onRequestStoragePermission: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    LaunchedEffect(Unit) {
        viewModel.checkStoragePermission(context)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Classic Netcat Mode", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                actions = {
                    Button(
                        onClick = { viewModel.refreshLocalIps() },
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        Text("Refresh IPs")
                    }
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings"
                        )
                    }
                }
            )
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
            // Storage Permission Warning Banner
            if (!uiState.hasStoragePermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "⚠️ Grant Storage Access for PDFs & Documents",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Samsung devices require 'All Files Access' permission to read non-media files like PDFs, ZIPs, and TAR archives.",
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
                            Text("Grant All Files Access")
                        }
                    }
                }
            }

            // Local IP Info Section
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Your Local IP Addresses:",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (uiState.localIps.isEmpty()) {
                        Text(
                            text = "No active local IPv4 connections found.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.outline
                        )
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            uiState.localIps.forEach { ipInfo ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        clipboardManager.setText(AnnotatedString(ipInfo.ipAddress))
                                        Toast.makeText(
                                            context,
                                            "Copied ${ipInfo.ipAddress} to clipboard",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    label = {
                                        Text("${ipInfo.label}: ${ipInfo.ipAddress}")
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Connection Mode & Port Settings
            Card(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Connection Mode & Network Config",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Role:", fontWeight = FontWeight.SemiBold)
                        FilterChip(
                            selected = uiState.role == ConnectionRole.SERVER,
                            onClick = { viewModel.setRole(ConnectionRole.SERVER) },
                            label = { Text("Server (Listen)") }
                        )
                        FilterChip(
                            selected = uiState.role == ConnectionRole.CLIENT,
                            onClick = { viewModel.setRole(ConnectionRole.CLIENT) },
                            label = { Text("Client (Connect)") }
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = uiState.port,
                            onValueChange = { viewModel.setPort(it) },
                            label = { Text("Port") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(0.4f),
                            singleLine = true
                        )

                        OutlinedTextField(
                            value = uiState.remoteHost,
                            onValueChange = { viewModel.setRemoteHost(it) },
                            label = { Text("Remote Host IP") },
                            placeholder = { Text("192.168.43.1") },
                            enabled = uiState.role == ConnectionRole.CLIENT,
                            modifier = Modifier.weight(0.6f),
                            singleLine = true
                        )
                    }
                }
            }

            // Send & Receive File Selection Cards
            Card(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "File / TAR Archive Options",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // SEND SECTION
                    Text(
                        text = "Send Source:",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = onPickSendFile) {
                            Text("Pick File")
                        }
                        OutlinedButton(onClick = onPickSendDirectory) {
                            Text("Pick Folder (TAR)")
                        }
                    }

                    if (uiState.sourceName != null) {
                        Text(
                            text = "Selected: ${uiState.sourceName} ${if (uiState.sourceIsDirectory) "(Directory)" else ""}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = uiState.packAsTarOnSend,
                            onCheckedChange = { viewModel.setPackAsTarOnSend(it) }
                        )
                        Text("Pack as TAR archive before sending")
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // RECEIVE SECTION
                    Text(
                        text = "Receive Destination:",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = onPickReceiveDirectory) {
                            Text("Pick Output Folder")
                        }
                        OutlinedButton(onClick = onPickReceiveFile) {
                            Text("Pick Target File")
                        }
                    }

                    val recName = uiState.targetDirName ?: uiState.targetFileName
                    if (recName != null) {
                        Text(
                            text = "Destination: $recName",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Switch(
                            checked = uiState.extractTarOnReceive,
                            onCheckedChange = { viewModel.setExtractTarOnReceive(it) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Extract incoming TAR archive automatically")
                    }
                }
            }

            // Transfer Status & Main Buttons
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (uiState.isTransferring) {
                        Text(
                            text = "Transfer in progress...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(8.dp))

                        uiState.progress?.let { p ->
                            Text(
                                text = "Transferred: ${formatBytes(p.bytesTransferred)} | Speed: ${formatSpeed(p.speedBps)}",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            if (p.currentFileName.isNotEmpty()) {
                                Text(
                                    text = "Current: ${p.currentFileName}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Button(
                            onClick = { viewModel.cancelTransfer() },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text("Cancel Transfer")
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = { viewModel.startSend(context) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("SEND", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }

                            Button(
                                onClick = { viewModel.startReceive(context) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.secondary
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("RECEIVE", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }
                        }
                    }
                }
            }

            // Netcat Log Window
            Card(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Netcat Console Log",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Row {
                            Button(
                                onClick = {
                                    val fullLog = uiState.logs.joinToString("\n")
                                    clipboardManager.setText(AnnotatedString(fullLog))
                                    Toast.makeText(context, "Log copied to clipboard", Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Text("Copy")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(onClick = { viewModel.clearLogs() }) {
                                Text("Clear")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF1E1E1E))
                            .padding(8.dp)
                    ) {
                        val listState = rememberLazyListState()

                        LaunchedEffect(uiState.logs.size) {
                            if (uiState.logs.isNotEmpty()) {
                                listState.animateScrollToItem(uiState.logs.size - 1)
                            }
                        }

                        LazyColumn(state = listState) {
                            items(uiState.logs) { logLine ->
                                Text(
                                    text = logLine,
                                    color = if (logLine.contains("ERROR")) Color(0xFFFF6B6B) else Color(0xFF4CAF50),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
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
