package com.example.syncbeat

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ZeppDirectStatusServerTest {
    private val secret = ByteArray(32) { (it + 1).toByte() }
    private val credential = Base64.getEncoder().encodeToString(secret)

    private fun connect(port: Int) = Socket().apply {
        connect(InetSocketAddress("127.0.0.1", port), 1000)
        soTimeout = 2000
    }

    private fun send(socket: Socket, frame: String) {
        socket.getOutputStream().apply {
            write((frame + "\n").toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun sign(message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(Charsets.US_ASCII)))
    }

    @Test fun authenticationIsRequiredAndOnlyLeaseCommandsAreForwarded() {
        val commands = mutableListOf<String>()
        val server = ZeppDirectStatusServer(secret, 2000, 1234) { command ->
            commands.add(command)
            "OK"
        }
        val executor = Executors.newSingleThreadExecutor()
        val running = executor.submit { server.serve() }
        try {
            connect(server.port).use { socket ->
                send(socket, "1|BEGIN 20000")
                assertNull(socket.getInputStream().bufferedReader().readLine())
            }
            var replay = ""
            repeat(2) { connectionIndex ->
                connect(server.port).use { socket ->
                    val nonce = "a".repeat(64)
                    val replies = socket.getInputStream().bufferedReader()
                    send(socket, "1|HELLO $nonce")
                    val hello = replies.readLine().split(':')
                    val context = "$nonce:${hello[1]}"
                    assertEquals("1|HELLO", hello[0])
                    assertEquals(sign("hello:$context"), hello[2])

                    fun exchange(id: Int, command: String, expected: String) {
                        val frame = "$id|$command|${sign("request:$context:$id:$command")}"
                        send(socket, frame)
                        assertEquals("$id|$expected|${sign("reply:$context:$id:$expected")}", replies.readLine())
                        if (command == "BEGIN 20000") replay = frame
                    }
                    exchange(2, "STATUS", "STATUS:1:2000:1234")
                    if (connectionIndex == 0) {
                        exchange(3, "BEGIN 20000", "OK")
                        exchange(4, "BEGIN -1", "ERR")
                    } else {
                        send(socket, replay)
                        assertNull(replies.readLine())
                    }
                }
            }
            server.close()
            running.get(2, TimeUnit.SECONDS)
            assertEquals(listOf("BEGIN 20000", "RESTORE"), commands)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun oversizedUnauthenticatedFrameIsClosed() {
        val server = ZeppDirectStatusServer(secret, 2000, 1234)
        val executor = Executors.newSingleThreadExecutor()
        executor.submit { server.serve() }
        try {
            connect(server.port).use { socket ->
                send(socket, "1|AUTH " + "x".repeat(129))
                try {
                    assertNull(socket.getInputStream().bufferedReader().readLine())
                } catch (_: IOException) { /* Reset is also a closed frame. */ }
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun stdinCredentialIsBoundedAndMustHaveExpectedLength() {
        val decoded = ZeppDirectStatusServer.readBootstrapSecret(
            ByteArrayInputStream((credential + "\n").toByteArray(Charsets.US_ASCII))
        )
        assertTrue(secret.contentEquals(decoded))
        for (invalid in listOf("", credential, "x".repeat(1000), "invalid\n")) {
            try {
                ZeppDirectStatusServer.readBootstrapSecret(ByteArrayInputStream(invalid.toByteArray()))
                fail("Invalid bootstrap input accepted")
            } catch (_: IOException) { }
        }
    }
}
