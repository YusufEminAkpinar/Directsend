package com.directsend.transfer.discovery

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class P2pWifiManager(context: Context) {

    private val applicationContext = context.applicationContext
    private val wifiP2pManager: WifiP2pManager? =
        applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    private val _p2pPeers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val p2pPeers: StateFlow<List<WifiP2pDevice>> = _p2pPeers.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _connectionInfo = MutableStateFlow<WifiP2pInfo?>(null)
    val connectionInfo: StateFlow<WifiP2pInfo?> = _connectionInfo.asStateFlow()

    private val _isP2pEnabled = MutableStateFlow(false)
    val isP2pEnabled: StateFlow<Boolean> = _isP2pEnabled.asStateFlow()

    companion object {
        private const val TAG = "P2pWifiManager"

        fun isLocationEnabled(context: Context): Boolean {
            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                locationManager.isLocationEnabled
            } else {
                try {
                    val mode = Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE)
                    mode != Settings.Secure.LOCATION_MODE_OFF
                } catch (_: Exception) {
                    true
                }
            }
        }
    }

    init {
        initChannelAndReceiver()
    }

    private fun initChannelAndReceiver() {
        if (wifiP2pManager == null) return

        channel = wifiP2pManager.initialize(applicationContext, Looper.getMainLooper(), null)

        val intentFilter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }

        receiver = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                        _isP2pEnabled.value = (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED)
                    }

                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        val currentChannel = channel ?: return
                        wifiP2pManager.requestPeers(currentChannel) { peerList: WifiP2pDeviceList? ->
                            peerList?.deviceList?.let { devices ->
                                Log.d(TAG, "Discovered ${devices.size} Wi-Fi Direct peers.")
                                _p2pPeers.value = devices.toList()
                            }
                        }
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val currentChannel = channel ?: return
                        val networkInfo: NetworkInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                        }

                        if (networkInfo?.isConnected == true) {
                            wifiP2pManager.requestConnectionInfo(currentChannel) { info: WifiP2pInfo? ->
                                _connectionInfo.value = info
                                Log.d(TAG, "P2P Connected! Group Owner IP: ${info?.groupOwnerAddress?.hostAddress}")
                            }
                        } else {
                            _connectionInfo.value = null
                        }
                    }
                }
            }
        }

        try {
            applicationContext.registerReceiver(receiver, intentFilter)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register P2P receiver", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        val currentChannel = channel ?: return
        
        // Force restart peer discovery
        wifiP2pManager?.stopPeerDiscovery(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                initiatePeerDiscovery(currentChannel)
            }

            override fun onFailure(reasonCode: Int) {
                initiatePeerDiscovery(currentChannel)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun initiatePeerDiscovery(currentChannel: WifiP2pManager.Channel) {
        wifiP2pManager?.discoverPeers(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "Wi-Fi Direct peer discovery started successfully.")
                _isSearching.value = true
            }

            override fun onFailure(reasonCode: Int) {
                Log.e(TAG, "Wi-Fi Direct peer discovery failed with reason: $reasonCode")
                _isSearching.value = false
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        val currentChannel = channel ?: return
        wifiP2pManager?.stopPeerDiscovery(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _isSearching.value = false
            }

            override fun onFailure(reasonCode: Int) {
                _isSearching.value = false
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: WifiP2pDevice, onSuccess: (() -> Unit)? = null, onFailure: (() -> Unit)? = null) {
        val currentChannel = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
        }

        wifiP2pManager?.connect(currentChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "Connecting to Wi-Fi Direct peer ${device.deviceName}...")
                onSuccess?.invoke()
            }

            override fun onFailure(reasonCode: Int) {
                Log.e(TAG, "Failed to connect to P2P peer: $reasonCode")
                onFailure?.invoke()
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun createGroup(onSuccess: (() -> Unit)? = null, onFailure: (() -> Unit)? = null) {
        val currentChannel = channel ?: run {
            onFailure?.invoke()
            return
        }

        wifiP2pManager?.removeGroup(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                createNewGroup(currentChannel, onSuccess, onFailure)
            }

            override fun onFailure(reasonCode: Int) {
                createNewGroup(currentChannel, onSuccess, onFailure)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createNewGroup(currentChannel: WifiP2pManager.Channel, onSuccess: (() -> Unit)?, onFailure: (() -> Unit)?) {
        wifiP2pManager?.createGroup(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "Created Wi-Fi Direct Group Owner successfully.")
                onSuccess?.invoke()
            }

            override fun onFailure(reasonCode: Int) {
                Log.e(TAG, "Failed to create Wi-Fi Direct Group: $reasonCode")
                onFailure?.invoke()
            }
        })
    }

    fun removeGroup() {
        val currentChannel = channel ?: return
        wifiP2pManager?.removeGroup(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "Wi-Fi Direct group removed.")
                _connectionInfo.value = null
            }

            override fun onFailure(reasonCode: Int) {
                Log.e(TAG, "Failed to remove Wi-Fi Direct group: $reasonCode")
            }
        })
    }

    fun clear() {
        stopDiscovery()
        removeGroup()
        receiver?.let {
            try {
                applicationContext.unregisterReceiver(it)
            } catch (_: Exception) {}
            receiver = null
        }
    }
}
