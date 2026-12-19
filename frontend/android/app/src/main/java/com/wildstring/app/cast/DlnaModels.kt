package com.wildstring.app.cast

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.OkHttpClient

internal const val SSDP_MULTICAST_ADDR = "239.255.255.250"
internal const val SSDP_PORT = 1900
internal const val ST_MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
internal const val ST_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
internal const val ST_RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
internal const val ST_CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

data class SsdpAnnouncement(
    val location: String,
    val usn: String,
    val st: String,
    val server: String,
    val cacheControl: String?,
    val sourceIp: String,
)

data class DlnaDevice(
    val udn: String,
    val normalizedId: String,
    val friendlyName: String,
    val manufacturer: String,
    val modelName: String,
    val modelDescription: String,
    val location: String,
    val host: String,
    val port: Int,
    val avTransportControlUrl: String,
    val renderingControlUrl: String?,
    val connectionManagerUrl: String?,
    val supportedCodecs: List<String> = emptyList(),
) {
    val canSetVolume: Boolean get() = renderingControlUrl != null
    val canMute: Boolean get() = renderingControlUrl != null
}

data class DidlMetadata(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long?,
    val mimeType: String,
    val streamUrl: String,
    val coverUrl: String? = null,
)

enum class TransportState {
    STOPPED,
    PLAYING,
    PAUSED_PLAYBACK,
    TRANSITIONING,
    NO_MEDIA_PRESENT,
    UNKNOWN;

    companion object {
        fun fromUpnp(raw: String?): TransportState = when (raw.orEmpty().trim().uppercase(Locale.US)) {
            "STOPPED" -> STOPPED
            "PLAYING" -> PLAYING
            "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> PAUSED_PLAYBACK
            "TRANSITIONING" -> TRANSITIONING
            "NO_MEDIA_PRESENT" -> NO_MEDIA_PRESENT
            else -> UNKNOWN
        }
    }
}

data class TransportInfo(
    val state: TransportState,
    val status: String,
    val speed: String,
)

data class PositionInfo(
    val track: Int,
    val durationMs: Long?,
    val relTimeMs: Long?,
    val trackUri: String,
)

class DlnaSoapFaultException(
    val code: String,
    val description: String,
) : IOException("UPnP SOAP fault $code: $description")

fun createDirectDlnaHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES)
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .writeTimeout(8, TimeUnit.SECONDS)
    .cache(null)
    .build()

fun normalizedDlnaDeviceId(udn: String): String {
    val trimmed = udn.trim()
    val core = trimmed.removePrefix("uuid:")
    return "dlna:$core"
}

