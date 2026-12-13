package com.wildstring.app.cast

import java.io.IOException
import java.io.StringReader
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

internal class DlnaConnectionException(cause: IOException) : IOException(cause.message, cause)

class UpnpSoapClient(private val httpClient: OkHttpClient) {

    fun buildSoapEnvelope(serviceType: String, action: String, argsXml: String): String {
        val svc = escapeXml(serviceType)
        val act = escapeXml(action)
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
            append("<s:Body>")
            append("<u:$act xmlns:u=\"$svc\">$argsXml</u:$act>")
            append("</s:Body>")
            append("</s:Envelope>")
        }
    }

    fun parseSoapResponse(action: String, xml: String): Map<String, String> {
        val doc = DirectDlnaDiscovery.newSecureDocumentBuilderFactory()
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        val root = doc.documentElement
            ?: throw IOException("Empty SOAP XML response for $action")

        findDescendant(root, "Fault")?.let { fault ->
            val code = findDescendant(fault, "errorCode")?.textContent?.trim()
                ?: findDescendant(fault, "faultcode")?.textContent?.trim()
                ?: "500"
            val desc = findDescendant(fault, "errorDescription")?.textContent?.trim()
                ?: findDescendant(fault, "faultstring")?.textContent?.trim()
                ?: "UPnP SOAP fault"
            throw DlnaSoapFaultException(code, desc)
        }

        val expectedName = "${action}Response"
        val responseEl = findDescendant(root, expectedName)
            ?: findDescendantSuffix(root, "Response")
            ?: throw IOException("Missing SOAP $expectedName element")

        val out = LinkedHashMap<String, String>()
        val children = responseEl.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element) {
                val name = (node.localName ?: node.tagName).substringAfter(':')
                out[name] = node.textContent?.trim().orEmpty()
            }
        }
        return out
    }

    private fun call(
        controlUrl: String,
        serviceType: String,
        action: String,
        argsXml: String,
        timeoutMs: Long? = null,
    ): Map<String, String> {
        val envelope = buildSoapEnvelope(serviceType, action, argsXml)
        val request = Request.Builder()
            .url(controlUrl)
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPACTION", "\"$serviceType#$action\"")
            .post(envelope.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()

        val call = httpClient.newCall(request)
        if (timeoutMs != null) call.timeout().timeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        val response = try {
            call.execute()
        } catch (error: IOException) {
            throw DlnaConnectionException(error)
        }
        response.use { resp ->
            val rejection = if (resp.isSuccessful) null else DlnaSoapFaultException(resp.code.toString(), "HTTP ${resp.code} from $action")
            val body = try {
                resp.body.string()
            } catch (error: IOException) {
                throw rejection ?: DlnaConnectionException(error)
            }
            if (rejection == null) return parseSoapResponse(action, body)
            val fault = if (body.isBlank()) null else runCatching { parseSoapResponse(action, body) }.exceptionOrNull() as? DlnaSoapFaultException
            throw fault ?: rejection
        }
    }

    fun getProtocolInfo(controlUrl: String): String =
        call(controlUrl, ST_CONNECTION_MANAGER, "GetProtocolInfo", "")["Sink"].orEmpty()

    fun setAvTransportUri(controlUrl: String, meta: DidlMetadata, timeoutMs: Long? = null) {
        val didl = buildDidlLite(meta)
        val args = "<InstanceID>0</InstanceID>" +
            "<CurrentURI>${escapeXml(meta.streamUrl)}</CurrentURI>" +
            "<CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>"
        call(controlUrl, ST_AV_TRANSPORT, "SetAVTransportURI", args, timeoutMs)
    }

    fun setNextAvTransportUri(controlUrl: String, meta: DidlMetadata, timeoutMs: Long? = null) {
        val didl = buildDidlLite(meta)
        val args = "<InstanceID>0</InstanceID>" +
            "<NextURI>${escapeXml(meta.streamUrl)}</NextURI>" +
            "<NextURIMetaData>${escapeXml(didl)}</NextURIMetaData>"
        call(controlUrl, ST_AV_TRANSPORT, "SetNextAVTransportURI", args, timeoutMs)
    }

    fun play(controlUrl: String, timeoutMs: Long? = null) {
        call(controlUrl, ST_AV_TRANSPORT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>", timeoutMs)
    }

    fun pause(controlUrl: String, timeoutMs: Long? = null) {
        call(controlUrl, ST_AV_TRANSPORT, "Pause", "<InstanceID>0</InstanceID>", timeoutMs)
    }

    fun stop(controlUrl: String, timeoutMs: Long? = null) {
        call(controlUrl, ST_AV_TRANSPORT, "Stop", "<InstanceID>0</InstanceID>", timeoutMs)
    }

    fun seekRelTime(controlUrl: String, positionMs: Long, timeoutMs: Long? = null) {
        val target = formatUpnpDuration(positionMs)
        call(
            controlUrl,
            ST_AV_TRANSPORT,
            "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>", timeoutMs,
        )
    }

    fun getTransportInfo(controlUrl: String, timeoutMs: Long? = null): TransportInfo {
        val fields = call(controlUrl, ST_AV_TRANSPORT, "GetTransportInfo", "<InstanceID>0</InstanceID>", timeoutMs)
        return TransportInfo(
            state = TransportState.fromUpnp(fields["CurrentTransportState"]),
            status = fields["CurrentTransportStatus"].orEmpty(),
            speed = fields["CurrentSpeed"] ?: "1",
        )
    }

    fun getPositionInfo(controlUrl: String, timeoutMs: Long? = null): PositionInfo {
        val fields = call(controlUrl, ST_AV_TRANSPORT, "GetPositionInfo", "<InstanceID>0</InstanceID>", timeoutMs)
        return PositionInfo(
            track = fields["Track"]?.toIntOrNull() ?: 1,
            durationMs = parseUpnpDuration(fields["TrackDuration"]),
            relTimeMs = parseUpnpDuration(fields["RelTime"]),
            trackUri = fields["TrackURI"].orEmpty(),
        )
    }

    fun getVolume(controlUrl: String, timeoutMs: Long? = null): Int {
        val fields = call(
            controlUrl,
            ST_RENDERING_CONTROL,
            "GetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>", timeoutMs,
        )
        return fields["CurrentVolume"]?.toIntOrNull()?.takeIf { it in 0..100 }
            ?: throw IOException("Invalid CurrentVolume")
    }

    fun setVolume(controlUrl: String, volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        call(
            controlUrl,
            ST_RENDERING_CONTROL,
            "SetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>",
        )
    }

    fun getMute(controlUrl: String, timeoutMs: Long? = null): Boolean {
        val fields = call(
            controlUrl,
            ST_RENDERING_CONTROL,
            "GetMute",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>", timeoutMs,
        )
        return when (fields["CurrentMute"]?.lowercase()) {
            "1", "true", "yes" -> true
            "0", "false", "no" -> false
            else -> throw IOException("Invalid CurrentMute")
        }
    }

    fun setMute(controlUrl: String, muted: Boolean) {
        val v = if (muted) 1 else 0
        call(
            controlUrl,
            ST_RENDERING_CONTROL,
            "SetMute",
            "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>$v</DesiredMute>",
        )
    }

    private fun elementName(el: Element): String = (el.localName ?: el.tagName).substringAfter(':')

    private fun findDescendant(root: Element, tag: String): Element? {
        if (elementName(root) == tag) return root
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element) {
                findDescendant(node, tag)?.let { return it }
            }
        }
        return null
    }

    private fun findDescendantSuffix(root: Element, suffix: String): Element? {
        if (elementName(root).endsWith(suffix)) return root
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element) {
                findDescendantSuffix(node, suffix)?.let { return it }
            }
        }
        return null
    }
}
