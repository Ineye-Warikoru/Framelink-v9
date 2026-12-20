package cam.frame

import android.app.*
import android.content.Intent
import android.media.*
import android.net.*
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Surface
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.*
import kotlin.concurrent.thread
import kotlin.random.Random

class Broadcast : Service() {
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel("live", "Streaming", NotificationManager.IMPORTANCE_LOW)
            )
        startForeground(
            1,
            Notification.Builder(this, "live")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("FrameLink • Camera streaming")
                .setContentIntent(
                    PendingIntent.getActivity(
                        this,
                        0,
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                )
                .build(),
        )
        return START_NOT_STICKY
    }
}

fun md5(s: String) =
    MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

class Digest(val pass: String) {
    val nonce = UUID.randomUUID().toString()
    val challenge =
        "WWW-Authenticate: Digest realm=\"FrameLink\", nonce=\"$nonce\", algorithm=MD5\r\n"

    fun valid(header: String, method: String, url: String): Boolean {
        fun field(k: String) = Regex("(?:^|[ ,])$k=\"?([^\", ]+)").find(header)?.groupValues?.get(1)
        val uri = field("uri")
        if (field("nonce") != nonce || field("username") != "camera" || uri == null) {
            android.util.Log.w("FrameLink", "digest rejected (nonce/user/uri): method=$method requestUri=$url header=$header")
            return false
        }
        val hash = md5("camera:FrameLink:$pass")
        val target = md5("$method:$uri")
        val ok = field("response")?.equals(md5("$hash:$nonce:$target"), true) == true
        if (!ok) android.util.Log.w("FrameLink", "digest rejected (response): method=$method requestUri=$url headerUri=$uri")
        return ok
    }
}

fun InputStream.line(): String {
    val b = StringBuilder()
    while (b.length < 8192) {
        val n = read()
        if (n < 0) throw EOFException()
        if (n == 10) return b.toString().trim()
        if (n == 36 && b.isEmpty()) {
            read()
            val len = read() * 256 + read()
            DataInputStream(this).readFully(ByteArray(len.coerceIn(0, 65535)))
        } else b.append(n.toChar())
    }
    throw IOException()
}

