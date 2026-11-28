package com.directsend.transfer.discovery

data class DiscoveredDevice(
    val id: String,
    val deviceName: String,
    val hostAddress: String,
    val port: Int,
    val lastSeen: Long = System.currentTimeMillis()
)
