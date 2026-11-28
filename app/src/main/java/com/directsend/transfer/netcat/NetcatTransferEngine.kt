package com.directsend.transfer.netcat

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import com.directsend.transfer.crypto.ChunkedEncryptedOutputStream
import com.directsend.transfer.crypto.CpaceManager
import com.directsend.transfer.crypto.CryptoManager
import com.directsend.transfer.remote.RemoteRelayManager
import com.directsend.transfer.remote.RemoteTransferMode
import com.directsend.transfer.settings.UserSettings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

enum class ConnectionRole {
    SERVER, // Listen on 0.0.0.0:port
    CLIENT  // Connect to remoteHost:port
}

enum class TransferDirection {
    SEND,
    RECEIVE
}

data class TransferProgress(
    val bytesTransferred: Long,
    val speedBps: Double,
    val currentFileName: String = ""
)

object NetcatTransferEngine {

    // Removed artificial sendBufferSize and receiveBufferSize limitations
    // to allow native Linux kernel TCP window auto-tuning up to multi-megabytes.
    // We only use 64KB for internal BufferedStreams.
    private const val INTERNAL_BUFFER_SIZE = 65536 

    @Volatile private var currentServerSocket: ServerSocket? = null
    @Volatile private var currentSocket: Socket? = null
    @Volatile private var currentDirectCandidateListener: ServerSocket? = null
    @Volatile private var currentDirectP2pSocket: Socket? = null

    /**
     * Explicitly close all active server and client sockets to unblock native I/O and free bound ports immediately.
     */
    fun cancelCurrentTransfer() {
        try {
            currentServerSocket?.close()
        } catch (_: Exception) {}
        currentServerSocket = null

        try {
            currentSocket?.close()
        } catch (_: Exception) {}
        currentSocket = null

        try {
            currentDirectCandidateListener?.close()
        } catch (_: Exception) {}
        currentDirectCandidateListener = null

        try {
            currentDirectP2pSocket?.close()
        } catch (_: Exception) {}
        currentDirectP2pSocket = null
    }

