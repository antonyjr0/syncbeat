package com.example.syncbeat

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

internal class ZeppDirectStatusServer(
    secret: ByteArray,
    private val uid: Int,
    private val pid: Int,
    private val leaseCommand: (String) -> String = { "ERR" },
) : Closeable {
    init {
        require(secret.size == 32 && (uid == 2000 || uid == 0) && pid > 0)
    }

    private val credential = secret.copyOf()
    private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort
    @Volatile private var client: Socket? = null
    @Volatile private var closed = false
    private var paired = false
    private var connectionSequence = 0L

    private fun sign(message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(credential, "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(US_ASCII)))
    }

    fun serve() {
        val pairingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        try {
            while (!closed) {
                listener.soTimeout = if (paired) 0 else remainingMillis(pairingDeadline)
                val connection = listener.accept()
                try {
                    connection.use {
                        client = connection
                        if (!closed) serveClient(connection, pairingDeadline)
                    }
                } catch (_: IOException) {
                    // A disconnected client can reconnect with a fresh challenge.
                } finally {
                    client = null
                }
            }
        } catch (_: SocketTimeoutException) {
            // A launch that never authenticates an app should not stay resident.
        } catch (error: IOException) {
            if (!closed) throw error
        } finally {
            close()
        }
    }

    private fun serveClient(connection: Socket, pairingDeadline: Long) {
        val clientDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val deadline = if (paired) clientDeadline else minOf(clientDeadline, pairingDeadline)
        val hello = readLine(connection, deadline) ?: return
        val helloId = requestId(hello) ?: return
        val nonce = hello.substringAfter("|HELLO ", "")
        if (!nonce.matches(Regex("[0-9a-f]{64}"))) return
        // Each bootstrap has a new key. A counter under that key gives each
        // connection a distinct challenge, even if a client repeats its nonce.
        val challenge = sign("challenge:${++connectionSequence}")
        val context = "$nonce:$challenge"
        reply(connection, helloId, "HELLO:$challenge:${sign("hello:$context")}")
        var sequence = helloId.toLong()
        var authenticated = false
        var leaseStarted = false
        try {
            while (!closed) {
                val request = readLine(connection, if (authenticated) null else deadline) ?: return
                val fields = request.split('|')
                val id = requestId(request) ?: return
                if (fields.size != 3 || id.toLong() <= sequence) return
                val command = fields[1]
                val expected = sign("request:$context:$id:$command")
                if (!MessageDigest.isEqual(expected.toByteArray(US_ASCII), fields[2].toByteArray(US_ASCII))) return
                if (!authenticated && command != "STATUS") return
                authenticated = true
                paired = true
                sequence = id.toLong()
                val response = when {
                    command == "STATUS" -> "STATUS:1:$uid:$pid"
                    command == "PING" -> "OK"
                    command == "RESTORE" -> leaseCommand(command).also {
                        if (it == "OK") leaseStarted = false
                    }
                    command.matches(Regex("BEGIN [0-9]{5,6}")) -> {
                        leaseStarted = true
                        leaseCommand(command)
                    }
                    else -> "ERR"
                }
                reply(connection, id, "$response|${sign("reply:$context:$id:$response")}")
            }
        } finally {
            if (leaseStarted) leaseCommand("RESTORE")
        }
    }

    private fun requestId(frame: String): String? {
        if (!frame.contains('|')) return null
        return frame.substringBefore('|').takeIf { it.matches(Regex("[0-9]{1,10}")) }
    }

    private fun reply(connection: Socket, id: String, response: String) {
        connection.getOutputStream().apply {
            write("$id|$response\n".toByteArray(US_ASCII))
            flush()
        }
    }

    private fun readLine(connection: Socket, authenticationDeadline: Long?): String? {
        // An authenticated connection may remain idle without Wi-Fi. Once a
        // frame starts, bound its size and total read time, including trickles.
        connection.soTimeout = authenticationDeadline?.let { remainingMillis(it) } ?: 0
        val input = connection.getInputStream()
        var value = input.read()
        if (value == -1) return null
        val deadline = authenticationDeadline ?: (System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
        val bytes = ByteArrayOutputStream()
        while (value != -1) {
            if (value == 10) return bytes.toString("US-ASCII").removeSuffix("\r")
            if (bytes.size() >= 128 || (value !in 32..126 && value != 13)) throw IOException("Invalid frame")
            bytes.write(value)
            connection.soTimeout = remainingMillis(deadline)
            value = input.read()
        }
        throw EOFException("Incomplete frame")
    }

    private fun remainingMillis(deadline: Long): Int {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw SocketTimeoutException("Deadline exceeded")
        return (TimeUnit.NANOSECONDS.toMillis(remaining) + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    override fun close() {
        closed = true
        credential.fill(0)
        runCatching { listener.close() }
        runCatching { client?.close() }
    }

    companion object {
        fun readBootstrapSecret(input: InputStream): ByteArray {
            val encoded = ByteArrayOutputStream()
            var value = input.read()
            while (value != 10) {
                if (value == -1 || encoded.size() >= 44 || value !in 33..126) throw IOException("Invalid bootstrap credential")
                encoded.write(value)
                value = input.read()
            }
            val secret = try { Base64.getDecoder().decode(encoded.toByteArray()) }
                catch (_: IllegalArgumentException) { throw IOException("Invalid bootstrap credential") }
            if (encoded.size() != 44 || secret.size != 32) {
                secret.fill(0)
                throw IOException("Invalid bootstrap credential")
            }
            return secret
        }
    }
}
