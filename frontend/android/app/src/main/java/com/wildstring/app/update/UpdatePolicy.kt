package com.wildstring.app.update

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class ReleaseAsset(val name: String, val url: String, val size: Long, val digest: String? = null)
data class AppRelease(val version: String, val tag: String, val notes: String, val apk: ReleaseAsset, val checksums: ReleaseAsset)
data class PackageIdentity(val name: String, val versionCode: Long, val versionName: String, val certificates: Set<String>)
class UpdateFailure(val reason: String) : Exception(reason)

enum class UpdateChannel { Stable, Beta, Alpha }

/** Update candidates are universal release APKs published by the official repository. */
object UpdatePolicy {
    const val REPOSITORY = "https://github.com/qingmuhy744/wildstring"
    const val LATEST = "https://api.github.com/repos/qingmuhy744/wildstring/releases/latest"
    const val RELEASES = "https://api.github.com/repos/qingmuhy744/wildstring/releases?per_page=30"
    const val MAX_APK = 200L * 1024 * 1024
    const val MAX_METADATA = 2L * 1024 * 1024
    const val MAX_CHECKSUMS = 128L * 1024
    val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    private enum class Stage(val channel: UpdateChannel?) {
        Dev(null), Alpha(UpdateChannel.Alpha), Beta(UpdateChannel.Beta), Rc(UpdateChannel.Beta), Stable(UpdateChannel.Stable)
    }

    private const val NUMBER = "(0|[1-9][0-9]*)"
    private val versionPattern = Regex("$NUMBER\\.$NUMBER\\.$NUMBER(?:-(dev|alpha|beta|rc)\\.$NUMBER)?")
    private val digestPattern = Regex("sha256:[a-fA-F0-9]{64}")
    private val numberOrder = compareBy<String>({ it.length }, { it })

    private data class Version(val major: String, val minor: String, val patch: String, val stage: Stage, val serial: String) : Comparable<Version> {
        override fun compareTo(other: Version): Int =
            compareValuesBy(this, other, numberOrder, Version::major).takeIf { it != 0 }
                ?: compareValuesBy(this, other, numberOrder, Version::minor).takeIf { it != 0 }
                ?: compareValuesBy(this, other, numberOrder, Version::patch).takeIf { it != 0 }
                ?: stage.compareTo(other.stage).takeIf { it != 0 }
                ?: numberOrder.compare(serial, other.serial)
    }

    private fun parse(version: String): Version? {
        val (major, minor, patch, label, serial) = versionPattern.matchEntire(version)?.destructured ?: return null
        val stage = when (label) {
            "dev" -> Stage.Dev
            "alpha" -> Stage.Alpha
            "beta" -> Stage.Beta
            "rc" -> Stage.Rc
            else -> Stage.Stable
        }
        return Version(major, minor, patch, stage, serial)
    }

    fun defaultChannel(versionName: String): UpdateChannel {
        val version = parse(versionName) ?: return UpdateChannel.Stable
        return version.stage.channel ?: UpdateChannel.Alpha
    }

    fun accepts(channel: UpdateChannel, version: String): Boolean =
        parse(version)?.stage?.channel?.let { it <= channel } ?: false

    fun isNewer(next: String, current: String): Boolean =
        (parse(next) ?: throw UpdateFailure("release_invalid")) > (parse(current) ?: throw UpdateFailure("release_invalid"))