    suspend fun executeTransfer(
        context: Context,
        role: ConnectionRole,
        direction: TransferDirection,
        port: Int,
        remoteHost: String,
        remotePairingCode: String? = null,
        remoteTransferMode: RemoteTransferMode = RemoteTransferMode.LIVE_RELAY,
        // Send options:
        sourceUri: Uri? = null,
        sourceIsDirectory: Boolean = false,
        packAsTarOnSend: Boolean = false,
        // Receive options:
        targetDirectoryUri: Uri? = null,
        targetFileUri: Uri? = null,
        extractTarOnReceive: Boolean = false,
        // Callbacks:
        onLog: (String) -> Unit,
        onProgress: (TransferProgress) -> Unit,
        onRequestTransferConfirmation: (suspend (promptMessage: String, peerDeviceName: String) -> Boolean)? = null,
        onSuccessMessage: ((String) -> Unit)? = null,
        onSocketConnected: ((Socket) -> Unit)? = null,
        onNewPairingCode: ((String) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        var serverSocket: ServerSocket? = null
        var socket: Socket? = null
        var directCandidateListener: ServerSocket? = null
        var directP2pSocket: Socket? = null
        var activeSocket: Socket? = null

        val userSettings = UserSettings(context)
        val localDeviceName = userSettings.deviceName
        var currentCode = remotePairingCode
        var handshakeResponse = ""

        // Split the transfer code into the relay-visible CHANNEL (matchmaking id)
        // and the on-device SECRET (CPace password, or the 128-bit staging key).
        // Only the channel is ever sent to the relay.
        val stagingParsed = currentCode?.let { RemoteRelayManager.parseStagingCode(it) }
        val isStagingTransfer = if (direction == TransferDirection.SEND) {
            remoteTransferMode == RemoteTransferMode.UPLOAD_AND_CLOSE
        } else {
            stagingParsed != null
        }
        val stagingKey: ByteArray? = stagingParsed?.keyBytes
        var remoteChannel: String? = when {
            currentCode.isNullOrBlank() -> null
            isStagingTransfer -> stagingParsed?.channel ?: RemoteRelayManager.channelOf(currentCode!!)
            else -> RemoteRelayManager.channelOf(currentCode!!)
        }

        try {
            if (role == ConnectionRole.SERVER) {
                onLog("Starting TCP listener on 0.0.0.0:$port...")
                serverSocket = ServerSocket(port, 50, InetAddress.getByName("0.0.0.0"))
                serverSocket.reuseAddress = true
                currentServerSocket = serverSocket
                serverSocket.soTimeout = 60000 // 60 sec timeout for accept
                onLog("Waiting for incoming connection on port $port...")
                socket = serverSocket.accept()
                currentSocket = socket
                onLog("Connection accepted from ${socket.remoteSocketAddress}")
            } else {
                var handshakeAttempts = 0
                val isVpsSender = (!currentCode.isNullOrBlank() && direction == TransferDirection.SEND)
                while (handshakeAttempts < 5) {
                    handshakeAttempts++
                    onLog("Connecting to $remoteHost:$port...")
                    var connected = false
                    val maxRetries = 30 // 30 attempts * 2s = up to 60 seconds wait
                    for (i in 1..maxRetries) {
                        if (!coroutineContext.isActive) break
                        try {
                            socket = Socket()
                            currentSocket = socket
                            socket.connect(InetSocketAddress(remoteHost, port), 2000)
                            connected = true
                            break
                        } catch (e: Exception) {
                            if (e is ConnectException || e is SocketTimeoutException) {
                                if (i == 1) {
                                    onLog("Waiting for receiving device to accept connection on $remoteHost...")
                                }
                                if (i == maxRetries) throw e
                                try { currentSocket?.close() } catch (_: Exception) {}
                                delay(2000)
                            } else {
                                throw e
                            }
                        }
                    }
                    if (!connected) {
                        throw SocketTimeoutException("Could not connect to receiving device within 60 seconds.")
                    }
                    onLog("Connected to ${socket?.remoteSocketAddress}")

                    if (isVpsSender) {
                        val localIp = getLocalIpAddress() ?: "0.0.0.0"
                        // The relay only needs the channel. The filename is no
                        // longer sent in the clear: it travels inside the
                        // encrypted stream (so the relay can't log/leak it).
                        val handshake = if (remoteTransferMode == RemoteTransferMode.LIVE_RELAY) {
                            "SENDER_LIVE:$remoteChannel:$localIp\n"
                        } else {
                            "SENDER_STORE:$remoteChannel\n"
                        }

                        onLog("Sending VPS handshake for channel $remoteChannel...")
                        val out = socket!!.getOutputStream()
                        out.write(handshake.toByteArray(Charsets.UTF_8))
                        out.flush()

                        socket!!.soTimeout = 15000
                        handshakeResponse = readAsciiLine(socket!!.getInputStream())
                        onLog("VPS response: $handshakeResponse")

                        if (handshakeResponse.startsWith("ERROR:CODE_IN_USE")) {
                            onLog("⚠️ Channel $remoteChannel is already in use on relay. Generating a fresh channel...")
                            // Regenerate ONLY the channel; keep the secret so the
                            // code the user already shared stays valid end-to-end.
                            val newChannel = RemoteRelayManager.generateChannel()
                            currentCode = if (isStagingTransfer && stagingKey != null) {
                                RemoteRelayManager.StagingCode(newChannel, stagingKey).asText()
                            } else {
                                RemoteRelayManager.withChannel(currentCode!!, newChannel)
                            }
                            remoteChannel = newChannel
                            onNewPairingCode?.invoke(currentCode!!)
                            try { socket!!.close() } catch (_: Exception) {}
                            delay(200)
                            continue
                        }
                    }
                    break
                }
            }

            // Optimize socket options
            socket!!.tcpNoDelay = true

            activeSocket = socket
            onSocketConnected?.invoke(socket)

            val rawInputStream = socket.getInputStream()
            val rawOutputStream = socket.getOutputStream()

            val bufferedRawInputStream = BufferedInputStream(rawInputStream, INTERNAL_BUFFER_SIZE)
            val bufferedRawOutputStream = BufferedOutputStream(rawOutputStream, INTERNAL_BUFFER_SIZE)

            var activeInputStream: InputStream = bufferedRawInputStream
            var activeOutputStream: OutputStream = bufferedRawOutputStream

            var isStoredTransfer = false

            if (!currentCode.isNullOrBlank() && role == ConnectionRole.CLIENT) {
                // VPS Remote Transfer Mode
                if (direction == TransferDirection.SEND) {
                    if (remoteTransferMode == RemoteTransferMode.LIVE_RELAY) {
                        // Mode A: Live Direct Relay
                        val response = handshakeResponse
                        var pairedResp = ""
                        if (response == "WAITING") {
                            onLog("Waiting for receiver to connect...")
                            socket!!.soTimeout = 600000 // 10 minutes wait for receiver
                            pairedResp = readAsciiLine(bufferedRawInputStream)
                            onLog("VPS response: $pairedResp")
                            if (!pairedResp.startsWith("OK:PAIRED")) {
                                throw IllegalStateException("Failed to pair with receiver: $pairedResp")
                            }
                        } else if (response.startsWith("OK:PAIRED")) {
                            pairedResp = response
                        } else if (!response.startsWith("OK")) {
                            throw IllegalStateException("VPS Relay Error: $response")
                        }

                        // Parse STUN Matchmaker Candidates
                        val parts = pairedResp.split(":")
                        val peerPublicIp = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
                        val peerLocalIp = parts.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
                        val peerDirectPort = parts.getOrNull(4)?.trim()?.toIntOrNull() ?: 0

                        if (peerDirectPort > 0) {
                            onLog("STUN Matchmaker: Receiver candidate ready (Port $peerDirectPort). Attempting direct P2P...")
                            val candidates = mutableListOf<String>()
                            if (peerLocalIp != null) candidates.add(peerLocalIp)
                            if (peerPublicIp != null && peerPublicIp != peerLocalIp) candidates.add(peerPublicIp)

                            for (candIp in candidates) {
                                try {
                                    onLog("Trying direct candidate $candIp:$peerDirectPort...")
                                    val testSocket = Socket()
                                    testSocket.tcpNoDelay = true
                                    testSocket.connect(InetSocketAddress(candIp, peerDirectPort), 1750)
                                    testSocket.soTimeout = 1500
                                    val writer = testSocket.getOutputStream()
                                    val reader = testSocket.getInputStream().bufferedReader(Charsets.UTF_8)
                                    writer.write("P2P_HELLO\n".toByteArray(Charsets.UTF_8))
                                    writer.flush()
                                    val ack = reader.readLine()
                                    if (ack == "P2P_OK") {
                                        directP2pSocket = testSocket
                                        currentDirectP2pSocket = directP2pSocket
                                        break
                                    } else {
                                        testSocket.close()
                                    }
                                } catch (_: Exception) {
                                    // Try next candidate
                                }
                            }
                        }

                        if (directP2pSocket != null) {
                            onLog("Direct P2P Hole Punch Connected! Bypassing VPS Cloud Relay.")
                            try {
                                bufferedRawOutputStream.write("P2P_SUCCESS\n".toByteArray(Charsets.UTF_8))
                                bufferedRawOutputStream.flush()
                            } catch (_: Exception) {}

                            activeSocket = directP2pSocket
                            currentSocket = directP2pSocket
                            activeInputStream = BufferedInputStream(directP2pSocket.getInputStream(), INTERNAL_BUFFER_SIZE)
                            activeOutputStream = BufferedOutputStream(directP2pSocket.getOutputStream(), INTERNAL_BUFFER_SIZE)
                        }
                    } else {
                        // Mode B: Upload & Close (Store and Forward)
                        val response = handshakeResponse
                        if (!response.startsWith("OK:READY_TO_RECEIVE") && !response.startsWith("OK")) {
                            throw IllegalStateException("VPS Relay Error: $response")
                        }
                    }
                } else {
                    // Mode C: Receiver (Unified for Live and Stored)
                    val localIp = getLocalIpAddress() ?: "0.0.0.0"
                    var openDirectPort = 0
                    try {
                        directCandidateListener = ServerSocket(0, 10, InetAddress.getByName("0.0.0.0"))
                        directCandidateListener.reuseAddress = true
                        currentDirectCandidateListener = directCandidateListener
                        directCandidateListener.soTimeout = 4000
                        openDirectPort = directCandidateListener.localPort
                    } catch (_: Exception) {}

                    val handshake = "RECEIVER:$remoteChannel:$localIp:$openDirectPort\n"
                    onLog("Sending VPS handshake: RECEIVER:$remoteChannel...")
                    bufferedRawOutputStream.write(handshake.toByteArray(Charsets.UTF_8))
                    bufferedRawOutputStream.flush()

                    socket!!.soTimeout = 15000
                    val firstResponse = readAsciiLine(bufferedRawInputStream)
                    onLog("VPS response: $firstResponse")

                    if (firstResponse.startsWith("OK:STORED")) {
                        isStoredTransfer = true
                    } else if (firstResponse == "WAITING") {
                        if (directCandidateListener != null) {
                            onLog("Listening for direct P2P incoming connection on port $openDirectPort...")
                            try {
                                val p2pSock = directCandidateListener.accept()
                                p2pSock.soTimeout = 2000
                                val p2pIn = p2pSock.getInputStream().bufferedReader(Charsets.UTF_8)
                                val p2pOut = p2pSock.getOutputStream()
                                val hello = p2pIn.readLine()
                                if (hello == "P2P_HELLO") {
                                    p2pOut.write("P2P_OK\n".toByteArray(Charsets.UTF_8))
                                    p2pOut.flush()
                                    p2pSock.soTimeout = 0
                                    directP2pSocket = p2pSock
                                    currentDirectP2pSocket = directP2pSocket
                                } else {
                                    p2pSock.close()
                                }
                            } catch (_: Exception) {}
                        }

                        onLog("Waiting for sender to connect...")
                        socket!!.soTimeout = 600000 // 10 minutes wait
                        val pairedResp = readAsciiLine(bufferedRawInputStream)
                        onLog("VPS response: $pairedResp")

                        try { directCandidateListener?.close() } catch (_: Exception) {}

                        if (pairedResp.startsWith("P2P_SUCCESS") && directP2pSocket != null) {
                            onLog("Direct P2P Hole Punch Connected! Bypassing VPS Cloud Relay.")
                            activeSocket = directP2pSocket
                            currentSocket = directP2pSocket
                            activeInputStream = BufferedInputStream(directP2pSocket.getInputStream(), INTERNAL_BUFFER_SIZE)
                            activeOutputStream = BufferedOutputStream(directP2pSocket.getOutputStream(), INTERNAL_BUFFER_SIZE)
                        } else if (!pairedResp.startsWith("OK:PAIRED") && !pairedResp.startsWith("OK")) {
                            throw IllegalStateException("Failed to pair with sender: $pairedResp")
                        }
                    } else if (firstResponse.startsWith("ERROR:")) {
                        throw IllegalStateException("VPS Relay Error: $firstResponse")
                    } else if (!firstResponse.startsWith("OK:STORED") && !firstResponse.startsWith("OK:PAIRED") && !firstResponse.startsWith("OK")) {
                        throw IllegalStateException("VPS Relay Error: $firstResponse")
                    }
                }
            }

            activeSocket?.soTimeout = 0

            var finalOutputStream: OutputStream = activeOutputStream
            var finalInputStream: InputStream = activeInputStream

            if (direction == TransferDirection.SEND) {
                if (!currentCode.isNullOrBlank()) {
                    if (remoteTransferMode == RemoteTransferMode.LIVE_RELAY) {
                        // Remote E2EE (CPace Curve25519 PAKE + Mutual Key Confirmation + AES-256-GCM Chunked).
                        // The password (last 6 digits) is used ONLY here, on-device.
                        onLog("Initializing CPace Curve25519 Password-Authenticated Key Exchange (PAKE)...")
                        val password = RemoteRelayManager.passwordOf(currentCode!!)
                        val cpaceSession = CpaceManager.startCpaceSession(password)
                        val iv = CryptoManager.generateIv()

                        // 0. Protocol version byte (receiver rejects a mismatch early).
                        activeOutputStream.write(CpaceManager.PROTOCOL_VERSION.toInt())
                        // 1. Write Salt (16B), IV (12B), and Sender's CPace Public Share (32B)
                        activeOutputStream.write(cpaceSession.salt)
                        activeOutputStream.write(iv)
                        activeOutputStream.write(cpaceSession.publicShare)
                        activeOutputStream.flush()

                        // 2. Read Receiver's CPace Public Share (32B) and Confirmation Tag (32B)
                        val peerShare = ByteArray(CpaceManager.SHARE_SIZE_BYTES)
                        readFully(activeInputStream, peerShare)

                        val peerConfirmTag = ByteArray(CpaceManager.TAG_SIZE_BYTES)
                        readFully(activeInputStream, peerConfirmTag)

                        // 3. Derive keys and verify Receiver's Confirmation Tag
                        val keys = CpaceManager.deriveKeys(cpaceSession, peerShare, password, isSender = true)
                        if (!CpaceManager.verifyConfirmationTag(keys.peerExpectedConfirmationTag, peerConfirmTag)) {
                            throw IllegalStateException("Invalid code. The pairing code entered does not match.")
                        }

                        // 4. Send Sender's Confirmation Tag (32B) to Receiver
                        activeOutputStream.write(keys.localConfirmationTag)
                        activeOutputStream.flush()

                        onLog("🔒 CPace PAKE mutual key confirmation verified successfully!")
                        finalOutputStream = CryptoManager.createChunkedEncryptedOutputStream(activeOutputStream, keys.aesKey, iv)
                    } else {
                        // Cloud Staging: AES-256-GCM keyed by the random 128-bit staging
                        // key (carried out-of-band in the code/QR, never sent to the relay).
                        onLog("Initializing Cloud Staging AES-256-GCM End-to-End Encryption...")
                        val key128 = stagingKey
                            ?: throw IllegalStateException("Missing Cloud Staging key in transfer code.")
                        val salt = CryptoManager.generateSalt()
                        val iv = CryptoManager.generateIv()
                        val key = CryptoManager.deriveStagingKey(key128, salt)

                        activeOutputStream.write(CpaceManager.PROTOCOL_VERSION.toInt())
                        activeOutputStream.write(salt)
                        activeOutputStream.write(iv)
                        activeOutputStream.flush()

                        finalOutputStream = CryptoManager.createChunkedEncryptedOutputStream(activeOutputStream, key, iv)
                    }

                    val fileName = if (sourceUri != null) UriUtils.getUriMetadata(context, sourceUri).name else "file"
                    val nameBytes = fileName.toByteArray(Charsets.UTF_8)
                    require(nameBytes.size <= 65535) { "Filename is too long" }
                    finalOutputStream.write((nameBytes.size ushr 8) and 0xFF)
                    finalOutputStream.write(nameBytes.size and 0xFF)
                    finalOutputStream.write(nameBytes)
                    finalOutputStream.flush()
                } else {
                    // Local E2EE (RSA Key Exchange + Safety Confirmation + AES-GCM Chunked)
                    val sendFileName = if (sourceUri != null) UriUtils.getUriMetadata(context, sourceUri).name else "item"

                    // 1. Send Metadata Header line: META:<deviceName>:<fileName>\n
                    val metaHeader = "META:$localDeviceName:$sendFileName\n"
                    activeOutputStream.write(metaHeader.toByteArray(Charsets.UTF_8))
                    activeOutputStream.flush()

                    onLog("Local Sender: Reading Receiver's RSA Public Key...")
                    val pubKeySize = readInt(activeInputStream)
                    if (pubKeySize !in 1..MAX_KEY_MATERIAL_BYTES) {
                        throw IOException("Implausible RSA public key size: $pubKeySize")
                    }
                    val pubKeyBytes = ByteArray(pubKeySize)
                    readFully(activeInputStream, pubKeyBytes)

                    val receiverPubKey = CryptoManager.decodeRsaPublicKey(pubKeyBytes)

                    onLog("Local Sender: Generating AES-256 key & encrypting with RSA...")
                    val aesKey = CryptoManager.generateAesKey()
                    val iv = CryptoManager.generateIv()
                    val encryptedAesKey = CryptoManager.encryptSecretKey(aesKey, receiverPubKey)

                    writeInt(activeOutputStream, encryptedAesKey.size)
                    activeOutputStream.write(encryptedAesKey)
                    activeOutputStream.write(iv)
                    activeOutputStream.flush()

                    // Read Confirmation response from Receiver
                    onLog("Waiting for receiving device confirmation...")
                    activeSocket?.soTimeout = 60000
                    val confirmationResponse = readAsciiLine(activeInputStream)
                    activeSocket?.soTimeout = 0

                    if (confirmationResponse != "CONFIRM_OK") {
                        throw IllegalStateException("Transfer declined by receiving device.")
                    }

                    onLog("Transfer confirmed by receiver! Streaming encrypted payload...")
                    finalOutputStream = CryptoManager.createChunkedEncryptedOutputStream(activeOutputStream, aesKey, iv)
                }

                performSend(
                    context = context,
                    outputStream = finalOutputStream,
                    sourceUri = sourceUri,
                    sourceIsDirectory = sourceIsDirectory,
                    packAsTarOnSend = packAsTarOnSend,
                    onLog = onLog,
                    onProgress = onProgress
                )
                finalOutputStream.flush()

                if (finalOutputStream is ChunkedEncryptedOutputStream) {
                    finalOutputStream.close() // Signal EOF chunk tag (0) and flush!
                }
                activeOutputStream.flush()

                if (!currentCode.isNullOrBlank()) {
                    if (remoteTransferMode == RemoteTransferMode.UPLOAD_AND_CLOSE) {
                        activeSocket?.shutdownOutput()
                        activeSocket?.soTimeout = 15000
                        onLog("Waiting for VPS upload confirmation...")
                        val finalAck = readAsciiLine(activeInputStream)
                        onLog("VPS response: $finalAck")
                        if (finalAck.startsWith("OK")) {
                            val successMsg = "Encrypted file uploaded to cloud staging! You can now close the app and share the transfer code (or QR) with the receiver."
                            onLog(successMsg)
                            onSuccessMessage?.invoke(successMsg)
                        } else {
                            val successMsg = "Encrypted file uploaded! Share the transfer code (or QR) with the receiver."
                            onLog(successMsg)
                            onSuccessMessage?.invoke(successMsg)
                        }
                    } else {
                        val successMsg = "Remote transfer completed successfully! Your file was delivered to the receiving device."
                        onLog(successMsg)
                        onSuccessMessage?.invoke(successMsg)
                    }
                } else {
                    val successMsg = "Local transfer completed successfully! File delivered."
                    onLog(successMsg)
                    onSuccessMessage?.invoke(successMsg)
                }
            } else {
                var extractedFileName: String? = null
                if (!currentCode.isNullOrBlank()) {
                    if (!isStoredTransfer) {
                        // Remote E2EE Decryption (CPace Curve25519 PAKE + Mutual Key Confirmation + AES-GCM Chunked)
                        onLog("Performing CPace Curve25519 Password-Authenticated Key Exchange (PAKE)...")
                        readProtocolVersion(activeInputStream)
                        val password = RemoteRelayManager.passwordOf(currentCode!!)
                        val salt = ByteArray(CryptoManager.SALT_SIZE_BYTES)
                        readFully(activeInputStream, salt)

                        val iv = ByteArray(CryptoManager.IV_SIZE_BYTES)
                        readFully(activeInputStream, iv)

                        val peerShare = ByteArray(CpaceManager.SHARE_SIZE_BYTES)
                        readFully(activeInputStream, peerShare)

                        // Receiver starts CPace Session with matching Salt
                        val cpaceSession = CpaceManager.startCpaceSession(password, salt)

                        // Derive keys and confirmation tags
                        val keys = CpaceManager.deriveKeys(cpaceSession, peerShare, password, isSender = false)

                        // Send Receiver's Public Share (32B) and Confirmation Tag (32B) to Sender
                        activeOutputStream.write(cpaceSession.publicShare)
                        activeOutputStream.write(keys.localConfirmationTag)
                        activeOutputStream.flush()

                        // Read and verify Sender's Confirmation Tag (32B)
                        val senderConfirmTag = ByteArray(CpaceManager.TAG_SIZE_BYTES)
                        readFully(activeInputStream, senderConfirmTag)

                        if (!CpaceManager.verifyConfirmationTag(keys.peerExpectedConfirmationTag, senderConfirmTag)) {
                            throw IllegalStateException("Invalid code. The pairing code entered does not match.")
                        }

                        onLog("🔒 CPace PAKE mutual key confirmation verified successfully!")
                        finalInputStream = CryptoManager.createChunkedDecryptedInputStream(activeInputStream, keys.aesKey, iv)
                    } else {
                        // Cloud Staging Decryption (128-bit staging key -> HKDF -> AES-256-GCM).
                        onLog("Reading Salt & IV for Cloud Staging AES-256-GCM Decryption...")
                        val key128 = stagingKey
                            ?: throw IllegalStateException("This code has no Cloud Staging key. Re-scan the QR code or re-enter the full code.")
                        readProtocolVersion(activeInputStream)
                        val salt = ByteArray(CryptoManager.SALT_SIZE_BYTES)
                        readFully(activeInputStream, salt)

                        val iv = ByteArray(CryptoManager.IV_SIZE_BYTES)
                        readFully(activeInputStream, iv)

                        val key = CryptoManager.deriveStagingKey(key128, salt)
                        finalInputStream = CryptoManager.createChunkedDecryptedInputStream(activeInputStream, key, iv)
                    }

                    val b1 = finalInputStream.read()
                    val b2 = finalInputStream.read()
                    if (b1 == -1 || b2 == -1) throw EOFException("Unexpected EOF reading filename length")
                    val nameLen = (b1 shl 8) or b2

                    val nameBytes = ByteArray(nameLen)
                    readFully(finalInputStream, nameBytes)
                    extractedFileName = String(nameBytes, Charsets.UTF_8)
                    onLog("🔒 Decrypted verified filename from stream: $extractedFileName")
                } else {
                    // Local E2EE Decryption + Confirmation Prompt
                    onLog("Local Receiver: Waiting for metadata header...")
                    val metaLine = readAsciiLine(activeInputStream)
                    var senderDeviceName = "Nearby Device"
                    var incomingFileName = "file"

                    if (metaLine.startsWith("META:")) {
                        val metaParts = metaLine.substring(5).split(":")
                        senderDeviceName = metaParts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: "Nearby Device"
                        incomingFileName = metaParts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "file"
                    }

                    val promptText = "$senderDeviceName tries to send you the file \"$incomingFileName\". Do you confirm?"

                    onLog("Local Receiver: Generating RSA-2048 KeyPair for E2EE...")
                    val rsaKeyPair = CryptoManager.generateRsaKeyPair()
                    val pubKeyBytes = rsaKeyPair.public.encoded

                    writeInt(activeOutputStream, pubKeyBytes.size)
                    activeOutputStream.write(pubKeyBytes)
                    activeOutputStream.flush()

                    onLog("Local Receiver: Reading encrypted AES session key & IV...")
                    val encryptedKeySize = readInt(activeInputStream)
                    if (encryptedKeySize !in 1..MAX_KEY_MATERIAL_BYTES) {
                        throw IOException("Implausible encrypted key size: $encryptedKeySize")
                    }
                    val encryptedKeyBytes = ByteArray(encryptedKeySize)
                    readFully(activeInputStream, encryptedKeyBytes)

                    val aesKey = CryptoManager.decryptSecretKey(encryptedKeyBytes, rsaKeyPair.private)

                    val iv = ByteArray(CryptoManager.IV_SIZE_BYTES)
                    readFully(activeInputStream, iv)

                    onLog("Requesting user confirmation for transfer...")
                    var isConfirmed = true
                    if (onRequestTransferConfirmation != null) {
                        isConfirmed = onRequestTransferConfirmation(promptText, senderDeviceName)
                    }

                    if (isConfirmed) {
                        onLog("Receiver confirmed transfer! Sending CONFIRM_OK...")
                        activeOutputStream.write("CONFIRM_OK\n".toByteArray(Charsets.UTF_8))
                        activeOutputStream.flush()
                    } else {
                        onLog("Receiver declined transfer. Sending CONFIRM_DECLINE...")
                        activeOutputStream.write("CONFIRM_DECLINE\n".toByteArray(Charsets.UTF_8))
                        activeOutputStream.flush()
                        throw IllegalStateException("Transfer declined by receiver.")
                    }

                    finalInputStream = CryptoManager.createChunkedDecryptedInputStream(activeInputStream, aesKey, iv)
                }

                performReceive(
                    context = context,
                    inputStream = finalInputStream,
                    targetDirectoryUri = targetDirectoryUri,
                    targetFileUri = targetFileUri,
                    extractedFileName = if (!currentCode.isNullOrBlank()) extractedFileName else null,
                    extractTarOnReceive = extractTarOnReceive,
                    onLog = onLog,
                    onProgress = onProgress
                )

                val recSuccessMsg = "File received and saved successfully to Downloads!"
                onLog(recSuccessMsg)
                onSuccessMessage?.invoke(recSuccessMsg)
            }

            onLog("Transfer completed successfully!")

        } catch (e: SocketTimeoutException) {
            onLog("ERROR: Connection timed out ($e)")
            throw e
        } catch (e: SocketException) {
            onLog("Transfer socket closed.")
        } catch (e: Exception) {
            if (!coroutineContext.isActive) {
                onLog("Transfer cancelled by user.")
            } else {
                val msg = e.message ?: e.toString()
                if (msg.contains("Truncated TAR archive", ignoreCase = true) ||
                    msg.contains("Unexpected EOF", ignoreCase = true) ||
                    msg.contains("EOFException", ignoreCase = true) ||
                    msg.contains("Connection reset", ignoreCase = true) ||
                    msg.contains("Software caused connection abort", ignoreCase = true) ||
                    msg.contains("Broken pipe", ignoreCase = true) ||
                    msg.contains("Socket closed", ignoreCase = true)
                ) {
                    val peerMsg = if (direction == TransferDirection.RECEIVE) "Sender cancelled the transfer." else "Receiver cancelled the transfer."
                    onLog(peerMsg)
                    throw IllegalStateException(peerMsg, e)
                } else {
                    onLog("ERROR: $msg")
                    throw e
                }
            }
        } finally {
            cancelCurrentTransfer()
        }
    }

    // Largest control-plane line / length we will accept from a peer before the
    // encrypted stream starts. Bounds memory against a malicious peer or relay.
    private const val MAX_HANDSHAKE_LINE = 4096
    private const val MAX_KEY_MATERIAL_BYTES = 16384

    private fun getLocalIpAddress(): String? {
        return NetworkUtils.getLocalIpAddresses().firstOrNull()?.ipAddress
    }

    /**
     * Read and validate the 1-byte protocol version at the head of the encrypted
     * stream. A mismatch means the peer runs an incompatible app version.
     */
    private fun readProtocolVersion(inputStream: InputStream) {
        val v = inputStream.read()
        if (v == -1) throw EOFException("Stream closed before protocol version byte.")
        if (v != CpaceManager.PROTOCOL_VERSION.toInt()) {
            throw IllegalStateException(
                "Incompatible app version on the other device (protocol v$v, expected v${CpaceManager.PROTOCOL_VERSION}). Please update both devices."
            )
        }
    }

    /**
     * Unbuffered ASCII line reader reading single bytes until '\n' (0x0A).
     * Prevents memory buffering from consuming Salt/IV/Encrypted payload bytes.
     * Bounded so a peer cannot force unbounded memory with an endless line.
     */
    private fun readAsciiLine(inputStream: InputStream): String {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = inputStream.read()
            if (b == -1) {
                if (baos.size() == 0) throw EOFException("Stream closed while reading handshake response.")
                break
            }
            if (b == 0x0A) { // '\n'
                break
            }
            if (b != 0x0D) { // Skip '\r'
                baos.write(b)
            }
            if (baos.size() > MAX_HANDSHAKE_LINE) {
                throw IOException("Handshake line exceeded $MAX_HANDSHAKE_LINE bytes.")
            }
        }
        return baos.toString("UTF-8")
    }

