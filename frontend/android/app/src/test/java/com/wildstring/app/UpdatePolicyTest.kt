package com.wildstring.app

import com.wildstring.app.update.*
import java.io.File
import okhttp3.CookieJar
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    private val hash = "a".repeat(64)
    private fun json(version: String = "0.3.2", draft: Boolean = false, prerelease: Boolean = "-" in version, repository: String = UpdatePolicy.REPOSITORY): String = """{
        "tag_name":"v$version","draft":$draft,"prerelease":$prerelease,"body":"Release notes",
        "assets":[{"name":"wildstring-$version-release.apk","browser_download_url":"$repository/releases/download/v$version/wildstring-$version-release.apk","size":4,"state":"uploaded","digest":"sha256:$hash"},
        {"name":"SHA256SUMS","browser_download_url":"$repository/releases/download/v$version/SHA256SUMS","size":100,"state":"uploaded"}]}"""
    private fun release(raw: String = json()) =
        checkNotNull(UpdatePolicy.selectRelease(raw, UpdateChannel.Stable, "0.0.0"))

    @Test fun defaultsFollowTheInstalledVersion() {
        val versions = mapOf(
            "0.9.0" to UpdateChannel.Stable,
            "0.9.0-beta.0" to UpdateChannel.Beta,
            "0.9.0-rc.1" to UpdateChannel.Beta,
            "0.9.0-alpha.2" to UpdateChannel.Alpha,
            "0.9.0-dev.12" to UpdateChannel.Alpha,
        )
        for ((version, channel) in versions) assertEquals(channel, UpdatePolicy.defaultChannel(version))
    }

    @Test fun channelsCumulativelyIncludePublishedReleaseTypes() {
        val types = listOf("0.9.0", "0.9.0-beta.1", "0.9.0-rc.1", "0.9.0-alpha.1", "0.9.0-dev.1", "0.9.0-beta")
        val expected = mapOf(
            UpdateChannel.Stable to listOf("0.9.0"),
            UpdateChannel.Beta to types.take(3),
            UpdateChannel.Alpha to types.take(4),
        )
        for ((channel, accepted) in expected) assertEquals(accepted, types.filter { UpdatePolicy.accepts(channel, it) })
    }

    @Test fun onlyCompleteOfficialStableRelease() {
        val release = release()
        assertEquals("0.3.2", release.version)
        assertEquals(hash, release.apk.digest)
        listOf(
            json(draft = true), json(prerelease = true), json("0.3.2-beta"),
            json("0.3.2-beta.1"), json(repository = "https://github.com/other/project"),
            json().replace("release.apk", "debug.apk"), json().replace("\"uploaded\"", "\"new\""),
            json().replace("\"size\":4", "\"size\":999999999"),
        ).forEach { raw -> assertThrows(UpdateFailure::class.java) { release(raw) } }
    }

    @Test fun semanticOrderingUsesNumericComponentsAndPrereleaseStages() {
        val ascending = listOf(
            "0.8.29", "0.9.0-dev.4", "0.9.0-alpha.2", "0.9.0-alpha.10", "0.9.0-beta.1",
            "0.9.0-rc.1", "0.9.0-rc.10", "0.9.0", "0.10.0", "1.0.0",
        )
        for ((older, newer) in ascending.zipWithNext()) {
            assertTrue(UpdatePolicy.isNewer(newer, older))
            assertFalse(UpdatePolicy.isNewer(older, newer))
            assertFalse(UpdatePolicy.isNewer(newer, newer))
        }
        assertTrue(UpdatePolicy.isNewer("0.3.10", "0.3.9"))
        assertTrue(UpdatePolicy.isNewer("0.9.0-beta.10000000000", "0.9.0-beta.9999999999"))
        for (bad in listOf("0.03.2", "0.9.0-alpha.01", "0.9.0-test.1")) {
            assertThrows(UpdateFailure::class.java) { UpdatePolicy.isNewer(bad, "0.0.0") }
        }
    }

    @Test fun selectingStableFromPrereleaseWaitsForANewerStableVersion() {
        val installed = "0.9.0-alpha.2"
        assertNull(UpdatePolicy.selectRelease(json("0.8.29"), UpdateChannel.Stable, installed))
        assertEquals("0.9.0", UpdatePolicy.selectRelease(json("0.9.0"), UpdateChannel.Stable, installed)?.version)
    }

    @Test fun releaseListIgnoresDraftDevAndInconsistentFlags() {
        for (channel in listOf(UpdateChannel.Beta, UpdateChannel.Alpha)) {
            val rejected = listOf(
                json("1.0.0", draft = true), json("1.0.0-dev.1"),
                json("1.0.0", prerelease = true), json("1.0.0-rc.1", prerelease = false),
                json("1.0.0").replace("\"draft\":false", "\"draft\":\"false\""),
            )
            assertNull(UpdatePolicy.selectRelease(rejected.joinToString(",", "[", "]"), channel, "0.9.0"))
        }
    }

    @Test fun releaseListChoosesHighestEligibleVersionWithBothUploadedAssets() {
        val missingChecksums = json("0.9.0").replace("SHA256SUMS", "checksums.txt")
        val incompleteApk = json("1.0.0").replace("\"uploaded\"", "\"new\"")
        val valid = listOf(json("0.8.29"), json("0.9.0-rc.10"), json("0.9.0-rc.2"), json("1.0.0-alpha.1"))
        val body = (listOf(missingChecksums, incompleteApk) + valid).joinToString(",", "[", "]")

        assertEquals("0.9.0-rc.10", UpdatePolicy.selectRelease(body, UpdateChannel.Beta, "0.9.0-beta.1")?.version)
        assertEquals("1.0.0-alpha.1", UpdatePolicy.selectRelease(body, UpdateChannel.Alpha, "0.9.0-beta.1")?.version)
        assertNull(UpdatePolicy.selectRelease(body, UpdateChannel.Alpha, "1.0.0"))
        val incomplete = "[$missingChecksums,$incompleteApk,${json("0.8.29")}]"
        val failure = assertThrows(UpdateFailure::class.java) {
            UpdatePolicy.selectRelease(incomplete, UpdateChannel.Alpha, "0.9.0-rc.1")
        }
        assertEquals("asset_missing", failure.reason)
    }

    @Test fun allDownloadsUseHttpsAndFixedRepositoryOrApprovedAssetRedirects() {
        val redirect = "https://release-assets.githubusercontent.com/github-production-release-asset/opaque?token=temporary"
        for (version in listOf("0.3.2", "0.9.0-beta.2", "0.9.0-alpha.10", "0.9.0-rc.1")) {
            val channel = UpdatePolicy.defaultChannel(version)
            val body = if (channel == UpdateChannel.Stable) json(version) else "[${json(version)}]"
            val release = checkNotNull(UpdatePolicy.selectRelease(body, channel, "0.0.0"))
            for (asset in listOf(release.apk, release.checksums)) {
                assertTrue(UpdatePolicy.allowedUrl(asset.url, asset))
                assertTrue(UpdatePolicy.allowedUrl(redirect, asset))
                assertFalse(UpdatePolicy.allowedUrl(asset.url + "?unexpected=1", asset))
                assertFalse(UpdatePolicy.allowedUrl(asset.url, null))
            }
        }
        val asset = release().apk
        for (url in listOf("http://release-assets.githubusercontent.com/file", "https://release-assets.githubusercontent.com.evil.invalid/file",
            "https://user:password@release-assets.githubusercontent.com/file", "https://github.com/other/project/releases/download/v0.3.2/test.apk",
            "https://music.example.com/api/v1/auth/status")) {
            assertFalse(UpdatePolicy.allowedUrl(url, asset))
        }
        for (url in listOf(UpdatePolicy.LATEST, UpdatePolicy.RELEASES)) assertTrue(UpdatePolicy.allowedUrl(url, null))
        for (url in listOf(UpdatePolicy.LATEST + "?per_page=30", UpdatePolicy.RELEASES.replace("=30", "=31"),
            "https://api.github.com/repos/other/project/releases/latest", redirect)) {
            assertFalse(UpdatePolicy.allowedUrl(url, null))
        }
        val forged = asset.copy(url = "https://github.com/other/project/releases/download/v0.3.2/${asset.name}")
        val dev = asset.copy(name = "wildstring-0.9.0-dev.1-release.apk", url = "${UpdatePolicy.REPOSITORY}/releases/download/v0.9.0-dev.1/wildstring-0.9.0-dev.1-release.apk")
        for (invalid in listOf(forged, dev, asset.copy(name = "debug.apk"))) {
            assertFalse(UpdatePolicy.allowedUrl(invalid.url, invalid))
            assertFalse(UpdatePolicy.allowedUrl(redirect, invalid))
        }
    }
    @Test fun checksumRequiresExactlyOneMatchingAssetAndNeverUsesOtherFileHash() {
        assertEquals(hash, UpdatePolicy.checksum("$hash  ignored.zip\n$hash  app.apk\n", "app.apk"))
        assertEquals(hash, UpdatePolicy.checksum("$hash *app.apk", "app.apk"))
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.checksum("$hash  other.apk", "app.apk") }
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.checksum("$hash  app.apk\n$hash  app.apk", "app.apk") }
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.checksum("$hash  ../app.apk", "app.apk") }
    }
    @Test fun installedPackageCertificateAndIncreasingCodeAreAllRequired() {
        val release = release()
        val installed = PackageIdentity("com.wildstring.app", 8, "0.3.1", setOf("installed-cert"))
        val candidate = installed.copy(versionCode = 9, versionName = "0.3.2")
        UpdatePolicy.verifyPackage(candidate, installed, release)
        listOf(candidate.copy(name = "com.wildstring.app.debug"), candidate.copy(versionCode = 8), candidate.copy(versionCode = 7), candidate.copy(versionName = "0.3.3"), candidate.copy(certificates = setOf("unknown-cert")), candidate.copy(certificates = emptySet())).forEach {
            assertThrows(UpdateFailure::class.java) { UpdatePolicy.verifyPackage(it, installed, release) }
        }
    }
    @Test fun existingAlphaInstallAcceptsPureSemverReleaseWithHigherBuildNumber() {
        val release = checkNotNull(UpdatePolicy.selectRelease("[${json("0.9.0-alpha.6")}]", UpdateChannel.Alpha, "0.9.0-alpha.5"))
        val installed = PackageIdentity("com.wildstring.app", 70, "0.9.0-alpha.5", setOf("cert"))
        val candidate = installed.copy(versionCode = 943, versionName = "0.9.0-alpha.6")
        UpdatePolicy.verifyPackage(candidate, installed, release)
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.verifyPackage(candidate.copy(versionName = "0.9.0-alpha.6+943"), installed, release) }
    }

    @Test fun dedicatedHttpClientDoesNotUseMusicSessionOrRedirectAutomatically() {
        val client = ReleaseClient.publicClient(); assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertTrue(client.interceptors.isEmpty()); assertTrue(client.networkInterceptors.isEmpty()); assertFalse(client.followRedirects); assertFalse(client.followSslRedirects)
        val requests = mutableListOf<String>()
        val fake = client.newBuilder().addInterceptor { chain ->
            requests += chain.request().url.toString(); assertNull(chain.request().header("Cookie")); assertNull(chain.request().header("Authorization")); assertNull(chain.request().header("X-Wildstring-Client"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Set-Cookie", "wildstring_session=not-a-music-session; Path=/; Secure")
                .body(json().toResponseBody()).build()
        }.build()
        val api = ReleaseClient(fake)
        for (channel in UpdateChannel.entries) api.metadata(channel, null)
        assertEquals(listOf(UpdatePolicy.LATEST, UpdatePolicy.RELEASES, UpdatePolicy.RELEASES), requests)
    }
    @Test fun unknownRedirectIsRejectedBeforeSecondRequest() {
        var count = 0
        val fake = ReleaseClient.publicClient().newBuilder().addInterceptor { chain -> count++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Moved").header("Location", "https://evil.invalid/file").body("".toResponseBody()).build()
        }.build()
        assertThrows(UpdateFailure::class.java) { ReleaseClient(fake).metadata(UpdateChannel.Stable, null) }; assertEquals(1, count)
    }
    @Test fun downloadChecksDeclaredLengthAndSupportsCancellation() {
        val release = release(); val output = File.createTempFile("wildstring-update-", ".part")
        try {
            val fake = ReleaseClient.publicClient().newBuilder().addInterceptor { chain -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("test".toResponseBody()).build() }.build()
            val api = ReleaseClient(fake); var downloaded = 0L; api.download(release.apk, output) { bytes, _ -> downloaded = bytes }
            assertEquals(4, downloaded); assertEquals("test", output.readText())
            assertThrows(UpdateFailure::class.java) { api.download(release.apk.copy(size = 3), output) { _, _ -> } }
            api.cancel(); assertThrows(UpdateFailure::class.java) { api.metadata(UpdateChannel.Stable, null) }
            api.begin(); assertThrows(UpdateFailure::class.java) { api.download(release.apk, output) { _, _ -> api.cancel() } }; assertTrue(api.wasCancelled())
        } finally { output.delete() }
    }

    @Test fun selectReleasePrefersMatchingAbiAndFallsBackToUniversal() {
        val version = "0.9.2"
        val repo = UpdatePolicy.REPOSITORY
        val raw = """{
            "tag_name":"v$version","draft":false,"prerelease":false,"body":"Split release",
            "assets":[
                {"name":"wildstring-$version-release.apk","browser_download_url":"$repo/releases/download/v$version/wildstring-$version-release.apk","size":20,"state":"uploaded","digest":"sha256:$hash"},
                {"name":"wildstring-$version-arm64-v8a-release.apk","browser_download_url":"$repo/releases/download/v$version/wildstring-$version-arm64-v8a-release.apk","size":10,"state":"uploaded","digest":"sha256:$hash"},
                {"name":"wildstring-$version-x86_64-release.apk","browser_download_url":"$repo/releases/download/v$version/wildstring-$version-x86_64-release.apk","size":12,"state":"uploaded","digest":"sha256:$hash"},
                {"name":"SHA256SUMS","browser_download_url":"$repo/releases/download/v$version/SHA256SUMS","size":100,"state":"uploaded"}
            ]}"""
        val arm = checkNotNull(UpdatePolicy.selectRelease(raw, UpdateChannel.Stable, "0.9.1", listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("wildstring-$version-arm64-v8a-release.apk", arm.apk.name)
        assertTrue(UpdatePolicy.allowedUrl(arm.apk.url, arm.apk))
        val fallback = checkNotNull(UpdatePolicy.selectRelease(raw, UpdateChannel.Stable, "0.9.1", listOf("armeabi-v7a", "riscv64")))
        assertEquals("wildstring-$version-release.apk", fallback.apk.name)
        val unknownAbi = arm.apk.copy(
            name = "wildstring-$version-riscv64-release.apk",
            url = "$repo/releases/download/v$version/wildstring-$version-riscv64-release.apk",
        )
        assertFalse(UpdatePolicy.allowedUrl(unknownAbi.url, unknownAbi))
    }
}
