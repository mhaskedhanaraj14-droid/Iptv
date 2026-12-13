package com.lite.iptv

import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL

data class Channel(val name: String, val url: String)

object M3uParser {

    const val USER_AGENT = "LiteIPTV/1.0 (Android TV)"
    private const val MAX_CHANNELS = 500
    private const val MAX_REDIRECTS = 5
    private const val TIMEOUT_MS = 10000

    fun normalizeUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        val address = if (text.contains("://")) text else "http://$text"
        val supported = address.startsWith("http://", true) || address.startsWith("https://", true)
        return if (supported) address else null
    }

    fun fetch(address: String): List<Channel> {
        var url = URL(address)
        for (hop in 0..MAX_REDIRECTS) {
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", USER_AGENT)
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("HTTP $code")
                    url = URL(connection.url, location)
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                val base = connection.url
                return connection.inputStream.bufferedReader().useLines { parse(it, base) }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    fun parse(lines: Sequence<String>, base: URL): List<Channel> {
        val channels = ArrayList<Channel>()
        var title: String? = null
        for (raw in lines) {
            val line = raw.removePrefix("﻿").trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-TARGETDURATION") || line.startsWith("#EXT-X-STREAM-INF") ->
                    return listOf(Channel("Live Stream", base.toString()))
                line.startsWith("#EXTINF", true) -> title = titleOf(line)
                line.startsWith("#") -> Unit
                title != null -> {
                    val name = title.ifEmpty { "Channel ${channels.size + 1}" }
                    channels.add(Channel(name, resolve(base, line)))
                    title = null
                    if (channels.size == MAX_CHANNELS) break
                }
            }
        }
        return channels
    }

    private fun titleOf(line: String): String {
        var quoted = false
        for (index in line.indices) {
            when (line[index]) {
                '"' -> quoted = !quoted
                ',' -> if (!quoted) return line.substring(index + 1).trim()
            }
        }
        return line.substringAfterLast(',', "").trim()
    }

    private fun resolve(base: URL, line: String): String {
        if (line.contains("://")) return line
        return try {
            URL(base, line).toString()
        } catch (e: MalformedURLException) {
            line
        }
    }
}
