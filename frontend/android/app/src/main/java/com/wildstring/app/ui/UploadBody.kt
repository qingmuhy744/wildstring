package com.wildstring.app.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source

internal fun Context.buildMultipartFromUri(uri: Uri, fallbackExt: String, allowedMime: (String) -> String): Pair<String, RequestBody> {
    val resolver = contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "upload.$fallbackExt"
    val mime = allowedMime(name).toMediaType()
    val body = object : RequestBody() {
        override fun contentType() = mime
        override fun writeTo(sink: BufferedSink) {
            val stream = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            stream.source().use { source -> sink.writeAll(source) }
        }
    }
    return name to body
}
