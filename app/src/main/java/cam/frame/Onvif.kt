package cam.frame

import android.net.wifi.WifiManager
import java.net.*
import java.util.UUID
import kotlin.concurrent.thread

class Onvif(val stream: Stream) {
    val http = ServerSocket()
    val group = InetAddress.getByName("239.255.255.250")
    val iface = NetworkInterface.getByInetAddress(stream.ip)
    val lock =
        stream.cam.ctx.getSystemService(WifiManager::class.java).createMulticastLock("FrameLink")
    var socket: MulticastSocket? = null
    val prefs = stream.cam.prefs
    val id =
        prefs.getString("uuid", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("uuid", it).apply() }
    val host = "http://${stream.ip.hostAddress}:8080/onvif"
    val device = "$host/device_service"
    val media = "$host/media_service"
    val dev = "http://www.onvif.org/ver10/device/wsdl"
    val med = "http://www.onvif.org/ver10/media/wsdl"
    val wsd = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
    val ns =
        """xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="$wsd" xmlns:dn="http://www.onvif.org/ver10/network/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema" xmlns:tds="$dev" xmlns:trt="$med""""
    val scopes =
        "onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/FrameLink onvif://www.onvif.org/hardware/Android"

    fun announce(action: String, rel: String = ""): ByteArray {
        val to =
            if (rel.isEmpty()) "urn:schemas-xmlsoap-org:ws:2005:04:discovery"
            else "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous"
        val match =
            "<a:EndpointReference><a:Address>urn:uuid:$id</a:Address></a:EndpointReference><d:Types>dn:NetworkVideoTransmitter</d:Types><d:Scopes>$scopes</d:Scopes><d:XAddrs>$device</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion>"
        val content = if (rel.isEmpty()) match else "<d:ProbeMatch>$match</d:ProbeMatch>"
        return "<s:Envelope $ns><s:Header><a:MessageID>urn:uuid:${UUID.randomUUID()}</a:MessageID>$rel<a:To>$to</a:To><a:Action>$wsd/$action</a:Action></s:Header><s:Body><d:$action>$content</d:$action></s:Body></s:Envelope>"
            .toByteArray()
    }

    fun start() {
        stream.serve(http, 8080) { handle(it) }
        lock.acquire()
        val sock = MulticastSocket(3702)
        socket = sock
        sock.networkInterface = iface
        sock.joinGroup(InetSocketAddress(group, 3702), iface)
        thread {
            runCatching {
                val hello = announce("Hello")
                sock.send(DatagramPacket(hello, hello.size, group, 3702))
                while (stream.running) {
                    val packet = DatagramPacket(ByteArray(10000), 10000)
                    sock.receive(packet)
                    if (!packet.address.isSiteLocalAddress) continue
                    val xml = String(packet.data, 0, packet.length)
                    if (!Regex("<([\\w]+:)?Probe[ />]").containsMatchIn(xml)) continue
                    val mid =
                        Regex("MessageID[^>]*>([a-zA-Z0-9:.-]{1,120})<")
                            .find(xml)
                            ?.groupValues
                            ?.get(1) ?: continue
                    val data = announce("ProbeMatches", "<a:RelatesTo>$mid</a:RelatesTo>")
                    sock.send(DatagramPacket(data, data.size, packet.socketAddress))
                }
            }
        }
    }

    fun close() {
        runCatching { http.close() }
        socket?.close()
        if (lock.isHeld) lock.release()
    }

    val w = stream.size.width
    val h = stream.size.height
    val source =
        "<tt:Name>Camera</tt:Name><tt:UseCount>1</tt:UseCount><tt:SourceToken>sensor</tt:SourceToken><tt:Bounds x=\"0\" y=\"0\" width=\"$w\" height=\"$h\"/>"
    val encoder =
        "<tt:Name>AVC</tt:Name><tt:UseCount>1</tt:UseCount><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>$w</tt:Width><tt:Height>$h</tt:Height></tt:Resolution><tt:Quality>5</tt:Quality><tt:RateControl><tt:FrameRateLimit>${stream.fps}</tt:FrameRateLimit><tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>${stream.rate*1000}</tt:BitrateLimit></tt:RateControl><tt:H264><tt:GovLength>${stream.fps}</tt:GovLength><tt:H264Profile>Baseline</tt:H264Profile></tt:H264><tt:SessionTimeout>PT60S</tt:SessionTimeout>"

