package com.directsend.transfer

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.documentfile.provider.DocumentFile
import com.directsend.transfer.ads.AdManager
import com.directsend.transfer.billing.BillingManager
import com.directsend.transfer.netcat.AdvancedNetcatScreen
import com.directsend.transfer.netcat.AppScreen
import com.directsend.transfer.netcat.NetcatViewModel
import com.directsend.transfer.netcat.UriUtils
import com.directsend.transfer.ui.SettingsScreen
import com.directsend.transfer.ui.SimpleTransferScreen
import com.directsend.transfer.ui.theme.NetcatAndroidTheme

class MainActivity : ComponentActivity() {

    private val viewModel: NetcatViewModel by viewModels()
    private lateinit var billingManager: BillingManager

    private var pendingCameraAction: (() -> Unit)? = null

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            pendingCameraAction?.invoke()
        } else {
            Toast.makeText(this, "Camera permission is required to scan QR codes", Toast.LENGTH_SHORT).show()
        }
        pendingCameraAction = null
    }

    private val pickSendFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            takePersistPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val name = getFileName(it)
            viewModel.setSource(it, name, isDirectory = false)
        }
    }

    private val pickSendDirectoryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            takePersistPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val name = getDirectoryName(it)
            viewModel.setSource(it, name, isDirectory = true)
        }
    }

    private val pickReceiveDirectoryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            takePersistPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val name = getDirectoryName(it)
            viewModel.setTargetDir(it, name)
        }
    }

    private val pickReceiveFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let {
            takePersistPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val name = getFileName(it)
            viewModel.setTargetFile(it, name)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AdManager.init(this)
        billingManager = BillingManager(this, viewModel.userSettings)
        handleSendIntent(intent)

        setContent {
            NetcatAndroidTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val uiState by viewModel.uiState.collectAsState()

                    // Intercept system back button / gesture when in Settings or Advanced Mode
                    BackHandler(enabled = uiState.activeScreen != AppScreen.SIMPLE_TRANSFER) {
                        when (uiState.activeScreen) {
                            AppScreen.ADVANCED_NETCAT -> viewModel.navigateTo(AppScreen.SETTINGS)
                            AppScreen.SETTINGS -> viewModel.navigateTo(AppScreen.SIMPLE_TRANSFER)
                            else -> viewModel.navigateTo(AppScreen.SIMPLE_TRANSFER)
                        }
                    }

                    when (uiState.activeScreen) {
                        AppScreen.SIMPLE_TRANSFER -> {
                            SimpleTransferScreen(
                                viewModel = viewModel,
                                onPickSendFile = { pickSendFileLauncher.launch(arrayOf("*/*")) },
                                onPickSendDirectory = { pickSendDirectoryLauncher.launch(null) },
                                onPickReceiveDirectory = { pickReceiveDirectoryLauncher.launch(null) },
                                onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
                                onRequestStoragePermission = { requestStoragePermission() },
                                onRequestCameraPermission = { action -> checkAndRequestCameraPermission(action) }
                            )
                        }

                        AppScreen.SETTINGS -> {
                            SettingsScreen(
                                userSettings = viewModel.userSettings,
                                onNavigateBack = { viewModel.navigateTo(AppScreen.SIMPLE_TRANSFER) },
                                onOpenAdvancedNetcatMode = { viewModel.navigateTo(AppScreen.ADVANCED_NETCAT) },
                                onBuyPremium = { billingManager.launchBillingFlow(this@MainActivity) }
                            )
                        }

                        AppScreen.ADVANCED_NETCAT -> {
                            AdvancedNetcatScreen(
                                viewModel = viewModel,
                                onNavigateBack = { viewModel.navigateTo(AppScreen.SETTINGS) },
                                onPickSendFile = { pickSendFileLauncher.launch(arrayOf("*/*")) },
                                onPickSendDirectory = { pickSendDirectoryLauncher.launch(null) },
                                onPickReceiveDirectory = { pickReceiveDirectoryLauncher.launch(null) },
                                onPickReceiveFile = { pickReceiveFileLauncher.launch("received_data.bin") },
                                onRequestStoragePermission = { requestStoragePermission() }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun checkAndRequestCameraPermission(onGranted: () -> Unit) {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
        } else {
            pendingCameraAction = onGranted
            requestCameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSendIntent(intent)
    }

    private fun handleSendIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action

        if (Intent.ACTION_SEND == action) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            uri?.let {
                takePersistPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val name = getFileName(it)
                viewModel.setSource(it, name, isDirectory = false)
                viewModel.addLog("Received shared file from System Share Sheet: $name")
            }
        } else if (Intent.ACTION_SEND_MULTIPLE == action) {
            val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            val firstUri = uris?.firstOrNull()
            firstUri?.let {
                takePersistPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val name = getFileName(it)
                viewModel.setSource(it, name, isDirectory = false)
                viewModel.addLog("Received ${uris.size} shared files from System Share Sheet.")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.checkStoragePermission(this)
        viewModel.startNsdAdvertising()
        viewModel.refreshNsdDiscovery()
    }

    override fun onPause() {
        super.onPause()
        viewModel.stopNsdAdvertising()
        viewModel.stopNsdDiscovery()
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                startActivity(intent)
            }
        }
    }

    private fun takePersistPermission(uri: Uri, flags: Int) {
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {}
    }

    private fun getFileName(uri: Uri): String {
        return UriUtils.getUriMetadata(this, uri).name
    }

    private fun getDirectoryName(uri: Uri): String {
        val docFile = DocumentFile.fromTreeUri(this, uri)
        return docFile?.name ?: uri.lastPathSegment ?: "folder"
    }
}
