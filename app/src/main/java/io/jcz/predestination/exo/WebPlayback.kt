package io.jcz.predestination.exo

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.io.InputStream
import java.io.FilterInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class WebPlayback(address: InetAddress, private val origin: String,
    private val admin: AdminPage, private val renderer: Renderer) :
    WebSocketServer(InetSocketAddress(address, 0), 2,
        listOf(Draft_6455(emptyList(), listOf(org.java_websocket.protocols.Protocol("")), 8192))) {

    private val clients = ConcurrentHashMap<WebSocket, Client>()
    private val ticks = Executors.newSingleThreadScheduledExecutor()
    private class Client(val request: HttpRequest) {
        @Volatile var uri = ""
        @Volatile var shareId = ""
        val reads = ConcurrentHashMap<String, Upload>()
    }

    private class Upload(val length: Long) {
        val input = CompletableFuture<InputStream>()
        val done = CountDownLatch(1)
        fun close() {
            input.completeExceptionally(IOException("Browser upload closed"))
            done.countDown()
        }
    }

    private val listening = java.util.concurrent.CountDownLatch(1)

    fun listeningPort(): Int {
        check(listening.await(3, TimeUnit.SECONDS)) { "Playback socket did not start" }
        return port
    }

    override fun onStart() {
        listening.countDown()
        connectionLostTimeout = 15
        ticks.scheduleWithFixedDelay({ runCatching { broadcastState() } }, 0, 1, TimeUnit.SECONDS)
    }

    override fun onOpen(ws: WebSocket, handshake: ClientHandshake) {
        val request = HttpRequest("GET", handshake.resourceDescriptor,
            mapOf("cookie" to handshake.getFieldValue("Cookie")), byteArrayOf(), ws.remoteSocketAddress.address)
        if (handshake.resourceDescriptor != "/playback" || handshake.getFieldValue("Origin") != origin ||
            !admin.mayControl(request) || clients.size >= 8) {
            ws.close(1008, "Access denied")
            return
        }
        clients[ws] = Client(request)
    }

    private fun action(name: String, vararg args: Pair<String, String>) =
        renderer.action(AV, SoapAction(name, mapOf("InstanceID" to "0", *args)))

    private fun play(uri: String) {
        action("SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to "")
        action("Play", "Speed" to "1")
    }

    private fun broadcastState() {
        if (clients.isEmpty()) return
        val info = action("GetPositionInfo")
        val state = action("GetTransportInfo")
        val live = renderer.liveMode()
        val message = JSONObject().put("type", "state")
            .put("live", live).put("state", if (live) "PLAYING" else state["CurrentTransportState"]).put("position", info["RelTime"])
            .put("localName", BrowserMedia.fileName(info["TrackURI"]))
            .put("duration", info["TrackDuration"]).put("uri", info["TrackURI"])
            .put("title", if (info["TrackURI"].isNullOrEmpty()) "" else renderer.playbackTitle())
        for ((ws, client) in clients) {
            if (!admin.mayControl(client.request)) ws.close(1008, "Session expired")
            else if (ws.isOpen && !ws.hasBufferedData()) {
                val ownsFile = client.uri.isNotEmpty() && client.uri == info["TrackURI"]
                ws.send(message.put("ownsFile", ownsFile).toString())
            }
        }
    }

    override fun onMessage(ws: WebSocket, message: String) {
        val client = clients[ws] ?: return
        if (!admin.mayControl(client.request)) { ws.close(1008); return }
        try {
            require(message.length <= 8192)
            val msg = JSONObject(message)
            when (msg.getString("type")) {
                "bindShare" -> {
                    require(origin.startsWith("https://"))
                    val id = msg.getString("id")
                    require(java.util.UUID.fromString(id).toString() == id)
                    renderer.signal("status", id, "")
                    client.shareId = id
                }
                "url" -> {
                    val uri = Protocol.mediaUri(msg.getString("url"))
                    require(java.net.URI(uri).host != BrowserMedia.HOST)
                    play(uri)
                }
                "file" -> {
                    val size = msg.getLong("size")
                    val name = msg.getString("name")
                    require(name.substringAfterLast('.', "").lowercase() !in setOf("jpg", "jpeg", "png", "gif", "webp", "m3u", "m3u8", "mpd")) { "Choose a standalone audio or video file" }
                    require(size in 1..9007199254740991L && name.length in 1..255)
                    val key = msg.getInt("key")
                    val uri = BrowserMedia.register(BrowserMedia.File(name, size) { offset, length ->
                        openUpload(ws, client, key, offset, length)
                    })
                    try { play(uri) } catch (e: Exception) { BrowserMedia.forget(uri); throw e }
                    BrowserMedia.forget(client.uri)
                    client.uri = uri
                }
                "uploadFailed" -> client.reads[msg.getString("id")]?.close()
                "play" -> action("Play", "Speed" to "1")
                "pause" -> action("Pause")
                "stop" -> action("Stop")
                "seek" -> {
                    val seconds = msg.getDouble("seconds")
                    require(seconds.isFinite() && seconds >= 0)
                    action("Seek", "Unit" to "REL_TIME", "Target" to Protocol.time(seconds))
                }
                else -> throw IllegalArgumentException("Unknown command")
            }
        } catch (e: Exception) {
            if (ws.isOpen) ws.send(JSONObject().put("type", "error").put("message", e.message ?: "Playback failed").toString())
        }
    }

    private fun openUpload(ws: WebSocket, client: Client, key: Int, offset: Long, length: Long): InputStream {
        val id = UUID.randomUUID().toString()
        val upload = Upload(length)
        client.reads[id] = upload
        fun finish(cancel: Boolean) {
            if (!client.reads.remove(id, upload)) return
            upload.close()
            if (cancel && ws.isOpen) runCatching {
                ws.send(JSONObject().put("type", "cancelRead").put("id", id).toString())
            }
        }
        try {
            ws.send(JSONObject().put("type", "read").put("key", key).put("id", id)
                .put("offset", offset).put("length", length).toString())
            val input = upload.input.get(12, TimeUnit.SECONDS)
            return object : FilterInputStream(input) {
                private var remaining = length
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val n = super.read(bytes, offset, length)
                    if (n > 0) remaining -= n
                    if (remaining == 0L) finish(false)
                    return n
                }
                override fun close() = finish(remaining != 0L)
            }
        } catch (e: Exception) {
            finish(true)
            throw IOException("Browser upload unavailable", e)
        }
    }

    fun receiveFile(request: HttpRequest, input: InputStream, length: Long): HttpResponse {
        val id = request.path.removePrefix("/playback/input/")
        for (client in clients.values) {
            val upload = client.reads[id] ?: continue
            if (request.peer != client.request.peer || length != upload.length) return HttpResponse(403)
            if (!upload.input.complete(input)) return HttpResponse(409)
            // HttpServer owns the socket. Keep it open until the loader finishes or seeks.
            upload.done.await()
            return HttpResponse(200)
        }
        return HttpResponse(404)
    }

    override fun onClose(ws: WebSocket, code: Int, reason: String, remote: Boolean) {
        val client = clients.remove(ws) ?: return
        if (client.shareId.isNotEmpty()) {
            runCatching { renderer.signal("stop", client.shareId, "") }.onSuccess {
                AppLog.record("TvScreenShare", "Stopped after sender control socket closed ($code)")
            }
        }
        client.reads.values.forEach { it.close() }
        if (client.uri.isNotEmpty()) {
            BrowserMedia.forget(client.uri)
            runCatching { renderer.stopIfCurrent(client.uri) }
        }
    }

    override fun onError(ws: WebSocket?, error: Exception) {
        AppLog.record("TvWebPlayback", error.message ?: error.javaClass.simpleName)
    }

    fun shutdown() {
        ticks.shutdownNow()
        Thread({ runCatching { stop(1000) } }, "web-playback-close").start()
    }
}