    private fun JsonObject.stringField(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    private fun assetUrl(tag: String, name: String) = "$REPOSITORY/releases/download/$tag/$name"

    fun selectRelease(
        json: String,
        channel: UpdateChannel,
        installed: String,
        supportedAbis: List<String> = emptyList(),
    ): AppRelease? {
        val current = parse(installed) ?: throw UpdateFailure("release_invalid")
        val root = try {
            JsonParser.parseString(json)
        } catch (_: JsonParseException) {
            throw UpdateFailure("release_invalid")
        }
        val stable = channel == UpdateChannel.Stable
        val releases: Iterable<JsonElement> = when {
            stable && root.isJsonObject -> listOf(root)
            !stable && root.isJsonArray -> root.asJsonArray
            else -> throw UpdateFailure("release_invalid")
        }

        var foundNewer = false
        var selected: AppRelease? = null
        var selectedVersion = current
        for (element in releases) {
            val release = element as? JsonObject ?: continue
            val tag = release.stringField("tag_name").orEmpty()
            val name = tag.removePrefix("v")
            val version = if (tag.startsWith("v")) parse(name) else null
            val minimumChannel = version?.stage?.channel
            if (version == null || minimumChannel == null || minimumChannel > channel ||
                release["draft"] != JsonPrimitive(false) || release["prerelease"] != JsonPrimitive(version.stage != Stage.Stable)
            ) {
                if (stable) throw UpdateFailure("release_invalid")
                continue
            }
            if (version <= selectedVersion) continue
            foundNewer = true
            val assets = release["assets"]?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val apk = supportedAbis.asSequence()
                .filter { it in SUPPORTED_ABIS }
                .mapNotNull { abi -> readAsset(assets, tag, "wildstring-$name-$abi-release.apk", MAX_APK) }
                .firstOrNull()
                ?: readAsset(assets, tag, "wildstring-$name-release.apk", MAX_APK)
                ?: continue
            val checksums = readAsset(assets, tag, "SHA256SUMS", MAX_CHECKSUMS) ?: continue
            selected = AppRelease(name, tag, release.stringField("body").orEmpty().take(16000), apk, checksums)
            selectedVersion = version
        }
        if (foundNewer && selected == null) throw UpdateFailure("asset_missing")
        return selected
    }

    private fun readAsset(assets: JsonArray, tag: String, name: String, maximum: Long): ReleaseAsset? {
        val item = assets.filterIsInstance<JsonObject>().singleOrNull { it.stringField("name") == name } ?: return null
        val size = (item["size"] as? JsonPrimitive)?.takeIf { it.isNumber }?.asString?.toLongOrNull() ?: return null
        val url = item.stringField("browser_download_url") ?: return null
        if (size !in 1..maximum || item.stringField("state") != "uploaded" || url != assetUrl(tag, name)) return null
        val digest = item["digest"]?.takeUnless { it.isJsonNull }
        if (digest != null && (digest !is JsonPrimitive || !digest.isString || !digestPattern.matches(digest.asString))) return null
        return ReleaseAsset(name, url, size, digest?.asString?.removePrefix("sha256:")?.lowercase())
    }

    fun allowedUrl(value: String, asset: ReleaseAsset?): Boolean {
        if (asset == null) return value == LATEST || value == RELEASES
        val url = value.toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
        val original = asset.url.toHttpUrlOrNull() ?: return false
        val tag = original.pathSegments.getOrNull(4) ?: return false
        val releaseVersion = tag.removePrefix("v")
        val validApkNames = setOf("wildstring-$releaseVersion-release.apk") +
            SUPPORTED_ABIS.map { "wildstring-$releaseVersion-$it-release.apk" }
        if (!tag.startsWith("v") || !accepts(UpdateChannel.Alpha, releaseVersion) ||
            (asset.name != "SHA256SUMS" && asset.name !in validApkNames) || asset.url != assetUrl(tag, asset.name)
        ) return false
        if (url.host == "github.com") return value == asset.url
        return url.host in setOf("release-assets.githubusercontent.com", "github-releases.githubusercontent.com", "objects.githubusercontent.com")
    }
    fun checksum(text: String, filename: String): String {
        val matches = text.lineSequence().mapNotNull { line ->
            val found = Regex("^([a-fA-F0-9]{64}) [ *]([^\\r\\n]+)$").matchEntire(line) ?: return@mapNotNull null
            if (found.groupValues[2] == filename) found.groupValues[1].lowercase() else null
        }.toList()
        if (matches.size != 1) throw UpdateFailure("checksum_missing")
        return matches.single()
    }
    fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(64 * 1024); while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun verifyPackage(candidate: PackageIdentity, installed: PackageIdentity, release: AppRelease) {
        if (candidate.name != installed.name) throw UpdateFailure("package_mismatch")
        if (candidate.versionCode <= installed.versionCode) throw UpdateFailure("version_not_newer")
        if (candidate.versionName != release.version) throw UpdateFailure("version_mismatch")
        if (candidate.certificates.isEmpty() || candidate.certificates != installed.certificates) throw UpdateFailure("signature_mismatch")
    }
}
