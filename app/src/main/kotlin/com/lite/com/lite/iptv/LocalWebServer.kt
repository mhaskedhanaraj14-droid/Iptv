package com.lite.iptv

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class LocalWebServer(
    private val onReady: (Int) -> Unit,
    private val onSubmit: (String) -> Unit
) {

    private var socket: ServerSocket? = null
    private var stopped = false
    private val submitted = AtomicBoolean()

    fun start() {
        thread(isDaemon = true) {
            val server = open() ?: return@thread
            onReady(server.localPort)
            while (true) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                thread(isDaemon = true) { handle(client) }
            }
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        try {
            socket?.close()
        } catch (e: IOException) {
            socket = null
        }
        socket = null
    }

    @Synchronized
    private fun open(): ServerSocket? {
        if (stopped) return null
        socket = bind(PREFERRED_PORT) ?: bind(0)
        return socket
    }

    private fun bind(port: Int): ServerSocket? = try {
        ServerSocket(port)
    } catch (e: IOException) {
        null
    }

    private fun handle(client: Socket) {
        try {
            client.use {
                it.soTimeout = CLIENT_TIMEOUT_MS
                val input = it.getInputStream().buffered()
                val request = readLine(input) ?: return
                var length = 0
                while (true) {
                    val header = readLine(input) ?: return
                    if (header.isEmpty()) break
                    if (header.startsWith("Content-Length:", true)) {
                        length = header.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                var address: String? = null
                if (request.startsWith("POST ") && length in 1..MAX_BODY) {
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val count = input.read(body, read, length - read)
                        if (count < 0) return
                        read += count
                    }
                    address = formValue(String(body, Charsets.US_ASCII))
                }
                respond(it.getOutputStream(), if (address == null) FORM_PAGE else DONE_PAGE)
                if (address != null && submitted.compareAndSet(false, true)) {
                    stop()
                    onSubmit(address)
                }
            }
        } catch (e: IOException) {
            return
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (line.length < MAX_LINE) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) return line.toString().trimEnd('\r')
            line.append(value.toChar())
        }
        return null
    }

    private fun formValue(body: String): String? {
        val encoded = body.split('&').firstOrNull { it.startsWith("url=") } ?: return null
        return try {
            M3uParser.normalizeUrl(URLDecoder.decode(encoded.substring(4), "UTF-8"))
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun respond(output: OutputStream, page: String) {
        val body = page.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        private const val PREFERRED_PORT = 8080
        private const val CLIENT_TIMEOUT_MS = 5000
        private const val MAX_LINE = 4096
        private const val MAX_BODY = 16384

        private const val HEAD = "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Lite IPTV</title><style>" +
            "body{margin:0;padding:24px;background:#101418;color:#fff;font-family:sans-serif}" +
            "input,button{box-sizing:border-box;width:100%;padding:14px;font-size:16px;" +
            "border-radius:6px;border:0;margin-top:12px}" +
            "button{background:#1565c0;color:#fff}" +
            "</style></head><body>"

        private const val FORM_PAGE = HEAD +
            "<h2>Send playlist to TV</h2>" +
            "<form method=\"POST\" action=\"/\" accept-charset=\"UTF-8\">" +
            "<input type=\"text\" name=\"url\" inputmode=\"url\" autocapitalize=\"off\" " +
            "autocorrect=\"off\" spellcheck=\"false\" placeholder=\"http://example.com/list.m3u\" required>" +
            "<button type=\"submit\">Load on TV</button></form></body></html>"

        private const val DONE_PAGE = HEAD +
            "<h2>Sent to TV</h2><p>You can close this page.</p></body></html>"

        fun localIpv4(): String? = try {
            NetworkInterface.getNetworkInterfaces()
                ?.iterator()
                ?.asSequence()
                ?.filter { it.isUp && !it.isLoopback }
                ?.sortedBy {
                    when {
                        it.name.startsWith("wlan") -> 0
                        it.name.startsWith("eth") -> 1
                        else -> 2
                    }
                }
                ?.flatMap { it.inetAddresses.iterator().asSequence() }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: SocketException) {
            null
        }
    }
}
