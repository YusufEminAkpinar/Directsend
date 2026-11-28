package com.directsend.transfer

import com.directsend.transfer.netcat.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class NetcatEngineTest {

    @Test
    fun testNetworkUtilsLocalIpRetrieval() {
        val ips = NetworkUtils.getLocalIpAddresses()
        // Should execute without throwing any exception
        assertTrue("NetworkUtils should execute safely", ips != null)
    }

    @Test
    fun testLoopbackSocketTransfer() = runBlocking {
        // Find an open port
        val testPort = ServerSocket(0).use { it.localPort }
        val testData = "Netcat stream payload content 1234567890".toByteArray()

        val serverJob = async(Dispatchers.IO) {
            val serverSocket = ServerSocket(testPort, 1, InetAddress.getByName("127.0.0.1"))
            val socket = serverSocket.accept()
            val input = socket.getInputStream()
            val receivedBytes = ByteArrayOutputStream()
            input.copyTo(receivedBytes)
            socket.close()
            serverSocket.close()
            receivedBytes.toByteArray()
        }

        val clientJob = async(Dispatchers.IO) {
            // Give server socket time to bind
            Thread.sleep(100)
            val socket = Socket("127.0.0.1", testPort)
            val output = socket.getOutputStream()
            ByteArrayInputStream(testData).copyTo(output)
            output.flush()
            socket.close()
        }

        clientJob.await()
        val resultData = serverJob.await()

        assertEquals("Received data should match sent payload", String(testData), String(resultData))
    }
}