fun escapeXml(input: String): String = buildString(input.length + 8) {
    for (ch in input) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

fun formatUpnpDuration(ms: Long): String {
    val totalSecs = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSecs / 3600L
    val minutes = (totalSecs % 3600L) / 60L
    val seconds = totalSecs % 60L
    return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
}

fun parseUpnpDuration(raw: String?): Long? {
    val trimmed = raw.orEmpty().trim()
    if (trimmed.isEmpty()) return null
    val upper = trimmed.uppercase(Locale.US)
    if (upper == "NOT_IMPLEMENTED" || upper == "NONE") return null
    val clean = trimmed.substringBefore('.')
    val parts = clean.split(':')
    val secs = when (parts.size) {
        3 -> {
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val s = parts[2].toLongOrNull() ?: return null
            h * 3600L + m * 60L + s
        }
        2 -> {
            val m = parts[0].toLongOrNull() ?: return null
            val s = parts[1].toLongOrNull() ?: return null
            m * 60L + s
        }
        1 -> parts[0].toLongOrNull() ?: return null
        else -> return null
    }
    val fraction = trimmed.substringAfter('.', "").take(3).padEnd(3, '0').toLongOrNull() ?: return null
    return (secs * 1000L + fraction).coerceAtLeast(0L)
}

fun dlnaFeaturesForMime(mime: String): String {
    val base = mime.substringBefore(';').trim().lowercase(Locale.US)
    return when (base) {
        "audio/mpeg", "audio/mp3" ->
            "DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        "audio/mp4", "audio/m4a", "audio/x-m4a" ->
            "DLNA.ORG_PN=AAC_ISO_320;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        "audio/aac", "audio/vnd.dlna.adts" ->
            "DLNA.ORG_PN=AAC_ADTS_320;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        "audio/l16" ->
            "DLNA.ORG_PN=LPCM;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        else ->
            "DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    }
}

fun parseProtocolInfoCodecs(sinkCsv: String): List<String> {
    val codecs = sortedSetOf<String>()
    for (entry in sinkCsv.split(',')) {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) continue
        val parts = trimmed.split(':')
        val contentFormat = parts.getOrNull(2).orEmpty().trim().lowercase(Locale.US)
        val mime = contentFormat.substringBefore(';').trim()
        when (mime) {
            "audio/mpeg", "audio/mp3" -> codecs.add("mp3")
            "audio/flac", "audio/x-flac" -> codecs.add("flac")
            "audio/mp4", "audio/x-m4a", "audio/m4a", "audio/aac", "audio/aacp", "audio/vnd.dlna.adts" ->
                codecs.add("aac")
            "audio/alac" -> codecs.add("alac")
            "audio/wav", "audio/x-wav", "audio/wave", "audio/l16" -> {
                codecs.add("wav")
                codecs.add("lpcm")
            }
            "audio/ogg", "application/ogg" -> codecs.add("ogg")
            "audio/opus" -> codecs.add("opus")
            "audio/aiff", "audio/x-aiff" -> codecs.add("aiff")
        }
    }
    return codecs.toList()
}

fun mimeTypeForTrackFormat(format: String?): String =
    when (format.orEmpty().trim().lowercase(Locale.US)) {
        "flac" -> "audio/flac"
        "m4a", "mp4" -> "audio/mp4"
        "aac" -> "audio/aac"
        "alac" -> "audio/mp4"
        "wav", "wave" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "opus" -> "audio/opus"
        "aif", "aiff" -> "audio/aiff"
        else -> "audio/mpeg"
    }

fun buildDidlLite(meta: DidlMetadata): String {
    val id = escapeXml(meta.id)
    val title = escapeXml(meta.title.ifEmpty { "WildString Track" })
    val artist = escapeXml(meta.artist)
    val album = escapeXml(meta.album)
    val streamUrl = escapeXml(meta.streamUrl)
    val mimeRaw = meta.mimeType.ifEmpty { "audio/mpeg" }
    val features = escapeXml(dlnaFeaturesForMime(mimeRaw))
    val mime = escapeXml(mimeRaw)

    val durationAttr = meta.durationMs?.takeIf { it > 0L }?.let {
        " duration=\"${formatUpnpDuration(it)}\""
    }.orEmpty()
    val albumArtXml = meta.coverUrl?.takeIf { it.isNotEmpty() }?.let {
        "<upnp:albumArtURI>${escapeXml(it)}</upnp:albumArtURI>"
    }.orEmpty()
    val artistXml = if (artist.isEmpty()) "" else {
        "<dc:creator>$artist</dc:creator><upnp:artist>$artist</upnp:artist>"
    }
    val albumXml = if (album.isEmpty()) "" else "<upnp:album>$album</upnp:album>"

    return buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
        append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        append("<item id=\"$id\" parentID=\"0\" restricted=\"1\">")
        append("<dc:title>$title</dc:title>")
        append(artistXml)
        append(albumXml)
        append(albumArtXml)
        append("<upnp:class>object.item.audioItem.musicTrack</upnp:class>")
        append("<res protocolInfo=\"http-get:*:$mime:$features\"$durationAttr>$streamUrl</res>")
        append("</item>")
        append("</DIDL-Lite>")
    }
}
