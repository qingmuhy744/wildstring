package com.wildstring.app

import android.net.NetworkCapabilities
import com.wildstring.app.cast.DidlMetadata
import com.wildstring.app.cast.DirectDlnaController
import com.wildstring.app.cast.DirectDlnaDiscovery
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.cast.DlnaConnectionException
import com.wildstring.app.cast.DlnaSoapFaultException
import com.wildstring.app.cast.LocalMediaProxy
import com.wildstring.app.cast.ProxySource
import com.wildstring.app.cast.ST_AV_TRANSPORT
import com.wildstring.app.cast.ST_MEDIA_RENDERER
import com.wildstring.app.cast.TransportState
import com.wildstring.app.cast.UpnpSoapClient
import com.wildstring.app.cast.buildDidlLite
import com.wildstring.app.cast.createDirectDlnaHttpClient
import com.wildstring.app.cast.deduplicateDirectDevices
import com.wildstring.app.cast.directDlnaError
import com.wildstring.app.cast.dlnaFeaturesForMime
import com.wildstring.app.cast.escapeXml
import com.wildstring.app.cast.formatUpnpDuration
import com.wildstring.app.cast.normalizedDlnaDeviceId
import com.wildstring.app.cast.parseProtocolInfoCodecs
import com.wildstring.app.cast.parseUpnpDuration
import com.wildstring.app.data.BookCastClip
import com.wildstring.app.data.CastCapabilities
import com.wildstring.app.data.CastDevice
import com.wildstring.app.data.CastNode
import com.wildstring.app.data.Track
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CastEngineTest {
    @Test
    fun directFailuresExplainTheCauseWithoutEchoingSoapOrConnectionDetails() {
        val detail = "http://speaker.local/private?secret=hidden uuid:device 711"
        val cases = listOf(
            DlnaConnectionException(java.net.ConnectException(detail)) to "音箱已离线",
            java.net.NoRouteToHostException(detail) to "音箱已离线",
            DlnaConnectionException(java.net.SocketTimeoutException(detail)) to "读取音箱响应超时",
            java.io.InterruptedIOException(detail) to "读取音箱响应超时",
            DlnaConnectionException(java.net.SocketException(detail)) to "与音箱的连接中断",
            DlnaSoapFaultException("711", detail) to "音箱拒绝定位",
            DlnaSoapFaultException("500", detail) to "投放设备未能执行该指令",
            IllegalArgumentException(detail) to "投放设备未能执行该指令",
        )
        for ((error, expected) in cases) {
            val message = directDlnaError(error)
            assertTrue(message, message.startsWith(expected))
            assertFalse(listOf("http", "secret", "uuid", "711", "500").any { it in message })
        }
        assertTrue(directDlnaError(DlnaSoapFaultException("500", detail), seeking = true).startsWith("音箱拒绝定位"))
    }


    @Test
    fun ssdpPacketAndResponseParsing() {
        assertEquals(listOf(ST_MEDIA_RENDERER, ST_AV_TRANSPORT, "upnp:rootdevice", "ssdp:all"),
            DirectDlnaDiscovery.searchTargets)
        val msearch = DirectDlnaDiscovery.buildMsearchPacket(ST_MEDIA_RENDERER, mxSecs = 3)
        assertTrue(msearch.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(msearch.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(msearch.contains("MAN: \"ssdp:discover\"\r\n"))
        assertTrue(msearch.contains("MX: 3\r\n"))
        assertTrue(msearch.contains("ST: $ST_MEDIA_RENDERER\r\n"))
        assertTrue(msearch.endsWith("\r\n\r\n"))

        val valid = (
            "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=1800\r\n" +
                "LOCATION: http://192.168.21.138:9999/description.xml\r\n" +
                "ST: $ST_MEDIA_RENDERER\r\n" +
                "USN: uuid:xiaoai-7972::upnp:rootdevice\r\n" +
                "SERVER: Linux/3.14 UPnP/1.0 Mi/1.0\r\n\r\n"
            )
        val parsed = DirectDlnaDiscovery.parseSsdpResponse(valid, "192.168.21.138")
        assertNotNull(parsed)
        assertEquals("http://192.168.21.138:9999/description.xml", parsed!!.location)
        assertEquals("uuid:xiaoai-7972::upnp:rootdevice", parsed.usn)
        assertEquals("192.168.21.138", parsed.sourceIp)

        val notify = (
            "NOTIFY * HTTP/1.1\r\n" +
                "Location: https://192.168.21.55:8443/dev.xml\r\n" +
                "NT: $ST_AV_TRANSPORT\r\n\r\n"
            )
        val parsedNotify = DirectDlnaDiscovery.parseSsdpResponse(notify, "192.168.21.55")
        assertNotNull(parsedNotify)
        assertEquals(ST_AV_TRANSPORT, parsedNotify!!.st)

        val invalidScheme = "HTTP/1.1 200 OK\r\nLOCATION: file:///etc/passwd\r\n\r\n"
        assertNull(DirectDlnaDiscovery.parseSsdpResponse(invalidScheme, "127.0.0.1"))
    }

    @Test
    fun discoveryExcludesVpnEvenWhenItAdvertisesWifi() {
        fun eligible(vararg transports: Int) = DirectDlnaDiscovery.isLanTransport(notVpn = true) { it in transports }
        assertFalse(DirectDlnaDiscovery.isLanTransport(notVpn = false) { it == NetworkCapabilities.TRANSPORT_WIFI })
        assertFalse(DirectDlnaDiscovery.isLanTransport(notVpn = false) { it == NetworkCapabilities.TRANSPORT_ETHERNET })
        assertTrue(eligible(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(eligible(NetworkCapabilities.TRANSPORT_ETHERNET))
        assertFalse(eligible(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(eligible(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_ETHERNET))
        assertFalse(eligible(NetworkCapabilities.TRANSPORT_CELLULAR))
    }

    @Test
    fun deviceDescriptionNestedXmlAndCodecs() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <URLBase>http://192.168.21.138:9999</URLBase>
              <device>
                <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
                <friendlyName>Outer Hub</friendlyName>
                <UDN>uuid:outer-hub</UDN>
                <deviceList>
                  <device>
                    <deviceType>$ST_MEDIA_RENDERER</deviceType>
                    <friendlyName>小爱音箱-7972</friendlyName>
                    <manufacturer>Mi, Inc.</manufacturer>
                    <modelName>L09A</modelName>
                    <modelDescription>XiaoAi Smart Speaker</modelDescription>
                    <UDN>uuid:xiaoai-udn-7972</UDN>
                    <serviceList>
                      <service>
                        <serviceType>$ST_AV_TRANSPORT</serviceType>
                        <controlURL>AVTransport/control</controlURL>
                      </service>
                      <service>
                        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                        <controlURL>/RenderingControl/control</controlURL>
                      </service>
                      <service>
                        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                        <controlURL>/ConnectionManager/control</controlURL>
                      </service>
                    </serviceList>
                  </device>
                </deviceList>
              </device>
            </root>
        """.trimIndent()

        val dev = DirectDlnaDiscovery.parseDeviceDescription("http://192.168.21.138:9999/desc.xml", xml)
        assertEquals("uuid:xiaoai-udn-7972", dev.udn)
        assertEquals("dlna:xiaoai-udn-7972", dev.normalizedId)
        assertEquals("小爱音箱-7972", dev.friendlyName)
        assertEquals("L09A", dev.modelName)
        assertEquals("192.168.21.138", dev.host)
        assertEquals(9999, dev.port)
        assertEquals("http://192.168.21.138:9999/AVTransport/control", dev.avTransportControlUrl)
        assertEquals("http://192.168.21.138:9999/RenderingControl/control", dev.renderingControlUrl)
        assertEquals("http://192.168.21.138:9999/ConnectionManager/control", dev.connectionManagerUrl)
        assertTrue(dev.canSetVolume)
        assertTrue(dev.canMute)
        val newer = xml.replace("AVTransport:1", "AVTransport:3")
            .replace("RenderingControl:1", "RenderingControl:2").replace("ConnectionManager:1", "ConnectionManager:4")
        assertEquals(dev, DirectDlnaDiscovery.parseDeviceDescription(dev.location, newer))
        for (invalid in listOf(newer.replace("AVTransport/control", " "), newer.replace("AVTransport:3", "Other:3"))) {
            assertTrue(runCatching { DirectDlnaDiscovery.parseDeviceDescription(dev.location, invalid) }.exceptionOrNull() is java.io.IOException)
        }

        val codecs = parseProtocolInfoCodecs(
            "http-get:*:audio/mpeg:*,http-get:*:audio/flac:DLNA.ORG_OP=01,http-get:*:audio/mp4:*,http-get:*:audio/L16:*",
        )
        assertEquals(listOf("aac", "flac", "lpcm", "mp3", "wav"), codecs)
    }

    @Test
    fun didlLiteAndDurationHelpers() {
        assertEquals("A &amp; B &lt;1&gt; &quot;hi&quot; &apos;x&apos;", escapeXml("A & B <1> \"hi\" 'x'"))
        assertEquals("0:03:25", formatUpnpDuration(205_000L))
        assertEquals("1:01:05", formatUpnpDuration(3_665_000L))
        assertEquals(205_420L, parseUpnpDuration("0:03:25.42"))
        assertNull(parseUpnpDuration("NOT_IMPLEMENTED"))
        assertTrue(dlnaFeaturesForMime("audio/mpeg").contains("DLNA.ORG_PN=MP3"))
        assertTrue(dlnaFeaturesForMime("audio/mp4").contains("DLNA.ORG_PN=AAC_ISO_320"))

        val didl = buildDidlLite(
            DidlMetadata(
                id = "t1",
                title = "晴天 & Snow",
                artist = "周杰伦",
                album = "叶惠美",
                durationMs = 269_000L,
                mimeType = "audio/flac",
                streamUrl = "http://192.168.21.2:41000/stream/tok?a=1&b=2",
                coverUrl = "http://192.168.21.2:41000/cover/tok",
            ),
        )
        assertTrue(didl.contains("<dc:title>晴天 &amp; Snow</dc:title>"))
        assertTrue(didl.contains("<dc:creator>周杰伦</dc:creator>"))
        assertTrue(didl.contains("<upnp:albumArtURI>http://192.168.21.2:41000/cover/tok</upnp:albumArtURI>"))
        assertTrue(didl.contains("duration=\"0:04:29\""))
        assertTrue(didl.contains("http-get:*:audio/flac:"))
        assertTrue(didl.contains("a=1&amp;b=2"))
    }

    @Test
    fun soapClientRoundTripAndFault() {
        val server = MockWebServer()
        val client = createDirectDlnaHttpClient()
        try {
            server.start()
            val controlUrl = server.url("/AVTransport/control").toString()
            val rcUrl = server.url("/RenderingControl/control").toString()
            val soap = UpnpSoapClient(client)

            server.enqueue(
                MockResponse().setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body><u:SetAVTransportURIResponse xmlns:u="$ST_AV_TRANSPORT"/></s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body><u:PlayResponse xmlns:u="$ST_AV_TRANSPORT"/></s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body>
                        <u:GetTransportInfoResponse xmlns:u="$ST_AV_TRANSPORT">
                          <CurrentTransportState>PLAYING</CurrentTransportState>
                          <CurrentTransportStatus>OK</CurrentTransportStatus>
                          <CurrentSpeed>1</CurrentSpeed>
                        </u:GetTransportInfoResponse>
                      </s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body>
                        <u:GetPositionInfoResponse xmlns:u="$ST_AV_TRANSPORT">
                          <Track>1</Track>
                          <TrackDuration>0:03:20</TrackDuration>
                          <RelTime>0:00:45</RelTime>
                          <TrackURI>http://192.168.21.5:8080/stream/abc</TrackURI>
                        </u:GetPositionInfoResponse>
                      </s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body>
                        <u:SetVolumeResponse xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1"/>
                      </s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(500).setBody(
                    """
                    <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                      <s:Body>
                        <s:Fault>
                          <faultcode>s:Client</faultcode>
                          <faultstring>UPnPError</faultstring>
                          <detail>
                            <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
                              <errorCode>501</errorCode>
                              <errorDescription>Action Failed</errorDescription>
                            </UPnPError>
                          </detail>
                        </s:Fault>
                      </s:Body>
                    </s:Envelope>
                    """.trimIndent(),
                ),
            )

            soap.setAvTransportUri(
                controlUrl,
                DidlMetadata("t1", "Song", "Artist", "Album", 200_000L, "audio/mpeg", "http://192.168.21.5:8080/stream/abc"),
            )
            val setUriReq = server.takeRequest()
            assertEquals("\"$ST_AV_TRANSPORT#SetAVTransportURI\"", setUriReq.getHeader("SOAPACTION"))
            assertTrue(setUriReq.body.readUtf8().contains("&lt;DIDL-Lite"))

            soap.play(controlUrl)
            assertEquals("\"$ST_AV_TRANSPORT#Play\"", server.takeRequest().getHeader("SOAPACTION"))

            val info = soap.getTransportInfo(controlUrl)
            assertEquals(TransportState.PLAYING, info.state)
            server.takeRequest()

            val pos = soap.getPositionInfo(controlUrl)
            assertEquals(45_000L, pos.relTimeMs)
            assertEquals(200_000L, pos.durationMs)
            server.takeRequest()

            soap.setVolume(rcUrl, 20)
            val volBody = server.takeRequest().body.readUtf8()
            assertTrue(volBody.contains("<DesiredVolume>20</DesiredVolume>"))

            try {
                soap.pause(controlUrl)
                fail("Expected DlnaSoapFaultException")
            } catch (fault: DlnaSoapFaultException) {
                assertEquals("501", fault.code)
                assertEquals("Action Failed", fault.description)
            }
        } finally {
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun directControllerXiaoAiThreeQuirks() = runBlocking {
        val server = MockWebServer()
        val client = createDirectDlnaHttpClient()
        val proxy = LocalMediaProxy()
        val actions = CopyOnWriteArrayList<Pair<String, String>>()
        val transportState = java.util.concurrent.atomic.AtomicReference("PLAYING")
        val relTime = java.util.concurrent.atomic.AtomicReference("0:00:05")
        val reportedTimes = ConcurrentLinkedQueue<String>()
        val trackDuration = java.util.concurrent.atomic.AtomicReference("0:03:00")
        val nextUriRequests = java.util.concurrent.atomic.AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.getHeader("SOAPACTION").orEmpty().substringAfter('#').trimEnd('"')
                val body = request.body.readUtf8()
                actions.add(action to body)
                return when (action) {
                    "SetNextAVTransportURI" -> {
                        nextUriRequests.incrementAndGet()
                        MockResponse().setResponseCode(500).setBody(
                            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault><detail><UPnPError><errorCode>501</errorCode><errorDescription>Unsupported</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>",
                        )
                    }
                    "Seek" -> {
                        relTime.set(body.substringAfter("<Target>").substringBefore("</Target>"))
                        reportedTimes.clear()
                        reportedTimes.addAll(listOf("0:00:05", "0:00:05", "0:00:06"))
                        MockResponse().setBody("<SeekResponse/>")
                    }
                    "Pause" -> {
                        // XiaoAi speaker quirk: Pause causes TransportState=STOPPED rather than PAUSED_PLAYBACK.
                        transportState.set("STOPPED")
                        MockResponse().setBody("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:PauseResponse xmlns:u=\"$ST_AV_TRANSPORT\"/></s:Body></s:Envelope>")
                    }
                    "Play" -> {
                        reportedTimes.clear()
                        reportedTimes.addAll(listOf("0:00:04", "0:00:05"))
                        transportState.set("PLAYING")
                        MockResponse().setBody("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:PlayResponse xmlns:u=\"$ST_AV_TRANSPORT\"/></s:Body></s:Envelope>")
                    }
                    "GetTransportInfo" -> MockResponse().setBody(
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetTransportInfoResponse xmlns:u=\"$ST_AV_TRANSPORT\"><CurrentTransportState>${transportState.get()}</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed></u:GetTransportInfoResponse></s:Body></s:Envelope>",
                    )
                    "GetPositionInfo" -> MockResponse().setBody(
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetPositionInfoResponse xmlns:u=\"$ST_AV_TRANSPORT\"><Track>1</Track><TrackDuration>${trackDuration.get()}</TrackDuration><RelTime>${reportedTimes.poll() ?: relTime.get()}</RelTime><TrackURI>http://127.0.0.1/stream</TrackURI></u:GetPositionInfoResponse></s:Body></s:Envelope>",
                    )
                    "GetVolume" -> MockResponse().setBody(
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetVolumeResponse xmlns:u=\"urn:schemas-upnp-org:service:RenderingControl:1\"><CurrentVolume>20</CurrentVolume></u:GetVolumeResponse></s:Body></s:Envelope>",
                    )
                    "GetMute" -> MockResponse().setBody(
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:GetMuteResponse xmlns:u=\"urn:schemas-upnp-org:service:RenderingControl:1\"><CurrentMute>0</CurrentMute></u:GetMuteResponse></s:Body></s:Envelope>",
                    )
                    else -> MockResponse().setBody(
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"$ST_AV_TRANSPORT\"/></s:Body></s:Envelope>",
                    )
                }
            }
        }

        try {
            server.start()
            val controlUrl = server.url("/AVTransport/control").toString()
            val rcUrl = server.url("/RenderingControl/control").toString()
            val device = DlnaDevice(
                udn = "uuid:xiaoai-quirk-test",
                normalizedId = "dlna:xiaoai-quirk-test",
                friendlyName = "小爱音箱-7972",
                manufacturer = "Mi",
                modelName = "L09A",
                modelDescription = "",
                location = server.url("/desc.xml").toString(),
                host = "127.0.0.1",
                port = server.port,
                avTransportControlUrl = controlUrl,
                renderingControlUrl = rcUrl,
                connectionManagerUrl = null,
            )
            val tmpFile = File.createTempFile("wildstring-cast-test", ".mp3").apply {
                writeBytes(ByteArray(128))
                deleteOnExit()
            }
            val tracks = listOf(
                Track("t1", "Track 1", listOf("Artist"), "Album", 180_000L, format = "mp3"),
                Track("t2", "Track 2", listOf("Artist"), "Album", 180_000L, format = "mp3"),
                Track("t3", "Track 3", listOf("Artist"), "Album", 180_000L, format = "mp3"),
            )
            val factory = { _: Track, _: DlnaDevice ->
                ProxySource.LocalFile(tmpFile, "audio/mpeg", dlnaFeaturesForMime("audio/mpeg"))
            }
            val controller = DirectDlnaController(UpnpSoapClient(client), proxy) { "127.0.0.1" }

            // Play track 0 -> SetNextAVTransportURI fails with 501 and enters backoff set.
            val started = controller.playQueue(device, tracks, startIndex = 0, sourceFactory = factory)
            assertEquals("playing", started.state)
            assertEquals("t1", started.trackId)
            assertEquals(20, started.volume)
            assertEquals(false, started.muted)
            assertEquals(0, started.queueIndex)
            assertTrue(controller.isNextUriUnsupported(device.normalizedId))
            assertEquals(1, nextUriRequests.get())

            // Quirk 1: Pause -> speaker reports STOPPED, controller must keep state="paused" and not skip to track 2.
            val paused = controller.pause(device)
            assertEquals("paused", paused.state)
            val polledPaused = controller.pollOnce(device, factory)
            assertNotNull(polledPaused)
            assertEquals("paused", polledPaused!!.state)
            assertEquals("t1", polledPaused.trackId)

            val initialUri = actions.first { it.first == "SetAVTransportURI" }.second
            for (reported in listOf("STOPPED", "NO_MEDIA_PRESENT")) {
                transportState.set(reported)
                relTime.set("0:00:00")
                val pausedAgain = checkNotNull(controller.pollOnce(device))
                assertEquals("paused", pausedAgain.state)
                assertEquals(5_000L, pausedAgain.positionMs)
                actions.clear()
                val resumed = controller.resume(device)
                assertEquals("playing", resumed.state)
                assertEquals(listOf("SetAVTransportURI", "Play", "GetTransportInfo", "Seek", "GetPositionInfo", "GetPositionInfo", "GetPositionInfo"), actions.map { it.first })
                assertEquals(initialUri, actions.first().second)
                assertTrue(actions.single { it.first == "Seek" }.second.contains("<Target>0:00:05</Target>"))
                if (reported == "STOPPED") controller.pause(device)
            }

            // Resume -> simulate playback near end then loop wraparound back to 0:00:01 -> must advance to t2.
            relTime.set("0:02:58")
            val nearEnd = controller.pollOnce(device, factory)
            assertEquals("playing", nearEnd!!.state)
            assertEquals(178_000L, nearEnd.positionMs)

            relTime.set("0:00:01")
            val wrappedToTrack2 = controller.pollOnce(device, factory)
            assertNotNull(wrappedToTrack2)
            assertEquals("t2", wrappedToTrack2!!.trackId)
            assertEquals(1, wrappedToTrack2.queueIndex)
            assertEquals("playing", wrappedToTrack2.state)

            // Quirk 3 verification: advancing to Track 2 must NOT call SetNextAVTransportURI again for Track 3.
            assertEquals(1, nextUriRequests.get())

            // Advance to last track t3, simulate wraparound EOF -> must call Stop cleanly.
            val skippedToEnd = controller.next(device, factory)
            assertEquals("t3", skippedToEnd.trackId)
            assertEquals(1, nextUriRequests.get())

            relTime.set("0:02:59")
            controller.pollOnce(device, factory)
            relTime.set("0:00:01")
            val stoppedAtQueueEnd = controller.pollOnce(device, factory)
            assertNotNull(stoppedAtQueueEnd)
            assertEquals("stopped", stoppedAtQueueEnd!!.state)
            assertNull(stoppedAtQueueEnd.queueIndex)
            assertTrue(actions.any { it.first == "Stop" })
        } finally {
            proxy.stop()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun initialRenderingReadsRunTogetherAndOneTimeoutDoesNotFailPlayback() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.device = renderer.device.copy(renderingControlUrl = renderer.device.avTransportControlUrl)
            renderer.renderingBarrier = java.util.concurrent.CountDownLatch(2)
            renderer.delayAction = "GetMute"
            val start = async { renderer.play("podcast_ep_a") }
            renderer.awaitRequest()
            try {
                val started = withTimeout(2_000) { start.await() }
                assertEquals("playing", started.state)
                assertEquals(42, started.volume)
                assertNull(started.muted)
                assertTrue(renderer.actions.indexOf("GetMute") > renderer.actions.indexOf("Play"))
                assertTrue(renderer.actions.indexOf("GetVolume") > renderer.actions.indexOf("Play"))
            } finally {
                renderer.release.release()
            }
            renderer.volume = ""
            val next = renderer.play("podcast_ep_b")
            assertNull(next.volume)
            assertEquals(true, next.muted)
        }
    }

    @Test
    fun bareResumeFailureAndTimeoutReloadSameLeaseAndStopRevokesIt() = runBlocking {
        DelayedRenderer().use { renderer ->
            val controller = renderer.controller
            val device = renderer.device
            renderer.play("podcast_ep_a")
            val url = renderer.currentUrls.single()
            renderer.elapsed = "0:00:02"
            controller.pause(device)
            renderer.failPlay = true
            renderer.seekSucceeds = true
            renderer.advanceAfterPlay = 2
            renderer.actions.clear()
            controller.resume(device)
            assertEquals(listOf("GetTransportInfo", "Play", "SetAVTransportURI", "Play", "GetTransportInfo", "Seek"), renderer.actions.filterNot { it == "GetPositionInfo" })
            assertEquals(url, renderer.currentUrls.last())
            renderer.positionReports.addAll(listOf("0:00:02", "0:00:02"))
            controller.pause(device)
            renderer.transportState = "PAUSED_PLAYBACK"
            assertEquals(2_000L, controller.pollOnce(device)?.positionMs)
            renderer.actions.clear()
            renderer.seekSucceeds = true
            renderer.delayAction = "Play"
            val resume = async { controller.resume(device) }
            renderer.awaitRequest()
            try {
                val result = withTimeout(4_500) { resume.await() }
                assertEquals(2_000L, result.positionMs)
                assertEquals(listOf("GetTransportInfo", "Play", "SetAVTransportURI", "Play", "GetTransportInfo", "Seek"), renderer.actions.filterNot { it == "GetPositionInfo" })
                assertEquals(url, renderer.currentUrls.last())
                assertEquals(200, renderer.streamStatus(url))
            } finally {
                renderer.release.release()
            }
            controller.pause(device)
            renderer.play("podcast_ep_b")
            assertEquals(404, renderer.streamStatus(url))
            val replacement = renderer.currentUrls.last()
            controller.pause(device)
            controller.stop(device)
            assertEquals(404, renderer.streamStatus(replacement))
        }
    }

    @Test
    fun rejectedInitialAndRecoverySeekKeepPlayingWithoutInventingPosition() = runBlocking {
        DelayedRenderer().use { renderer ->
            val controller = renderer.controller
            val device = renderer.device
            val started = renderer.play("podcast_ep_a", positionMs = 8_000L)
            assertEquals("playing", started.state)
            assertEquals("dlna_initial_seek_failed", started.error)
            assertEquals(0L, started.positionMs)
            val url = renderer.currentUrls.single()
            controller.pause(device)
            renderer.transportState = "STOPPED"
            assertEquals(2_000L, controller.pollOnce(device)?.positionMs)
            val resumed = controller.resume(device)
            assertEquals("playing", resumed.state)
            assertEquals("dlna_initial_seek_failed", resumed.error)
            assertEquals(0L, resumed.positionMs)
            assertEquals(200, renderer.streamStatus(url))
        }
    }

    @Test
    fun pauseSamplesBeforeLossAndQuickResumeWaitsForPlayingBeforeSeeking() = runBlocking {
        DelayedRenderer().use { renderer ->
            val controller = renderer.controller
            val device = renderer.device
            renderer.play("podcast_ep_one")
            renderer.actions.clear()
            renderer.elapsed = "0:00:18"
            assertEquals(18_000L, controller.pause(device).positionMs)
            assertEquals(listOf("GetPositionInfo", "Pause"), renderer.actions.toList())
            renderer.elapsed = "0:00:00"
            renderer.transportState = "STOPPED"
            renderer.seekSucceeds = true
            renderer.actions.clear()
            renderer.advanceAfterPlay = 1
            val restored = controller.resume(device)
            assertEquals(18_000L, restored.positionMs)
            assertNull(restored.error)
            assertEquals(
                listOf("GetTransportInfo", "Play", "GetTransportInfo", "GetPositionInfo", "Seek", "GetPositionInfo"),
                renderer.actions.take(6),
            )
            assertEquals("0:00:18", renderer.seekTargets.single())
            assertEquals(renderer.currentUrls.first(), renderer.currentUrls.last())
            renderer.positionReports.add("0:00:18")
            controller.pause(device)
            renderer.elapsed = "0:00:00"
            for (state in listOf("PAUSED_PLAYBACK", "TRANSITIONING", "STOPPED", "NO_MEDIA_PRESENT")) {
                renderer.transportState = state
                val paused = checkNotNull(controller.pollOnce(device))
                assertEquals("paused", paused.state)
                assertEquals(18_000L, paused.positionMs)
            }
            renderer.actions.clear()
            renderer.transitions = 2
            assertNull(controller.resume(device).error)
            assertEquals(
                listOf("SetAVTransportURI", "Seek", "Play", "GetTransportInfo", "GetTransportInfo", "GetTransportInfo", "GetPositionInfo"),
                renderer.actions.take(7),
            )
            renderer.positionReports.add("0:00:00")
            renderer.transportState = "TRANSITIONING"
            renderer.elapsed = "0:00:00"
            val buffering = checkNotNull(controller.pollOnce(device))
            assertEquals("buffering", buffering.state)
            assertEquals(18_000L, buffering.positionMs)
        }
    }

    @Test
    fun bareResumeRepairsOnlyConfirmedResetAndRetriesIgnoredSeekOnce() = runBlocking {
        DelayedRenderer().use { renderer ->
            val controller = renderer.controller
            val device = renderer.device
            renderer.play("podcast_ep_one")
            renderer.elapsed = "0:00:13"
            renderer.advanceAfterPlay = 2
            controller.pause(device)
            renderer.transportState = "PAUSED_PLAYBACK"
            assertNull(controller.resume(device).error)
            assertTrue(renderer.seekTargets.isEmpty())
            renderer.positionReports.add("0:00:13")
            renderer.advanceAfterPlay = 3
            controller.pause(device)
            renderer.elapsed = "0:00:02"
            renderer.seekSucceeds = true
            renderer.ignoredSeeks = 1
            val restored = controller.resume(device)
            assertNull(restored.error)
            assertEquals(13_000L, restored.positionMs)
            assertEquals(listOf("0:00:13", "0:00:13"), renderer.seekTargets.toList())
            assertEquals(1, renderer.currentUrls.size)
        }
    }

    @Test
    fun initialSeekWaitsForPlayingRetriesRejectionAndReportsPersistentlyIgnoredSeek() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.transitions = 2
            renderer.rejectedSeeks = 1
            val recovered = renderer.play("podcast_ep_one", positionMs = 13_000L)
            assertNull(recovered.error)
            assertEquals(13_000L, recovered.positionMs)
            assertEquals(
                listOf("SetAVTransportURI", "Seek", "Play", "GetTransportInfo", "GetTransportInfo",
                    "GetTransportInfo", "Seek", "GetPositionInfo", "GetPositionInfo", "GetPositionInfo", "GetPositionInfo"),
                renderer.actions.toList(),
            )
            renderer.elapsed = "0:00:00"
            renderer.ignoredSeeks = 2
            val failed = renderer.play("podcast_ep_two", positionMs = 8_000L)
            assertEquals("playing", failed.state)
            assertEquals("dlna_initial_seek_failed", failed.error)
            assertEquals(0L, failed.positionMs)
            assertEquals(listOf("0:00:08", "0:00:08"), renderer.seekTargets.takeLast(2))
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.last()))
        }
    }

    @Test
    fun podcastSeekWaitsForDelayedPositionWithoutSendingAnotherSeek() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.positionReports.addAll(listOf("0:00:00", "0:00:01", "0:00:02", "0:00:14"))
            val started = renderer.play("podcast_ep_one", positionMs = 13_450L)
            assertNull(started.error)
            assertEquals(13_450L, started.positionMs)
            assertEquals("0:00:13", renderer.seekTargets.single())
            assertTrue(renderer.positionReports.isEmpty())
            assertEquals(300L + 750L, renderer.clockMs)
        }
    }

    @Test
    fun podcastSeekDoesNotMistakePlaybackFromZeroForTheBookmark() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.ignoredSeeks = 2
            renderer.positionReports.addAll(listOf("0:00:02", "0:00:03"))
            renderer.elapsed = "0:00:04"
            val started = renderer.play("podcast_ep_one", positionMs = 13_450L)
            assertEquals("playing", started.state)
            assertEquals("dlna_initial_seek_failed", started.error)
            assertEquals(0L, started.positionMs)
            assertEquals(listOf("0:00:13", "0:00:13"), renderer.seekTargets.toList())
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.single()))
            assertEquals(5_000L, renderer.controller.pollOnce(renderer.device)?.positionMs)
        }
    }

    @Test
    fun podcastSeekDoesNotRetryWhenPositionReportingIsUnsupported() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.positionReports.addAll(listOf("NOT_IMPLEMENTED", "NOT_IMPLEMENTED"))
            val started = renderer.play("podcast_ep_one", positionMs = 13_450L)
            assertNull(started.error)
            assertEquals(13_450L, started.positionMs)
            assertEquals("0:00:13", renderer.seekTargets.single())
            assertEquals(2, renderer.actions.count { it == "GetPositionInfo" })
        }
    }

    @Test
    fun podcastPositionProbeCannotExtendTheCommandBudget() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.delayAction = "GetPositionInfo"
            val loading = async { renderer.play("podcast_ep_one", positionMs = 13_450L) }
            renderer.awaitRequest()
            renderer.clockMs = 9_001L
            renderer.release.release()
            val started = loading.await()
            assertEquals("playing", started.state)
            assertEquals("dlna_initial_seek_timeout", started.error)
            assertEquals(0L, started.positionMs)
            assertEquals("0:00:13", renderer.seekTargets.single())
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.single()))
        }
    }

    @Test
    fun inconclusiveReadinessStillSeeksWithinCommandBudget() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.transportProbe = "TRANSITIONING"
            val slow = renderer.play("slow", positionMs = 8_000L)
            assertNull(slow.error)
            assertEquals(8_000L, slow.positionMs)
            assertEquals(2_650L + 1_500L, renderer.clockMs)
            renderer.transportProbe = "UNKNOWN"
            val unknown = renderer.play("unknown", positionMs = 9_000L)
            assertNull(unknown.error)
            assertEquals(2_800L + 3_000L, renderer.clockMs)
            assertEquals(listOf("0:00:08", "0:00:09"), renderer.seekTargets.toList())
        }
    }

    @Test
    fun ignoredSeekAfterSlowStartGetsItsOwnReadinessWindow() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.positionReports.add("0:00:02")
            renderer.transitions = 16 // PLAYING at 2,400ms, verification after the first window.
            renderer.ignoredSeeks = 1
            val result = renderer.play("slow", positionMs = 13_000L)
            assertNull(result.error)
            assertEquals(13_000L, result.positionMs)
            assertEquals(listOf("0:00:13", "0:00:13"), renderer.seekTargets.toList())
            assertEquals(18, renderer.actions.count { it == "GetTransportInfo" })
            assertEquals(2_850L + 1_500L, renderer.clockMs)
        }
    }

    @Test
    fun interruptedFirstAttemptRetriesWhileTheCommandHasTimeLeft() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.ignoredSeeks = 1
            renderer.interruptNextWait = true
            val result = renderer.play("music", positionMs = 12_000L)
            assertNull(result.error)
            assertEquals(12_000L, result.positionMs)
            assertEquals(listOf("0:00:12", "0:00:12"), renderer.seekTargets.toList())
        }
    }

    @Test
    fun bareResumeWithUnknownTransportOnlySeeksOnConfirmedReset() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            renderer.play("music")
            renderer.elapsed = "0:00:21"
            renderer.controller.pause(renderer.device)
            renderer.transportProbe = "UNKNOWN"
            renderer.elapsed = "NOT_IMPLEMENTED"
            val unknown = renderer.controller.resume(renderer.device)
            assertNull(unknown.error)
            assertEquals(21_000L, unknown.positionMs)
            assertTrue(renderer.seekTargets.isEmpty())
            renderer.controller.pause(renderer.device)
            renderer.elapsed = "0:00:00"
            assertNull(renderer.controller.resume(renderer.device).error)
            assertEquals("0:00:21", renderer.seekTargets.single())
        }
    }

    @Test
    fun stopSupersedesReadinessPollBeforeSeek() = runBlocking(Dispatchers.IO) {
        DelayedRenderer().use { renderer ->
            renderer.delayAction = "GetTransportInfo"
            val loading = async { runCatching { renderer.play("first", positionMs = 8_000L) }.exceptionOrNull() }
            renderer.awaitRequest()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { renderer.controller.stop(renderer.device) }
            renderer.release.release()
            assertEquals("DLNA playback superseded", loading.await()?.message)
            assertEquals("stopped", stopping.await().state)
            assertTrue(renderer.seekTargets.isEmpty())
            assertEquals(404, renderer.streamStatus(renderer.currentUrls.single()))
        }
    }

    @Test
    fun delayedPlayingPollCannotReviveStoppedSession() = delayedPollAfterStop("PLAYING")

    @Test
    fun delayedStoppedPollCannotAdvanceStoppedSession() = delayedPollAfterStop("STOPPED")

    private fun delayedPollAfterStop(transportState: String) = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.play("first", "next")
            renderer.transportState = transportState
            renderer.delayAction = "GetTransportInfo"
            val delayed = async { renderer.controller.pollOnce(renderer.device) }
            try {
                renderer.awaitRequest()
                assertEquals("stopped", renderer.controller.stop(renderer.device).state)
            } finally {
                renderer.release.release()
            }
            assertNull(withTimeout(5_000) { delayed.await() })
            assertNull(renderer.controller.pollOnce(renderer.device))
            assertEquals(1, renderer.actions.count { it == "GetTransportInfo" })
            assertEquals(1, renderer.actions.count { it == "SetAVTransportURI" })
            assertEquals(1, renderer.actions.count { it == "Play" })
        }
    }

    @Test
    fun failedSeekDuringStopCannotDiscardStoppedSession() = runBlocking(Dispatchers.IO) {
        DelayedRenderer().use { renderer ->
            renderer.play("first", "next")
            renderer.delayAction = "Stop"
            val stop = async { renderer.controller.stop(renderer.device) }
            renderer.awaitRequest()
            // Already on IO, so the second command runs up to its first suspension before we unblock SOAP.
            val seek = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { renderer.controller.seek(renderer.device, 8_000L) }.exceptionOrNull()
            }
            assertFalse(seek.isCompleted)
            assertFalse("Seek" in renderer.actions)
            renderer.release.release()
            val stopped = stop.await()
            assertEquals("stopped", stopped.state)
            assertNull(stopped.trackId)
            assertNull(stopped.queueIndex)
            assertTrue(seek.await() is DlnaSoapFaultException)
            assertNull(renderer.controller.pollOnce(renderer.device))
            assertEquals(1, renderer.actions.count { it == "Play" })
            assertEquals(404, renderer.streamStatus(renderer.currentUrls.single()))
            assertEquals(404, renderer.streamStatus(renderer.nextUrls.single()))
        }
    }

    @Test
    fun previousWaitsForAutoAdvanceBeforeCheckingQueueBounds() = runBlocking(Dispatchers.IO) {
        DelayedRenderer().use { renderer ->
            val controller = renderer.controller
            val device = renderer.device
            renderer.play("first", "second")
            renderer.transportState = "STOPPED"
            renderer.delayAction = "Play"
            val advance = async { controller.pollOnce(device) }
            renderer.awaitRequest()
            val previous = async(start = CoroutineStart.UNDISPATCHED) { controller.previous(device) }
            assertFalse(previous.isCompleted)
            renderer.release.release()
            assertEquals(1, advance.await()?.queueIndex)
            val returned = previous.await()
            assertEquals(0, returned.queueIndex)
            assertEquals("first", returned.trackId)
            assertEquals("playing", returned.state)

            renderer.transportState = "PLAYING"
            assertEquals("Already at start of queue", runCatching { controller.previous(device) }.exceptionOrNull()?.message)
            assertEquals(0, controller.pollOnce(device)?.queueIndex)
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.last()))
            assertEquals(1, controller.next(device).queueIndex)
            assertEquals("Already at end of queue", runCatching { controller.next(device) }.exceptionOrNull()?.message)
            assertEquals(1, controller.pollOnce(device)?.queueIndex)
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.last()))
        }
    }

    @Test
    fun replacementQueueSupersedesAutoAdvanceBeforePreload() = runBlocking(Dispatchers.IO) {
        DelayedRenderer().use { renderer ->
            renderer.play("first", "second", "obsolete")
            renderer.transportState = "STOPPED"
            renderer.delayAction = "Play"
            val advance = async { renderer.controller.pollOnce(renderer.device) }
            renderer.awaitRequest()
            val replacement = async(start = CoroutineStart.UNDISPATCHED) { renderer.play("new", "new-next") }
            assertFalse(replacement.isCompleted)
            renderer.release.release()
            assertNull(advance.await())
            assertEquals("new", replacement.await().trackId)
            assertEquals(2, renderer.nextUrls.size)
            assertEquals(listOf("first", "second", "second", "new", "new-next"), renderer.staged)
            assertEquals(404, renderer.streamStatus(renderer.currentUrls[1]))
            assertEquals(200, renderer.streamStatus(renderer.currentUrls.last()))
            assertEquals(200, renderer.streamStatus(renderer.nextUrls.last()))
            renderer.transportState = "PLAYING"
            assertEquals("new", renderer.controller.pollOnce(renderer.device)?.trackId)
            renderer.trackUri = renderer.nextUrls.last()
            assertEquals("new-next", renderer.controller.pollOnce(renderer.device)?.trackId)
        }
    }

    @Test fun podcastStopsOnWrapOrTrailingStopWithoutPreloadOrAutoAdvance() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            for (state in listOf("PLAYING", "STOPPED", "NO_MEDIA_PRESENT")) {
                renderer.play("podcast_ep_one", "podcast_ep_two", positionMs = 27_000L)
                renderer.transportState = state
                renderer.elapsed = "0:00:00"
                val end = checkNotNull(renderer.controller.pollOnce(renderer.device))
                assertEquals("stopped", end.state)
                assertEquals("ended", end.stopReason)
                assertEquals("podcast_ep_one", end.trackId)
                assertEquals(30_000L, end.positionMs)
                assertNull(end.queueIndex)
                assertTrue(renderer.nextUrls.isEmpty())
                assertFalse(renderer.staged.contains("podcast_ep_two"))
            }
            renderer.play("podcast_ep_one", "podcast_ep_two", positionMs = 11_000L)
            renderer.transportState = "STOPPED"
            val stopped = checkNotNull(renderer.controller.pollOnce(renderer.device))
            assertNull(stopped.stopReason)
            assertEquals(12_000L, stopped.positionMs)
        }
    }

    @Test fun musicBeforePodcastStopsAtBoundaryWithoutPreloadOrAutoAdvance() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            for (state in listOf("PLAYING", "STOPPED", "NO_MEDIA_PRESENT")) {
                renderer.play("music_m", "podcast_ep_two", positionMs = 27_000L)
                renderer.transportState = state
                renderer.elapsed = "0:00:00"
                val end = checkNotNull(renderer.controller.pollOnce(renderer.device))
                assertEquals("stopped", end.state)
                assertEquals("ended", end.stopReason)
                assertEquals("music_m", end.trackId)
                assertEquals(30_000L, end.positionMs)
                assertNull(end.queueIndex)
                assertTrue(renderer.nextUrls.isEmpty())
                assertFalse(renderer.staged.contains("podcast_ep_two"))
            }
            renderer.play("music_m", "podcast_ep_two", positionMs = 11_000L)
            renderer.transportState = "STOPPED"
            val stopped = checkNotNull(renderer.controller.pollOnce(renderer.device))
            assertNull(stopped.stopReason)
        }
    }

    private val middleChapter = Track("book_ch_test_id_3", "Middle", listOf("Author"), "Book", 30_000L,
        bookClip = BookCastClip("test_id", 2, 90_000L, 120_000L))

    @Test
    fun firstCastRetriesAFrozenClockForMusicPodcastAndBook() = runBlocking {
        for (track in listOf(
            Track("song", "Song", emptyList(), null, 30_000L),
            Track("podcast_ep_one", "Episode", emptyList(), null, 30_000L),
            middleChapter,
        )) {
            DelayedRenderer().use { speaker ->
                speaker.seekSucceeds = true
                speaker.advanceAfterPlay = 2
                val started = speaker.playTracks(listOf(track), 5_000L)
                assertNull(started.error)
                assertEquals("playing", started.state)
                assertEquals(5_000L, started.positionMs)
                assertEquals(listOf("Play", "Pause", "Play"), speaker.actions.filter { it == "Play" || it == "Pause" })
                assertEquals(1, speaker.currentUrls.size)
            }
        }
    }

    @Test
    fun failedFirstCastRetainsPositionAndDoesNotPreloadOrAdvance() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.advanceAfterPlay = 0
            speaker.seekSucceeds = true
            val failed = speaker.play("song", "next", positionMs = 9_000L)
            assertEquals("stopped", failed.state)
            assertEquals("dlna_music_start_stalled", failed.error)
            assertEquals(9_000L, failed.positionMs)
            assertNull(failed.stopReason)
            assertEquals(2, speaker.actions.count { it == "Play" })
            assertEquals("Stop", speaker.actions.last())
            assertTrue(speaker.nextUrls.isEmpty())
            assertEquals(404, speaker.streamStatus(speaker.currentUrls.single()))
        }
    }

    @Test
    fun podcastResumeRestartsFrozenSpeakerWithoutReloadingOrLosingBookmark() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.play("podcast_ep_one")
            speaker.elapsed = "0:00:13"
            speaker.controller.pause(speaker.device)
            speaker.transportState = "STOPPED"
            speaker.actions.clear()
            speaker.advanceAfterPlay = 2
            val result = speaker.controller.resume(speaker.device)
            assertNull(result.error)
            assertEquals("playing", result.state)
            assertEquals(13_000L, result.positionMs)
            assertEquals(listOf("Play", "Pause", "Play"), speaker.actions.filterNot { it.startsWith("Get") })
            assertEquals(1, speaker.currentUrls.size)
            assertTrue(speaker.controller.pollOnce(speaker.device)!!.positionMs > 13_000L)
        }
    }

    @Test
    fun podcastResumeAtNewBookmarkAlsoChecksForProgress() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.play("podcast_ep_one", positionMs = 5_000L)
            speaker.controller.pause(speaker.device)
            speaker.actions.clear()
            speaker.advanceAfterPlay = 2
            val result = speaker.play("podcast_ep_one", positionMs = 13_000L)
            assertNull(result.error)
            assertEquals(13_000L, result.positionMs)
            assertEquals(2, speaker.actions.count { it == "Play" })
            assertEquals(1, speaker.actions.count { it == "SetAVTransportURI" })
            assertTrue(speaker.controller.pollOnce(speaker.device)!!.positionMs > 13_000L)
        }
    }

    @Test
    fun podcastResumeDoesNotRestartWithoutTimeFeedbackOrAtTheEnd() = runBlocking {
        for (time in listOf("NOT_IMPLEMENTED", "0:00:30")) {
            DelayedRenderer().use { speaker ->
                speaker.play("podcast_ep_one")
                speaker.elapsed = "0:00:29"
                speaker.controller.pause(speaker.device)
                speaker.elapsed = time
                speaker.actions.clear()
                val result = speaker.controller.resume(speaker.device)
                assertNull(result.error)
                assertEquals(29_000L, result.positionMs)
                assertEquals(listOf("Play"), speaker.actions.filterNot { it.startsWith("Get") })
            }
        }
    }

    @Test
    fun selectingAnotherEpisodeWhilePausedDoesNotRetryItsInitialPlay() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.play("podcast_ep_one")
            speaker.controller.pause(speaker.device)
            speaker.actions.clear()
            val result = speaker.play("podcast_ep_two")
            assertNull(result.error)
            assertEquals("podcast_ep_two", result.trackId)
            assertEquals(listOf("SetAVTransportURI", "Play"), speaker.actions.filterNot { it.startsWith("Get") })
        }
    }

    @Test
    fun podcastResumeStopsFutileRetriesWithoutEndingEpisode() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.play("podcast_ep_one", "podcast_ep_two")
            speaker.elapsed = "0:00:13"
            speaker.controller.pause(speaker.device)
            speaker.advanceAfterPlay = 0
            speaker.actions.clear()
            val result = speaker.controller.resume(speaker.device)
            assertEquals("stopped", result.state)
            assertEquals("dlna_podcast_resume_stalled", result.error)
            assertEquals("podcast_ep_one", result.trackId)
            assertEquals(13_000L, result.positionMs)
            assertNull(result.stopReason)
            assertEquals(2, speaker.actions.count { it == "Play" })
            assertEquals("Stop", speaker.actions.last())
            assertNull(speaker.controller.pollOnce(speaker.device))
            assertEquals(404, speaker.streamStatus(speaker.currentUrls.single()))
            assertTrue(speaker.clockMs < 9_000L)
        }
    }

    @Test
    fun bookResumeRestartsFrozenSpeakerOnlyOnceAndKeepsChapterPosition() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:53"
            speaker.controller.pause(speaker.device)
            speaker.transportState = "STOPPED"
            speaker.actions.clear()
            // First Play reports PLAYING but remains stuck. A second pause/play frees it.
            speaker.advanceAfterPlay = 2
            val result = speaker.controller.resume(speaker.device)
            assertNull(result.error)
            assertEquals("playing", result.state)
            assertEquals(23_000L, result.positionMs)
            assertEquals(listOf("Play", "Pause", "Play"), speaker.actions.filter { it == "Play" || it == "Pause" })
            assertEquals(1, speaker.currentUrls.size)
            assertTrue(speaker.controller.pollOnce(speaker.device)!!.positionMs > 23_000L)
        }
    }

    @Test
    fun bookResumeDoesNotRestartWhenTimeReportingIsUnavailable() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:35"
            speaker.controller.pause(speaker.device)
            speaker.elapsed = "NOT_IMPLEMENTED"
            speaker.actions.clear()
            val result = speaker.controller.resume(speaker.device)
            assertNull(result.error)
            assertEquals(5_000L, result.positionMs)
            assertEquals(listOf("Play"), speaker.actions.filterNot { it.startsWith("Get") })
        }
    }

    @Test
    fun bookResumeStopsAtBookmarkIfSecondPlayAlsoFreezes() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:35"
            speaker.controller.pause(speaker.device)
            speaker.advanceAfterPlay = 0
            speaker.actions.clear()
            val result = speaker.controller.resume(speaker.device)
            assertEquals("stopped", result.state)
            assertEquals(5_000L, result.positionMs)
            assertEquals("dlna_book_resume_stalled", result.error)
            assertNull(result.stopReason)
            assertEquals(2, speaker.actions.count { it == "Play" })
            assertEquals("Stop", speaker.actions.last())
            assertNull(speaker.controller.pollOnce(speaker.device))
            assertTrue(speaker.clockMs < 9_000L)
        }
    }

    @Test
    fun bookPausedAsStoppedKeepsTheOriginalStreamWhenPlayResumesInPlace() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:53"
            assertEquals(23_000L, speaker.controller.pause(speaker.device).positionMs)
            speaker.transportState = "STOPPED"
            speaker.elapsed = "0:00:00"
            assertEquals(23_000L, speaker.controller.pollOnce(speaker.device)?.positionMs)
            speaker.elapsed = "0:01:54"
            speaker.advanceAfterPlay = 1
            speaker.actions.clear()
            val restored = speaker.controller.resume(speaker.device)
            assertNull(restored.error)
            assertEquals(23_000L, restored.positionMs)
            assertEquals(listOf("Play"), speaker.actions.filterNot { it.startsWith("Get") })
            assertEquals(1, speaker.currentUrls.size)
        }
    }

    @Test
    fun bookResumeRepairsWrongFilePositionAndWaitsForDelayedSeek() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:53"
            speaker.controller.pause(speaker.device)
            speaker.transportState = "PAUSED_PLAYBACK"
            speaker.seekTargets.clear()
            speaker.advanceAfterPlay = 2
            speaker.positionReports.addAll(listOf("0:00:04", "0:00:00", "0:00:01", "0:00:04", "0:01:54"))
            val restored = speaker.controller.resume(speaker.device)
            assertNull(restored.error)
            assertEquals(23_000L, restored.positionMs)
            assertEquals(listOf("0:01:53"), speaker.seekTargets.toList())
            assertTrue(speaker.positionReports.isEmpty())
        }
    }

    @Test
    fun bookFailedResumeStopsWrongAudioAndRetainsChapterOffsetForRetry() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.playTracks(listOf(middleChapter), 5_000L)
            speaker.elapsed = "0:01:53"
            speaker.controller.pause(speaker.device)
            speaker.transportState = "STOPPED"
            speaker.ignoredSeeks = 2
            speaker.elapsed = "0:00:04"
            val result = speaker.controller.resume(speaker.device)
            assertEquals("dlna_book_seek_failed", result.error)
            assertEquals("stopped", result.state)
            assertNull(result.stopReason)
            assertEquals(23_000L, result.positionMs)
            assertEquals("Stop", speaker.actions.last())
            assertNull(speaker.controller.pollOnce(speaker.device))
            assertEquals(404, speaker.streamStatus(speaker.currentUrls.last()))
            val retry = speaker.playTracks(listOf(middleChapter), result.positionMs)
            assertNull(retry.error)
            assertEquals("0:01:53", speaker.seekTargets.last())
        }
    }

    @Test
    fun bookRejectedInitialSeekDoesNotPublishZeroOrAdvanceTheChapter() = runBlocking {
        DelayedRenderer().use { speaker ->
            val started = speaker.playTracks(listOf(middleChapter), 17_000L)
            assertEquals("dlna_book_seek_failed", started.error)
            assertEquals("stopped", started.state)
            assertNull(started.stopReason)
            assertEquals(middleChapter.id, started.trackId)
            assertEquals(17_000L, started.positionMs)
            assertEquals("Stop", speaker.actions.last())
            assertNull(speaker.controller.pollOnce(speaker.device))
        }
    }

    @Test
    fun podcastRetriesIgnoredPreSeekAfterPlay() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            speaker.ignoredSeeks = 1
            val started = speaker.play("podcast_ep_one", positionMs = 48_000L, durationMs = 60_000L)
            assertNull(started.error)
            assertEquals(listOf("0:00:48", "0:00:48"), speaker.seekTargets.toList())
            assertTrue(speaker.actions.indexOf("Play") in 1 until speaker.actions.lastIndexOf("Seek"))
            assertTrue("Correct the ignored pre-seek promptly", speaker.lastSeekAtMs in 1L until 800L)
        }
    }

    @Test
    fun podcastCanStartAtTheBookmarkBeforePlay() = runBlocking {
        DelayedRenderer().use { speaker ->
            speaker.seekSucceeds = true
            val started = speaker.play("podcast_ep_one", positionMs = 48_000L, durationMs = 60_000L)
            assertNull(started.error)
            assertEquals(listOf("SetAVTransportURI", "Seek", "Play", "GetTransportInfo", "GetPositionInfo", "GetPositionInfo", "GetPositionInfo", "GetPositionInfo"), speaker.actions.toList())
            assertEquals("0:00:48", speaker.seekTargets.single())
        }
    }
    @Test
    fun bookSeeksInFileButReportsOnlyTheChapterAndStopsBeforeFollowingAudio() = runBlocking {
        DelayedRenderer().use { renderer ->
            val chapter = middleChapter
            val music = Track("music", "Music", listOf("Artist"), null, 180_000)
            renderer.seekSucceeds = true
            val controller = renderer.controller
            val device = renderer.device
            val start = renderer.playTracks(listOf(chapter, music), positionMs = 5_000L)
            assertEquals("0:01:35", renderer.seekTargets.single())
            assertEquals(5_000L, start.positionMs)
            assertEquals(30_000L, start.durationMs)
            assertEquals(20_000L, controller.seek(device, 20_000L).positionMs)
            assertEquals("0:01:50", renderer.seekTargets.last())
            renderer.elapsed = "0:01:53"
            assertEquals(23_000L, controller.pause(device).positionMs)
            renderer.transportState = "NO_MEDIA_PRESENT"
            renderer.elapsed = "0:00:00"
            renderer.advanceAfterPlay = 2
            assertEquals(23_000L, controller.resume(device).positionMs)
            assertEquals("0:01:53", renderer.seekTargets.last())
            renderer.positionReports.addAll(listOf("0:01:59.499", "0:01:59.500"))
            assertEquals(29_499L, controller.pollOnce(device)?.positionMs)
            val ended = checkNotNull(controller.pollOnce(device))
            assertEquals("Stop", renderer.actions.last())
            assertEquals("ended", ended.stopReason)
            assertEquals("stopped", ended.state)
            assertEquals(chapter.id, ended.trackId)
            assertEquals(30_000L, ended.positionMs)
            assertNull(ended.queueIndex)
            assertNull(controller.pollOnce(device))
            assertEquals(404, renderer.streamStatus(renderer.currentUrls.last()))
            assertEquals(listOf(chapter.id), renderer.staged.toList())
            renderer.advanceAfterPlay = null
            renderer.playTracks(listOf(music, chapter), positionMs = 178_000L)
            renderer.transportState = "STOPPED"
            renderer.elapsed = "0:00:00"
            assertEquals("ended", controller.pollOnce(device)?.stopReason)
            assertTrue(renderer.nextUrls.isEmpty())
            assertEquals(listOf(chapter.id, music.id), renderer.staged.toList())
        }
    }

    @Test fun directDlnaBackwardSeekResetsHighWatermarkAndPreventsFalseEnded() = runBlocking {
        DelayedRenderer().use { renderer ->
            renderer.seekSucceeds = true
            for (stopState in listOf("STOPPED", "NO_MEDIA_PRESENT")) {
                renderer.elapsed = "0:29:57"
                renderer.transportState = "PLAYING"
                renderer.play("podcast_ep_long", durationMs = 1_800_000L)
                val nearEnd = checkNotNull(renderer.controller.pollOnce(renderer.device))
                assertEquals(1_798_000L, nearEnd.positionMs)

                // Speaker backward seek to 600s resets maxPositionMs so a later stop does not report ended.
                renderer.elapsed = "0:10:00"
                val rewound = checkNotNull(renderer.controller.pollOnce(renderer.device))
                assertEquals("playing", rewound.state)
                assertEquals(600_000L, rewound.positionMs)

                renderer.transportState = stopState
                renderer.elapsed = "0:00:00"
                val stopped = checkNotNull(renderer.controller.pollOnce(renderer.device))
                assertEquals("stopped", stopped.state)
                assertNull(stopped.stopReason)
                assertEquals(600_000L, stopped.positionMs)
            }

            // Without a backward seek, STOPPED from 1798s/1800s still triggers natural end.
            renderer.elapsed = "0:29:57"
            renderer.transportState = "PLAYING"
            renderer.play("podcast_ep_long", durationMs = 1_800_000L)
            assertEquals(1_798_000L, renderer.controller.pollOnce(renderer.device)?.positionMs)
            renderer.transportState = "STOPPED"
            renderer.elapsed = "0:00:00"
            val ended = checkNotNull(renderer.controller.pollOnce(renderer.device))
            assertEquals("stopped", ended.state)
            assertEquals("ended", ended.stopReason)
            assertEquals(1_800_000L, ended.positionMs)
        }
    }

    @Test
    fun nextAndPreviousRequireExplicitPlayOnBothSidesOfClientManagedItems() = runBlocking {
        DelayedRenderer().use { renderer ->
            val music = Track("music", "Music", emptyList(), null, 30_000L)
            for (id in listOf("podcast_ep_one", "book_ch_single_file_0")) {
                val managed = music.copy(id = id)
                assertNull(managed.bookClip)
                for (tracks in listOf(listOf(music, managed), listOf(managed, music))) {
                    renderer.playTracks(tracks, 0L)
                    val next = runCatching { renderer.controller.next(renderer.device) }.exceptionOrNull()
                    assertEquals("Audiobooks and podcasts require explicit play_queue", next?.message)
                    renderer.playTracks(tracks, 0L, startIndex = 1)
                    val previous = runCatching { renderer.controller.previous(renderer.device) }.exceptionOrNull()
                    assertEquals("Audiobooks and podcasts require explicit play_queue", previous?.message)
                }
            }
            assertTrue(renderer.nextUrls.isEmpty())
            assertEquals(8, renderer.currentUrls.size)
        }
    }

    private class DelayedRenderer : Dispatcher(), AutoCloseable {
        private val server = MockWebServer().also { it.dispatcher = this }
        private val client = createDirectDlnaHttpClient()
        private val proxy = LocalMediaProxy()
        private val file = File.createTempFile("wildstring-poll", ".mp3")
        private val started = Channel<Unit>(1)
        val release = Semaphore(0)
        val actions = CopyOnWriteArrayList<String>()
        val currentUrls = CopyOnWriteArrayList<String>()
        val nextUrls = CopyOnWriteArrayList<String>()
        val staged = CopyOnWriteArrayList<String>()
        @Volatile var delayAction: String? = null
        @Volatile var elapsed = "0:00:02"
            set(value) {
                field = value
                playingSinceMs = null
            }
        @Volatile var transportState = "STOPPED"
        @Volatile var trackUri = ""
        @Volatile var clockMs = 0L
        var interruptNextWait = false
        val controller = DirectDlnaController(
            UpnpSoapClient(client), proxy, nowMs = { clockMs },
            waitMs = {
                clockMs += it
                if (interruptNextWait) {
                    interruptNextWait = false
                    throw java.io.InterruptedIOException()
                }
            },
        ) { "127.0.0.1" }
        @Volatile var advanceAfterPlay: Int? = null
        @Volatile private var playingSinceMs: Long? = null
        @Volatile var failPlay = false
        @Volatile var seekSucceeds = false
        @Volatile var transitions = 0
        @Volatile var transportProbe: String? = null
        @Volatile var rejectedSeeks = 0
        @Volatile var ignoredSeeks = 0
        val positionReports = ConcurrentLinkedQueue<String>()
        @Volatile var lastSeekAtMs = 0L
        val seekTargets = CopyOnWriteArrayList<String>()
        @Volatile var volume = "42"
        @Volatile var renderingBarrier: java.util.concurrent.CountDownLatch? = null
        var device = DlnaDevice(
            udn = "uuid:poll",
            normalizedId = "dlna:poll",
            friendlyName = "Delayed renderer",
            manufacturer = "",
            modelName = "",
            modelDescription = "",
            location = server.url("/desc.xml").toString(),
            host = "127.0.0.1",
            port = server.port,
            avTransportControlUrl = server.url("/control").toString(),
            renderingControlUrl = null,
            connectionManagerUrl = null,
        )

        suspend fun play(vararg ids: String, positionMs: Long = 0L, durationMs: Long = 30_000L) =
            playTracks(ids.map { Track(it, it, emptyList(), null, durationMs) }, positionMs)

        suspend fun playTracks(tracks: List<Track>, positionMs: Long, startIndex: Int = 0) = controller.playQueue(
            device, tracks, startIndex = startIndex, positionMs = positionMs,
        ) { track, _ ->
            staged.add(track.id)
            ProxySource.LocalFile(file, "audio/mpeg", dlnaFeaturesForMime("audio/mpeg"))
        }

        suspend fun awaitRequest() = withTimeout(5_000) { started.receive() }

        fun streamStatus(url: String) =
            client.newCall(Request.Builder().url(url).head().build()).execute().use { it.code }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val action = request.getHeader("SOAPACTION").orEmpty().substringAfter('#').trimEnd('"')
            actions.add(action)
            if (action == "GetVolume" || action == "GetMute") {
                renderingBarrier?.let {
                    it.countDown()
                    if (!it.await(1, TimeUnit.SECONDS)) return MockResponse().setResponseCode(500)
                }
            }
            if (action == delayAction) {
                delayAction = null
                started.trySend(Unit)
                check(release.tryAcquire(5, TimeUnit.SECONDS))
            }
            when (action) {
                "SetAVTransportURI" -> {
                    trackUri = request.body.readUtf8().substringAfter("<CurrentURI>").substringBefore("</CurrentURI>")
                    currentUrls.add(trackUri)
                }
                "SetNextAVTransportURI" -> nextUrls.add(request.body.readUtf8().substringAfter("<NextURI>").substringBefore("</NextURI>"))
                "Seek" -> {
                    val target = request.body.readUtf8().substringAfter("<Target>").substringBefore("</Target>")
                    lastSeekAtMs = clockMs
                    seekTargets.add(target)
                    if (!seekSucceeds || rejectedSeeks > 0) {
                        if (rejectedSeeks > 0) rejectedSeeks--
                        return MockResponse().setResponseCode(500)
                    }
                    if (ignoredSeeks > 0) ignoredSeeks-- else {
                        val running = playingSinceMs != null
                        elapsed = target
                        if (running) playingSinceMs = clockMs
                    }
                }
                "Pause" -> playingSinceMs = null
                "Play" -> {
                    if (failPlay) {
                        failPlay = false
                        return MockResponse().setResponseCode(500)
                    }
                    transportState = "PLAYING"
                    playingSinceMs = clockMs.takeIf { advanceAfterPlay == null || actions.count { it == "Play" } == advanceAfterPlay }
                }
            }
            val payload = when (action) {
                "GetVolume" -> "<CurrentVolume>$volume</CurrentVolume>"
                "GetMute" -> "<CurrentMute>1</CurrentMute>"
                "GetTransportInfo" -> {
                    val state = if (transitions > 0) {
                        transitions--
                        "TRANSITIONING"
                    } else transportProbe ?: transportState
                    "<CurrentTransportState>$state</CurrentTransportState>"
                }
                "GetPositionInfo" -> {
                    val time = positionReports.poll() ?: playingSinceMs?.let { since ->
                        parseUpnpDuration(elapsed)?.let { formatUpnpDuration(it + clockMs - since) }
                    } ?: elapsed
                    "<Track>1</Track><RelTime>$time</RelTime><TrackURI>$trackUri</TrackURI>"
                }
                else -> ""
            }
            return MockResponse().setBody(
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"$ST_AV_TRANSPORT\">$payload</u:${action}Response></s:Body></s:Envelope>",
            )
        }

        override fun close() {
            release.release()
            server.shutdown()
            proxy.stop()
            file.delete()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun directControllerRecognizesThePreloadedProxyUrlWhenTrackNumberStaysAtOne() = runBlocking {
        val client = createDirectDlnaHttpClient()
        val proxy = LocalMediaProxy()
        val file = File.createTempFile("wildstring-preload", ".mp3")
        try {
            MockWebServer().use { server ->
                val positionReads = java.util.concurrent.atomic.AtomicInteger()
                val nextUrl = java.util.concurrent.atomic.AtomicReference("")
                val currentUrl = java.util.concurrent.atomic.AtomicReference("")
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val action = request.getHeader("SOAPACTION").orEmpty().substringAfter('#').trimEnd('"')
                        val body = request.body.readUtf8()
                        val payload = when (action) {
                            "SetAVTransportURI" -> {
                                currentUrl.set(body.substringAfter("<CurrentURI>").substringBefore("</CurrentURI>"))
                                ""
                            }
                            "SetNextAVTransportURI" -> {
                                nextUrl.set(body.substringAfter("<NextURI>").substringBefore("</NextURI>"))
                                ""
                            }
                            "GetTransportInfo" -> "<CurrentTransportState>PLAYING</CurrentTransportState>"
                            "GetPositionInfo" -> "<Track>1</Track><RelTime>0:00:0${positionReads.incrementAndGet().coerceAtMost(2)}</RelTime><TrackURI>${currentUrl.get()}</TrackURI>"
                            else -> ""
                        }
                        return MockResponse().setBody(
                            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"$ST_AV_TRANSPORT\">$payload</u:${action}Response></s:Body></s:Envelope>",
                        )
                    }
                }
                val device = DlnaDevice(
                    udn = "uuid:preload",
                    normalizedId = "dlna:preload",
                    friendlyName = "Preloading renderer",
                    manufacturer = "",
                    modelName = "",
                    modelDescription = "",
                    location = server.url("/desc.xml").toString(),
                    host = "127.0.0.1",
                    port = server.port,
                    avTransportControlUrl = server.url("/control").toString(),
                    renderingControlUrl = null,
                    connectionManagerUrl = null,
                )
                val first = Track("current-track", "First", emptyList(), null, 30_000L)
                val next = first.copy(id = "preloaded-track", title = "Second", durationMs = 45_000L)
                val controller = DirectDlnaController(UpnpSoapClient(client), proxy) { "127.0.0.1" }
                controller.playQueue(device, listOf(first, next), startIndex = 0) { _, _ ->
                    ProxySource.LocalFile(file, "audio/mpeg", dlnaFeaturesForMime("audio/mpeg"))
                }
                assertTrue(nextUrl.get().contains("/stream/"))
                assertFalse(nextUrl.get().contains(next.id))
                assertEquals(first.id, controller.pollOnce(device)?.trackId)
                currentUrl.set(nextUrl.get())
                val advanced = checkNotNull(controller.pollOnce(device))
                assertEquals(next.id, advanced.trackId)
                assertEquals(2_000L, advanced.positionMs)
                assertEquals(45_000L, advanced.durationMs)
            }
        } finally {
            proxy.stop()
            file.delete()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun localMediaProxyRangeAndUpstreamCookieIsolation() {
        val proxy = LocalMediaProxy()
        val upstreamServer = MockWebServer()
        val upstreamSeenCookie = java.util.concurrent.atomic.AtomicReference<String?>()
        val upstreamSeenRange = java.util.concurrent.atomic.AtomicReference<String?>()

        val payload = ByteArray(100) { idx -> idx.toByte() }
        upstreamServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                upstreamSeenCookie.set(request.getHeader("Cookie"))
                upstreamSeenRange.set(request.getHeader("Range"))
                val rangeHeader = request.getHeader("Range")
                if (rangeHeader == "bytes=10-29") {
                    val slice = payload.copyOfRange(10, 30)
                    val body = okio.Buffer().write(slice)
                    val resp = MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", "audio/flac")
                        .setHeader("Content-Range", "bytes 10-29/100")
                        .setHeader("Set-Cookie", "wildstring_session=secret-upstream-cookie")
                    return if (request.method == "HEAD") resp.setHeader("Content-Length", "20") else resp.setBody(body)
                }
                val resp = MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/flac")
                    .setHeader("Set-Cookie", "wildstring_session=secret-upstream-cookie")
                return if (request.method == "HEAD") resp.setHeader("Content-Length", "100") else resp.setBody(okio.Buffer().write(payload))
            }
        }

        val upstreamClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("Cookie", "wildstring_session=secret-upstream-cookie")
                        .build(),
                )
            }
            .build()
        val speakerClient = createDirectDlnaHttpClient()

        try {
            proxy.start()
            upstreamServer.start()

            val localFile = File.createTempFile("proxy-local", ".mp3").apply {
                writeBytes(payload)
                deleteOnExit()
            }
            val fileToken = proxy.register(
                ProxySource.LocalFile(localFile, "audio/mpeg", dlnaFeaturesForMime("audio/mpeg")),
            )

            // HEAD + Range 206 on LocalFile.
            speakerClient.newCall(Request.Builder().url(proxy.streamUrl("127.0.0.1", fileToken)).head().build()).execute().use { headResp ->
                assertEquals(200, headResp.code)
                assertEquals("100", headResp.header("Content-Length"))
                assertEquals("bytes", headResp.header("Accept-Ranges"))
                assertTrue(headResp.header("contentFeatures.dlna.org").orEmpty().contains("DLNA.ORG_PN=MP3"))
            }

            speakerClient.newCall(
                Request.Builder().url(proxy.streamUrl("127.0.0.1", fileToken)).header("Range", "bytes=10-29").get().build(),
            ).execute().use { rangeResp ->
                assertEquals(206, rangeResp.code)
                assertEquals("bytes 10-29/100", rangeResp.header("Content-Range"))
                val got = rangeResp.body!!.bytes()
                assertEquals(20, got.size)
                assertEquals(10.toByte(), got[0])
                assertEquals(29.toByte(), got[19])
            }

            // UpstreamTrack must send auth Cookie upstream while stripping cookies from LAN speaker response.
            val upstreamToken = proxy.register(
                ProxySource.UpstreamTrack(
                    streamUrl = upstreamServer.url("/api/v1/tracks/t1/stream").toString(),
                    coverUrl = null,
                    mimeType = "audio/flac",
                    dlnaFeatures = dlnaFeaturesForMime("audio/flac"),
                    upstreamClient = upstreamClient,
                ),
            )
            speakerClient.newCall(
                Request.Builder().url(proxy.streamUrl("127.0.0.1", upstreamToken)).header("Range", "bytes=10-29").get().build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 10-29/100", resp.header("Content-Range"))
                assertNull(resp.header("Set-Cookie"))
                assertEquals("wildstring_session=secret-upstream-cookie", upstreamSeenCookie.get())
                assertEquals("bytes=10-29", upstreamSeenRange.get())
                val got = resp.body!!.bytes()
                assertEquals(20, got.size)
                assertEquals(10.toByte(), got[0])
            }

            // Revoked token returns 404.
            proxy.revoke(fileToken)
            speakerClient.newCall(Request.Builder().url(proxy.streamUrl("127.0.0.1", fileToken)).get().build()).execute().use { resp ->
                assertEquals(404, resp.code)
            }
        } finally {
            proxy.stop()
            upstreamServer.shutdown()
            upstreamClient.dispatcher.executorService.shutdown()
            upstreamClient.connectionPool.evictAll()
            speakerClient.dispatcher.executorService.shutdown()
            speakerClient.connectionPool.evictAll()
        }
    }

    @Test
    fun bridgeDevicesDeduplicateDirectDlnaByUdnWhenOnline() {
        val xiaoaiLocal = DlnaDevice(
            udn = "uuid:xiaoai-7972-udn",
            normalizedId = "dlna:xiaoai-7972-udn",
            friendlyName = "小爱音箱-7972",
            manufacturer = "Mi",
            modelName = "L09A",
            modelDescription = "",
            location = "http://192.168.21.138:9999/desc.xml",
            host = "192.168.21.138",
            port = 9999,
            avTransportControlUrl = "http://192.168.21.138:9999/av",
            renderingControlUrl = null,
            connectionManagerUrl = null,
        )
        val bedroomTvLocal = DlnaDevice(
            udn = "uuid:bedroom-tv-udn",
            normalizedId = "dlna:bedroom-tv-udn",
            friendlyName = "卧室电视",
            manufacturer = "Sony",
            modelName = "Bravia",
            modelDescription = "",
            location = "http://192.168.21.190:52323/desc.xml",
            host = "192.168.21.190",
            port = 52323,
            avTransportControlUrl = "http://192.168.21.190:52323/av",
            renderingControlUrl = null,
            connectionManagerUrl = null,
        )

        val bridgeNodeOnline = CastNode(id = "node-1", name = "客厅路由", online = true)
        val bridgeNodeOffline = CastNode(id = "node-1", name = "客厅路由", online = false)
        val bridgeXiaoai = CastDevice(
            targetId = "node-1:dlna:xiaoai-7972-udn",
            nodeId = "node-1",
            nodeName = "客厅路由",
            id = "dlna:xiaoai-7972-udn",
            protocol = "dlna",
            name = "小爱音箱-7972",
            host = "192.168.21.138",
            port = 9999,
            capabilities = CastCapabilities(),
        )

        // When bridge node is online, XiaoAi is hidden from directDevices (Bridge wins), TV stays.
        val dedupOnline = deduplicateDirectDevices(
            bridgeNodes = listOf(bridgeNodeOnline),
            bridgeDevices = listOf(bridgeXiaoai),
            localDevices = listOf(xiaoaiLocal, bedroomTvLocal),
        )
        assertEquals(listOf("dlna:bedroom-tv-udn"), dedupOnline.map { it.normalizedId })

        // When bridge node goes offline, XiaoAi reappears in directDevices automatically.
        val dedupOffline = deduplicateDirectDevices(
            bridgeNodes = listOf(bridgeNodeOffline),
            bridgeDevices = listOf(bridgeXiaoai),
            localDevices = listOf(xiaoaiLocal, bedroomTvLocal),
        )
        assertEquals(listOf("dlna:xiaoai-7972-udn", "dlna:bedroom-tv-udn"), dedupOffline.map { it.normalizedId })
    }
}
