package com.mobiinfer.demo

import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/** One bounded, stateless completion. No chat history, tools or user data. */
internal fun benchmarkLocal(base: String, key: String, model: String) {
    val endpoint = URI(base)
    require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" &&
        endpoint.port in 1..65535 && endpoint.path == "/v1")
    require(key.matches(Regex("[a-zA-Z0-9_-]{32}")))
    val body = JSONObject("""{"messages":[{"role":"user","content":"Count from 1 to 100."}],
        "max_tokens":64,"temperature":0,"stream":false,"cache_prompt":false}""")
        .put("model",model).toString().toByteArray()
    Socket().use { socket ->
        socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127,0,0,1)),endpoint.port),5000)
        socket.soTimeout=120000
        val header = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:${endpoint.port}\r\n" +
            "Authorization: Bearer $key\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
        val input = socket.getInputStream().buffered()
        val status = ByteArray(12)
        java.io.DataInputStream(input).readFully(status)
        check(String(status,Charsets.US_ASCII).matches(Regex("HTTP/1[.][01] 200"))) {
            "Тест отклонён локальным API"
        }
        val block = ByteArray(8192)
        var size = 0
        while (true) {
            val n = input.read(block)
            if (n < 0) break
            size += n
            check(size <= 1024 * 1024)
        }
    }
}