fun InputStream.headers(): Map<String, String> {
    val map = mutableMapOf<String, String>()
    repeat(64) {
        val l = line()
        if (l.isBlank()) return map
        map[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
    }
    throw IOException()
}

fun ByteBuffer.bytes() = ByteArray(remaining()).also { get(it) }

fun nals(b: ByteArray): List<ByteArray> {
    val result = mutableListOf<ByteArray>()
    var start = 0
    var i = 2
    while (i < b.size) {
        if (b[i].toInt() == 1 && b[i - 1].toInt() == 0 && b[i - 2].toInt() == 0) {
            val end = if (i > 2 && b[i - 3].toInt() == 0) i - 3 else i - 2
            if (end > start) result.add(b.copyOfRange(start, end))
            start = i + 1
        }
        i++
    }
    if (start < b.size) result.add(b.copyOfRange(start, b.size))
    return result
}

class Stream(val cam: Camera) {
    val cm = cam.ctx.getSystemService(ConnectivityManager::class.java)
    val wifi =
        cm.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: error("Connect to Wi-Fi first")
    val ip =
        cm.getLinkProperties(wifi)
            ?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?: error("Private Wi-Fi IPv4 required")
    val url = "rtsp://${ip.hostAddress}:${cam.port}/live"
    val size = cam.size
    val fps = cam.fps
    val rate = cam.mbps
    val pass = cam.password
    val peers = CopyOnWriteArrayList<Peer>()
    val sockets = CopyOnWriteArrayList<Socket>()
    val rtsp = ServerSocket()
    var onvif: Onvif? = null
    lateinit var codec: MediaCodec
    lateinit var surface: Surface
    @Volatile var running = true
    var wifiLock: WifiManager.WifiLock? = null
    @Volatile var mb = 0.0
    @Volatile var params = listOf<ByteArray>()

    fun start() {
        val f =
            MediaFormat.createVideoFormat("video/avc", size.width, size.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, rate * 1000000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                )
            }
        val name =
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .codecInfos
                .firstOrNull {
                    it.isEncoder &&
                        it.isHardwareAccelerated &&
                        it.supportedTypes.contains("video/avc") &&
                        it.getCapabilitiesForType("video/avc").isFormatSupported(f)
                }
                ?.name ?: error("No hardware AVC encoder for these settings")
        runCatching {
            f.setInteger(MediaFormat.KEY_LATENCY, 1)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            val caps =
                MediaCodecList(MediaCodecList.REGULAR_CODECS)
                    .codecInfos
                    .first { it.name == name }
                    .getCapabilitiesForType("video/avc")
            if (
                caps.encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
            )
                f.setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
        }
        runCatching {
            wifiLock =
                cam.ctx.applicationContext
                    .getSystemService(WifiManager::class.java)
                    ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "FrameLink")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
        }
        codec = MediaCodec.createByCodecName(name)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
        serve(rtsp, cam.port) { Peer(it).run() }
        if (cam.discover) {
            onvif = Onvif(this)
            onvif!!.start()
        }
        thread {
            runCatching { drain() }
                .onFailure {
                    if (running)
                        cam.handler.post {
                            if (cam.stream === this) {
                                cam.message("Encoder stopped")
                                cam.stop()
                            }
                        }
                }
        }
    }

    fun serve(server: ServerSocket, port: Int, handle: (Socket) -> Unit) {
        server.reuseAddress = true
        server.bind(InetSocketAddress(ip, port))
        thread {
            runCatching {
                while (running) {
                    val s = server.accept()
                    runCatching { s.tcpNoDelay = true }
                    if (!s.inetAddress.isSiteLocalAddress || sockets.size >= 12) {
                        s.close()
                        continue
                    }
                    sockets.add(s)
                    thread {
                        runCatching {
                            s.use {
                                it.soTimeout = 90000
                                handle(it)
                            }
                        }
                        sockets.remove(s)
                    }
                }
            }
        }
    }

    fun close() {
        running = false
        runCatching { wifiLock?.release() }
        runCatching { rtsp.close() }
        onvif?.close()
        sockets.forEach { runCatching { it.close() } }
        thread {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface.release() }
        }
    }

    fun drain() {
        val info = MediaCodec.BufferInfo()
        var t = System.currentTimeMillis()
        var bytes = 0L
        while (running) {
            val ix = codec.dequeueOutputBuffer(info, 30000)
            if (ix == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = codec.outputFormat
                params = listOf("csd-0", "csd-1").flatMap { nals(fmt.getByteBuffer(it)!!.bytes()) }
            }
            if (ix < 0) continue
            val data = codec.getOutputBuffer(ix)!!.bytes()
            codec.releaseOutputBuffer(ix, false)
            bytes += data.size
            val now = System.currentTimeMillis()
            if (now - t >= 1000) {
                mb = bytes * 0.008 / (now - t)
                bytes = 0
                t = now
            }
            if (peers.isEmpty() || info.flags and 2 != 0) continue
            val frame = (if (info.flags and 1 != 0) params else emptyList()) + nals(data)
            val stamp = (info.presentationTimeUs * 90 / 1000).toInt()
            peers.forEach { it.queue.offer(frame to stamp) }
        }
    }

    inner class Peer(val socket: Socket) {
        val queue = ArrayBlockingQueue<Pair<List<ByteArray>, Int>>(4)
        val out = DataOutputStream(socket.getOutputStream())
        val input = socket.getInputStream().buffered()
        val auth = Digest(pass)
        val session = Random.nextInt(10000, 99999999)
        var seq = Random.nextInt(65535)
        val ssrc = Random.nextInt()
        var udp: DatagramSocket? = null
        var port = 0
        var channel = 0

        fun run() {
            try {
                while (running) {
                    val req = input.line().split(' ')
                    val method = req[0]
                    val uri = req[1]
                    val h = input.headers()
                    val cseq = h["cseq"]?.toIntOrNull() ?: 0
                    fun reply(extra: String = "", body: String = "", status: String = "200 OK") {
                        synchronized(out) {
                            out.writeBytes(
                                "RTSP/1.0 $status\r\nCSeq: $cseq\r\n${extra}Content-Length: ${body.length}\r\n\r\n$body"
                            )
                            out.flush()
                        }
                    }
                    if (method != "OPTIONS" && !auth.valid(h["authorization"] ?: "", method, uri)) {
                        reply(auth.challenge, status = "401 Unauthorized")
                        continue
                    }
                    when (method) {
                        "OPTIONS" ->
                            reply(
                                "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n"
                            )
                        "DESCRIBE" -> {
                            val p = params
                            if (p.size < 2) {
                                reply(status = "503 Service Unavailable")
                                continue
                            }
                            val sets =
                                p.joinToString(",") { Base64.getEncoder().encodeToString(it) }
                            val profile = p[0].slice(1..3).joinToString("") { "%02x".format(it) }
                            reply(
                                "Content-Type: application/sdp\r\nContent-Base: $url/\r\n",
                                "v=0\r\no=- $session 1 IN IP4 ${ip.hostAddress}\r\ns=FrameLink\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;profile-level-id=$profile;sprop-parameter-sets=$sets\r\na=control:trackID=0\r\n",
                            )
                        }
                        "SETUP" -> {
                            val v = h["transport"]!!
                            val transport =
                                if (v.contains("TCP", true)) {
                                    channel =
                                        v.substringAfter("interleaved=")
                                            .substringBefore('-')
                                            .toIntOrNull() ?: 0
                                    "RTP/AVP/TCP;unicast;interleaved=$channel-${channel+1}"
                                } else {
                                    port =
                                        v.substringAfter("client_port=")
                                            .substringBefore('-')
                                            .toInt()
                                    require(port in 1024..65534)
                                    udp = DatagramSocket(0, ip)
                                    val sp = udp!!.localPort
                                    "RTP/AVP;unicast;client_port=$port-${port+1};server_port=$sp-${sp+1}"
                                }
                            reply("Session: $session;timeout=60\r\nTransport: $transport\r\n")
                        }
                        "PLAY" -> {
                            reply("Session: $session\r\n")
                            if (peers.addIfAbsent(this)) {
                                codec.setParameters(
                                    Bundle().apply {
                                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                    }
                                )
                                thread {
                                    runCatching {
                                        while (this in peers) {
                                            val (frame, stamp) =
                                                queue.poll(1, TimeUnit.SECONDS) ?: continue
                                            frame.forEachIndexed { i, b ->
                                                send(b, stamp, i == frame.lastIndex)
                                            }
                                        }
                                    }
                                    socket.close()
                                }
                            }
                        }
                        "GET_PARAMETER" -> reply("Session: $session\r\n")
                        "TEARDOWN" -> {
                            reply()
                            return
                        }
                        else -> reply(status = "405 Method Not Allowed")
                    }
                }
            } finally {
                peers.remove(this)
                udp?.close()
            }
        }

        fun send(b: ByteArray, ts: Int, last: Boolean) {
            val split = b.size > 1300
            var i = if (split) 1 else 0
            while (i < b.size) {
                val n = minOf(1300, b.size - i)
                val end = i + n == b.size
                val packet =
                    ByteBuffer.allocate(12 + n + if (split) 2 else 0)
                        .apply {
                            put(128.toByte())
                            put((if (last && end) 224 else 96).toByte())
                            putShort(seq++.toShort())
                            putInt(ts)
                            putInt(ssrc)
                            if (split) {
                                put(((b[0].toInt() and 224) or 28).toByte())
                                put(
                                    ((b[0].toInt() and 31) or
                                            (if (i == 1) 128 else if (end) 64 else 0))
                                        .toByte()
                                )
                            }
                            put(b, i, n)
                        }
                        .array()
                i += n
                val u = udp
                if (u != null) u.send(DatagramPacket(packet, packet.size, socket.inetAddress, port))
                else {
                    val framed =
                        ByteBuffer.allocate(4 + packet.size)
                            .apply {
                                put(36.toByte())
                                put(channel.toByte())
                                putShort(packet.size.toShort())
                                put(packet)
                            }
                            .array()
                    synchronized(out) {
                        out.write(framed)
                        out.flush()
                    }
                }
            }
        }
    }
}