    fun handle(s: Socket) {
        val input = s.getInputStream().buffered()
        val out = s.getOutputStream()
        val auth = Digest(stream.pass)
        while (stream.running) {
            val line = input.line().split(' ')
            val headers = input.headers()
            val data =
                ByteArray(
                    (headers["content-length"]?.toInt() ?: 0).also { require(it in 0..131072) }
                )
            java.io.DataInputStream(input).readFully(data)
            if (!auth.valid(headers["authorization"] ?: "", line[0], line[1])) {
                out.write(
                    "HTTP/1.1 401 Unauthorized\r\n${auth.challenge}Content-Length: 0\r\n\r\n"
                        .toByteArray()
                )
                continue
            }
            val op =
                Regex("<(?:\\w+:)?(Get\\w+)[ />]").find(String(data))?.groupValues?.get(1)
                    ?: "Unknown"
            var tag = "tds"
            val payload =
                when (op) {
                    "GetDeviceInformation" ->
                        "<tds:Manufacturer>FrameLink</tds:Manufacturer><tds:Model>Android</tds:Model><tds:FirmwareVersion>1.0</tds:FirmwareVersion><tds:SerialNumber>$id</tds:SerialNumber><tds:HardwareId>Camera2</tds:HardwareId>"
                    "GetServices" ->
                        listOf(dev to device, med to media).joinToString("") { (ns, addr) ->
                            "<tds:Service><tds:Namespace>$ns</tds:Namespace><tds:XAddr>$addr</tds:XAddr><tds:Version><tt:Major>2</tt:Major><tt:Minor>0</tt:Minor></tds:Version></tds:Service>"
                        }
                    "GetCapabilities" ->
                        "<tds:Capabilities><tt:Device><tt:XAddr>$device</tt:XAddr></tt:Device><tt:Media><tt:XAddr>$media</tt:XAddr><tt:StreamingCapabilities><tt:RTPMulticast>false</tt:RTPMulticast><tt:RTP_TCP>false</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP></tt:StreamingCapabilities></tt:Media></tds:Capabilities>"
                    "GetScopes" ->
                        scopes.split(' ').joinToString("") {
                            "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>$it</tt:ScopeItem></tds:Scopes>"
                        }
                    else -> {
                        tag = "trt"
                        when (op) {
                            "GetProfiles",
                            "GetProfile" -> {
                                val t = op.drop(3)
                                "<trt:$t token=\"main\" fixed=\"true\"><tt:Name>FrameLink</tt:Name><tt:VideoSourceConfiguration token=\"cam\">$source</tt:VideoSourceConfiguration><tt:VideoEncoderConfiguration token=\"avc\">$encoder</tt:VideoEncoderConfiguration></trt:$t>"
                            }
                            "GetVideoSources" ->
                                "<trt:VideoSources token=\"sensor\"><tt:Framerate>${stream.fps}</tt:Framerate><tt:Resolution><tt:Width>$w</tt:Width><tt:Height>$h</tt:Height></tt:Resolution></trt:VideoSources>"
                            "GetVideoSourceConfigurations" ->
                                "<trt:Configurations token=\"cam\">$source</trt:Configurations>"
                            "GetVideoEncoderConfigurations" ->
                                "<trt:Configurations token=\"avc\">$encoder</trt:Configurations>"
                            "GetStreamUri" ->
                                "<trt:MediaUri><tt:Uri>${stream.url}</tt:Uri><tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>true</tt:InvalidAfterReboot><tt:Timeout>PT0S</tt:Timeout></trt:MediaUri>"
                            else -> null
                        }
                    }
                }
            val content =
                if (payload != null) "<$tag:${op}Response>$payload</$tag:${op}Response>"
                else
                    "<s:Fault><s:Code><s:Value>s:Sender</s:Value></s:Code><s:Reason><s:Text xml:lang=\"en\">Unsupported operation</s:Text></s:Reason></s:Fault>"
            val reply = "<s:Envelope $ns><s:Body>$content</s:Body></s:Envelope>".toByteArray()
            out.write(
                "HTTP/1.1 ${if(payload!=null)"200 OK" else "500 Fault"}\r\nContent-Type: application/soap+xml; charset=utf-8\r\nContent-Length: ${reply.size}\r\n\r\n"
                    .toByteArray()
            )
            out.write(reply)
            out.flush()
        }
    }
}
