package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException

class LinovelibImageCancellationHostTest {
    @Test
    fun cancellationClosesTheAndroidConnectionBeforeTheServerFinishes() = runBlocking {
        for (partialBody in listOf(false, true)) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val image = async(Dispatchers.IO) {
                    LinovelibImageStore.downloadImage("http://127.0.0.1:${server.localPort}/slow.gif")
                }
                try {
                    withContext(Dispatchers.IO) { server.accept() }.use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* 读完请求头。 */ }
                        if (partialBody) {
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: image/gif\r\nContent-Length: 6\r\n\r\n"
                            socket.getOutputStream().apply {
                                write((headers + "GIF").toByteArray())
                                flush()
                            }
                        }
                        withTimeout(1_000) { image.cancelAndJoin() }
                        // 协程返回之外，还需要确认 Android 确实断开了尚未收完的连接。
                        try {
                            assertEquals(-1, reader.read())
                        } catch (_: SocketException) {
                            // 主动断开也可能让对端收到连接重置。
                        }
                    }
                } finally {
                    image.cancelAndJoin()
                }
            }
        }
    }
}