    /**
     * Helper to read exact number of bytes into buffer.
     */
    private fun readFully(inputStream: InputStream, buffer: ByteArray) {
        var bytesRead = 0
        while (bytesRead < buffer.size) {
            val read = inputStream.read(buffer, bytesRead, buffer.size - bytesRead)
            if (read == -1) throw EOFException("Unexpected EOF while reading ${buffer.size} byte header.")
            bytesRead += read
        }
    }

    private fun writeInt(outputStream: OutputStream, value: Int) {
        outputStream.write((value ushr 24) and 0xFF)
        outputStream.write((value ushr 16) and 0xFF)
        outputStream.write((value ushr 8) and 0xFF)
        outputStream.write(value and 0xFF)
    }

    private fun readInt(inputStream: InputStream): Int {
        val b1 = inputStream.read()
        val b2 = inputStream.read()
        val b3 = inputStream.read()
        val b4 = inputStream.read()
        if (b1 == -1 || b2 == -1 || b3 == -1 || b4 == -1) throw EOFException("Unexpected EOF reading Int header")
        return (b1 shl 24) or (b2 shl 16) or (b3 shl 8) or b4
    }

    private suspend fun performSend(
        context: Context,
        outputStream: OutputStream,
        sourceUri: Uri?,
        sourceIsDirectory: Boolean,
        packAsTarOnSend: Boolean,
        onLog: (String) -> Unit,
        onProgress: (TransferProgress) -> Unit
    ) {
        if (sourceUri == null) {
            throw IllegalArgumentException("No file or folder selected to send.")
        }

        if (sourceIsDirectory) {
            val docDir = DocumentFile.fromTreeUri(context, sourceUri)
                ?: throw IllegalArgumentException("Cannot resolve selected directory.")
            val dirName = docDir.name ?: "folder"

            onLog("Archiving directory '$dirName' into TAR and streaming...")

            TarUtils.createTarFromDocumentFiles(
                context = context,
                documentFiles = listOf(docDir),
                outputStream = outputStream,
                onProgress = { bytesWritten, speedBps, name ->
                    onProgress(
                        TransferProgress(
                            bytesTransferred = bytesWritten,
                            speedBps = speedBps,
                            currentFileName = name
                        )
                    )
                }
            )
            onLog("Directory TAR streaming finished.")
        } else {
            val meta = UriUtils.getUriMetadata(context, sourceUri)
            val fileName = meta.name

            if (packAsTarOnSend) {
                onLog("Archiving file '$fileName' into TAR and streaming...")

                TarUtils.createTarFromSingleUri(
                    context = context,
                    uri = sourceUri,
                    outputStream = outputStream,
                    onProgress = { bytesWritten, speedBps, name ->
                        onProgress(
                            TransferProgress(
                                bytesTransferred = bytesWritten,
                                speedBps = speedBps,
                                currentFileName = name
                            )
                        )
                    }
                )
                onLog("File TAR streaming finished.")
            } else {
                // Plain single file transfer
                onLog("Sending plain file '$fileName'...")
                val fileInputStream = context.contentResolver.openInputStream(sourceUri)
                    ?: throw IllegalArgumentException("Could not open input stream for $sourceUri")

                fileInputStream.use { input ->
                    streamWithProgress(
                        inputStream = input,
                        outputStream = outputStream,
                        fileName = fileName,
                        onProgress = onProgress
                    )
                }
                onLog("File '$fileName' sent.")
            }
        }
    }

