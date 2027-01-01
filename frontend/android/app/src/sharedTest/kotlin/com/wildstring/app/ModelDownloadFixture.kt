package com.wildstring.app

import com.wildstring.app.data.ReaderModelPack
import java.security.MessageDigest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Keep real paths and revisions, but pin the synthetic payloads used in tests. */
internal fun modelManifests(files: Map<String, ByteArray>) = ReaderModelPack.entries
    .filter { files.keys.containsAll(it.filenames) }
    .associateWith { pack ->
        pack.weights.map { weight ->
            val bytes = files.getValue(weight.name)
            weight.copy(size = bytes.size.toLong(), sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        }
    }

internal fun modelListing(files: Map<String, ByteArray>, cached: Boolean = true): String {
    val packs = modelManifests(files).map { (pack, manifest) ->
        val weights = manifest.joinToString {
            """{"filename":"${it.name}","server_cached":$cached,"size_bytes":${if (cached) it.size else 0},
              "expected_size_bytes":${it.size},"sha256":"${it.sha256}",
              "lan_url":"/api/v1/models/on-device/${pack.id}/files/${it.name}",
              "modelscope_url":"${pack.modelScope}${it.path}","huggingface_url":"${pack.huggingFace}${it.path}"}"""
        }
        """{"pack_id":"${pack.id}","version":"${pack.version}","files":[$weights]}"""
    }
    return """{"packs":[${packs.joinToString()}]}"""
}

internal fun Request.modelResponse(
    bytes: ByteArray,
    code: Int = 200,
    contentRange: String? = null,
): Response = Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
    .apply { if (contentRange != null) header("Content-Range", contentRange) }
    .body(bytes.toResponseBody()).build()
