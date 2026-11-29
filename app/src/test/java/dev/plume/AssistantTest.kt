package dev.plume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AssistantTest {
    private val key = "sk-ant-api03-" + "aB3_-".repeat(19) + "xyzAA"

    @Test fun keyCheck() {
        assertTrue(Assistant.validKey(key))
        assertFalse(Assistant.validKey(""))
        assertFalse(Assistant.validKey("sk-ant-short"))
        assertFalse(Assistant.validKey("0123456789abcdef0123456789abcdef")) // a TMDB key
        assertFalse(Assistant.validKey("$key\n"))
        assertFalse(Assistant.validKey("sk-ant-" + "a".repeat(201)))
        assertFalse(Assistant.validKey("sk-ant-api03-has space-0123456789abcdef"))
    }

    @Test fun phoneSendsAClaudeKey() {
        val address = InetAddress.getByName("127.0.0.1")
        val received = LinkedBlockingQueue<String>()
        val transfer = TmdbKeyTransfer(address, Assistant.FORM) { received.add(it) }
        try {
            val url = URI(transfer.url)
            fun request(method: String, headers: String = "", body: String = ""): String =
                Socket(address, url.port).use { phone ->
                    phone.soTimeout = 2000
                    phone.getOutputStream().write(("$method ${url.path} HTTP/1.1\r\nHost: ${url.authority}\r\n" +
                        headers + "\r\n" + body).encodeToByteArray())
                    phone.getInputStream().bufferedReader().readText()
                }

            assertTrue(request("GET").contains("<h1>Send a Claude API key</h1>"))
            val form = "Content-Type: application/x-www-form-urlencoded\r\nOrigin: http://${url.authority}\r\n"
            val tooLong = "key=sk-ant-" + "a".repeat(300)
            assertTrue(request("POST", form + "Content-Length: ${tooLong.length}\r\n", tooLong).startsWith("HTTP/1.1 400"))
            val tmdb = "key=0123456789abcdef0123456789abcdef"
            assertTrue(request("POST", form + "Content-Length: ${tmdb.length}\r\n", tmdb).startsWith("HTTP/1.1 400"))
            val body = "key=$key"
            val response = request("POST", form + "Content-Length: ${body.length}\r\n", body)
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(key !in response)
            assertEquals(key, received.poll(2, TimeUnit.SECONDS))
        } finally {
            transfer.stop()
        }
    }
}