    private suspend fun performReceive(
        context: Context,
        inputStream: InputStream,
        targetDirectoryUri: Uri?,
        targetFileUri: Uri?,
        extractedFileName: String? = null,
        extractTarOnReceive: Boolean,
        onLog: (String) -> Unit,
        onProgress: (TransferProgress) -> Unit
    ) {
        if (extractTarOnReceive) {
            onLog("Extracting incoming TAR archive stream into Downloads at maximum speed...")

            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            TarUtils.extractTarToFile(
                context = context,
                inputStream = inputStream,
                targetDir = downloadsDir,
                onProgress = { bytesExtracted, speedBps, fileName ->
                    onProgress(
                        TransferProgress(
                            bytesTransferred = bytesExtracted,
                            speedBps = speedBps,
                            currentFileName = fileName
                        )
                    )
                }
            )
            onLog("TAR archive extracted successfully.")
        } else {
            // Raw file receive directly to FileOutputStream for maximum speed
            onLog("Receiving raw stream at maximum speed...")
            var destinationFile: File? = null

            try {
                val destinationOutputStream: OutputStream = if (targetFileUri != null && targetFileUri.scheme == "file") {
                    val file = File(targetFileUri.path ?: "")
                    destinationFile = file
                    BufferedOutputStream(FileOutputStream(file), INTERNAL_BUFFER_SIZE)
                } else {
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!downloadsDir.exists()) downloadsDir.mkdirs()
                    val timeStamp = System.currentTimeMillis()
                    val finalName = extractedFileName ?: "received_$timeStamp.bin"
                    val file = File(downloadsDir, finalName)
                    destinationFile = file
                    onLog("Saving incoming data to '${file.name}'...")
                    BufferedOutputStream(FileOutputStream(file), INTERNAL_BUFFER_SIZE)
                }

                destinationOutputStream.use { output ->
                    streamWithProgress(
                        inputStream = inputStream,
                        outputStream = output,
                        fileName = extractedFileName ?: "received_file",
                        onProgress = onProgress
                    )
                }
                onLog("Data stream received and saved.")

                // Scan received file into MediaStore
                destinationFile?.let { file ->
                    if (file.exists()) {
                        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(file.absolutePath), null, null)
                    }
                }
            } catch (e: Throwable) {
                // Delete partial raw file upon cancellation or error
                destinationFile?.let { file ->
                    try {
                        if (file.exists()) file.delete()
                    } catch (_: Exception) {}
                }
                throw e
            }
        }
    }

    private suspend fun streamWithProgress(
        inputStream: InputStream,
        outputStream: OutputStream,
        fileName: String,
        onProgress: (TransferProgress) -> Unit
    ) {
        val buffer = ByteArray(INTERNAL_BUFFER_SIZE)
        var totalBytes = 0L
        var bytesSinceLastUpdate = 0L
        val speedCalc = SpeedCalculator()

        var read: Int
        while (inputStream.read(buffer).also { read = it } != -1) {
            outputStream.write(buffer, 0, read)
            totalBytes += read
            bytesSinceLastUpdate += read
            
            // Only update UI every 1 MB to prevent overhead / system clock saturation
            if (bytesSinceLastUpdate >= 1048576L) {
                val speed = speedCalc.update(totalBytes)
                onProgress(
                    TransferProgress(
                        bytesTransferred = totalBytes,
                        speedBps = speed,
                        currentFileName = fileName
                    )
                )
                bytesSinceLastUpdate = 0L
            }
        }
        outputStream.flush()
        
        // Force final 100% update
        val speed = speedCalc.update(totalBytes)
        onProgress(
            TransferProgress(
                bytesTransferred = totalBytes,
                speedBps = speed,
                currentFileName = fileName
            )
        )
    }
}
