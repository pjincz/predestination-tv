package io.jcz.predestination.exo

import android.net.Uri
import androidx.media3.datasource.DataSpec
import java.net.InetAddress
import java.net.URI
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class WebPlaybackTest {
    @Test fun authorizedBrowserSuppliesOnlyRequestedRangeAndStopsOnDisconnect() {
        val admin = AdminPage(RuntimeEnvironment.getApplication())
        val peer = InetAddress.getByName("127.0.0.1")
        val origin = "http://127.0.0.1:7777"
        val request = HttpRequest("GET", "/", mapOf("host" to "127.0.0.1:7777"), byteArrayOf(), peer)
        val pairing = admin.handle(request, origin)
        val claim = pairing.headers.getValue("Set-Cookie").substringBefore(';')
        admin.resolve(admin.awaitingApproval()!!, true)
        val page = admin.handle(request.copy(headers = request.headers + ("cookie" to claim)), origin)
        assertTrue(page.body.contains("/web/player.js"))
        assertTrue(page.headers.getValue("Set-Cookie").contains("Path=/;"))
        val cookie = page.headers.getValue("Set-Cookie").substringBefore(';')
        val actions = LinkedBlockingQueue<SoapAction>()
        var current = ""
        val renderer = object : Renderer {
            override fun action(service: String, action: SoapAction): Map<String, String> {
                if (action.name.startsWith("Get")) return mapOf("CurrentURI" to current)
                if (action.name == "SetAVTransportURI") current = action.args.getValue("CurrentURI")
                actions.add(action)
                return emptyMap()
            }
            override fun event(service: String) = emptyMap<String, String>()
        }
        val server = WebPlayback(peer, origin, admin, renderer)
        val http = HttpServer(peer, mediaUpload = server::receiveFile) { HttpResponse(404) }
        server.start()
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (server.port == 0 && System.nanoTime() < until) Thread.sleep(10)
            val endpoint = URI("ws://127.0.0.1:${server.port}/playback")
            val requested = LinkedBlockingQueue<Long>()
            val states = LinkedBlockingQueue<String>()
            fun browser(headers: Map<String, String>) = object : WebSocketClient(endpoint, headers) {
                override fun onOpen(handshake: ServerHandshake) {}
                override fun onClose(code: Int, reason: String, remote: Boolean) { states.add(code.toString()) }
                override fun onError(error: Exception) {}
                override fun onMessage(message: String) {
                    val json = JSONObject(message)
                    if (json.getString("type") == "state") states.add("state")
                    if (json.getString("type") != "read") return
                    requested.add(json.getLong("offset"))
                    val id = json.getString("id")
                    val connection = URL("http://127.0.0.1:${http.port}/playback/input/$id").openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "PUT"
                        connection.doOutput = true
                        val size = json.getInt("length")
                        connection.setFixedLengthStreamingMode(size)
                        connection.outputStream.use { it.write(ByteArray(size) { 42 }) }
                        assertEquals(200, connection.responseCode)
                    } finally { connection.disconnect() }
                }
            }
            val denied = browser(mapOf("Origin" to origin))
            denied.connectBlocking(3, TimeUnit.SECONDS)
            assertEquals("1008", states.poll(3, TimeUnit.SECONDS))
            val ws = browser(mapOf("Cookie" to cookie, "Origin" to origin))
            assertTrue(ws.connectBlocking(3, TimeUnit.SECONDS))
            try {
                assertEquals("state", states.poll(3, TimeUnit.SECONDS))
                val end = 5L * 1024 * 1024 * 1024
                ws.send(JSONObject().put("type","file").put("key",1).put("name","sample.mp4").put("size",end).toString())
                val uri = actions.poll(3, TimeUnit.SECONDS)!!.args.getValue("CurrentURI")
                assertEquals("Play", actions.poll(3, TimeUnit.SECONDS)!!.name)
                val source = BrowserMedia.factory(RuntimeEnvironment.getApplication()).createDataSource()
                val spec = DataSpec.Builder().setUri(Uri.parse(uri)).setPosition(end - 6).build()
                assertEquals(6L, source.open(spec))
                val buffer = ByteArray(6)
                assertEquals(6, source.read(buffer, 0, 6))
                assertArrayEquals(ByteArray(6) { 42 }, buffer)
                assertEquals(-1, source.read(buffer, 0, 6))
                assertEquals(end - 6, requested.poll(1, TimeUnit.SECONDS))
                source.close()
                ws.send("""{"type":"seek","seconds":65}""")
                assertEquals("00:01:05", actions.poll(3, TimeUnit.SECONDS)!!.args["Target"])
            } finally { ws.closeBlocking() }
            assertEquals("Stop", actions.poll(3, TimeUnit.SECONDS)!!.name)
        } finally { server.shutdown(); http.close() }
    }
}
