package com.wildstring.app

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.wildstring.app.ui.darkColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.ConnectionScreen
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.lightColors
import com.wildstring.app.update.*
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AppUpdateTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun release(version: String) = AppRelease(version, "v$version", "测试版本说明", ReleaseAsset("wildstring-$version-release.apk", "${UpdatePolicy.REPOSITORY}/releases/download/v$version/wildstring-$version-release.apk", 1024), ReleaseAsset("SHA256SUMS", "${UpdatePolicy.REPOSITORY}/releases/download/v$version/SHA256SUMS", 100))
    @Test fun actualApkPackageAndSignerAreValidatedWithoutReadingAnySigningKey() {
        val installed = ApkVerifier.installed(context)
        val candidate = ApkVerifier.archive(context, File(context.applicationInfo.sourceDir))
        assertEquals(context.packageName, candidate.name); assertEquals(installed.certificates, candidate.certificates); assertFalse(candidate.certificates.isEmpty())
        assertTrue(candidate.certificates.all { Regex("[a-f0-9]{64}").matches(it) })
        UpdatePolicy.verifyPackage(candidate, installed.copy(versionCode = installed.versionCode - 1), release(installed.versionName))
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.verifyPackage(candidate, installed, release(installed.versionName)) }
        assertThrows(UpdateFailure::class.java) { UpdatePolicy.verifyPackage(candidate.copy(certificates = setOf("wrong")), installed.copy(versionCode = installed.versionCode - 1), release(installed.versionName)) }
    }
    @Suppress("DEPRECATION")
    @Test fun installerProviderExposesOnlyPrivateUpdateFolder() {
        val provider = context.packageManager.resolveContentProvider("${context.packageName}.updates", 0)!!
        assertFalse(provider.exported); assertTrue(provider.grantUriPermissions)
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(packageInfo.requestedPermissions?.contains("android.permission.REQUEST_INSTALL_PACKAGES") == true)
        val service = context.packageManager.getServiceInfo(ComponentName(context, UpdateDownloadService::class.java), 0)
        assertFalse(service.exported)
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }; val file = File(directory, "provider-test.apk").apply { writeText("test") }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file); assertEquals("content", uri.scheme)
            assertThrows(IllegalArgumentException::class.java) { FileProvider.getUriForFile(context, "${context.packageName}.updates", File(context.filesDir, "private-session")) }
        } finally { file.delete() }
    }
    @Test fun settingsShowOfficialRepositoryAndUpdateControlsRespectRealPhases() {
        val state = mutableStateOf(UpdateState(channel = UpdateChannel.Stable))
        var checks = 0
        var details = 0
        var cancels = 0
        var installs = 0
        var repository = 0
        val dark = InstrumentationRegistry.getArguments().getString("auditTheme") == "dark"
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) darkColors else lightColors) {
                UpdateSettingsDialog(dismiss = {}) {
                    UpdateSettingsContent(
                        state.value, check = { checks++ }, chooseChannel = { state.value = state.value.copy(channel = it) },
                        details = { details++ }, cancel = { cancels++ }, install = { installs++ }, repository = { repository++ },
                    )
                }
            }
        }
        val check = compose.onNodeWithTag("app-check-update")
        val channel = compose.onNodeWithTag("app-update-channel")
        val action = compose.onNodeWithTag("app-update-action")
        check.assertIsEnabled().performClick()
        channel.performClick()
        compose.onNodeWithTag("app-update-channel-Stable").assertIsSelected()
        compose.onNodeWithTag("app-update-channel-Beta").assertIsNotSelected().performClick()
        compose.runOnIdle {
            assertEquals(1, checks)
            assertEquals(UpdateChannel.Beta, state.value.channel)
            state.value = state.value.copy(phase = UpdatePhase.Checking)
        }
        check.assertIsNotEnabled()
        channel.assertIsNotEnabled()
        action.assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(phase = UpdatePhase.Latest, message = uiString(R.string.app_upd_already_latest))
        }
        compose.onNodeWithText(uiString(R.string.app_upd_already_latest)).assertIsDisplayed()
        check.assertIsEnabled()
        action.assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(phase = UpdatePhase.Available, release = release("0.9.0-beta.1"), message = null)
        }
        compose.onNodeWithText(uiString(R.string.update_available_version, "0.9.0-beta.1", BuildConfig.VERSION_NAME)).assertIsDisplayed()
        action.performClick()
        compose.onNodeWithTag("app-repository").performClick()
        compose.runOnIdle {
            assertEquals(1, details)
            assertEquals(1, repository)
            state.value = state.value.copy(phase = UpdatePhase.Downloading, downloaded = 14_889_779, total = 22_859_571)
        }
        val cancel = compose.onNodeWithTag("app-cancel-update")
        channel.assertIsNotEnabled()
        check.assertIsNotEnabled()
        compose.onNodeWithText(uiString(R.string.update_progress, "14.2 / 21.8 MB", 65)).assertIsDisplayed()
        auditShot("update-progress", settle = true)
        cancel.performClick()
        compose.runOnIdle {
            assertEquals(1, cancels)
            state.value = state.value.copy(phase = UpdatePhase.Cancelled, message = uiString(R.string.app_upd_download_cancelled))
        }
        compose.onNodeWithText(uiString(R.string.app_upd_download_cancelled)).assertIsDisplayed()
        action.assertIsEnabled()
        channel.assertIsEnabled()

        compose.runOnIdle { state.value = state.value.copy(phase = UpdatePhase.Verifying, message = null) }
        compose.onNodeWithText(uiString(R.string.update_verifying)).assertIsDisplayed()
        channel.assertIsNotEnabled()
        check.assertIsNotEnabled()
        cancel.assertIsEnabled()
        action.assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(phase = UpdatePhase.Ready, message = uiString(R.string.app_upd_ready_confirm_install))
        }
        compose.onNodeWithText(uiString(R.string.update_install)).assertIsDisplayed()
        action.performClick()
        compose.runOnIdle {
            assertEquals(1, installs)
            state.value = state.value.copy(phase = UpdatePhase.Error, release = null, message = uiString(R.string.app_upd_asset_missing))
        }
        compose.onNodeWithText(uiString(R.string.app_upd_asset_missing)).assertIsDisplayed()
        channel.assertIsEnabled()
        check.assertIsEnabled()
        action.assertDoesNotExist()
    }

    @Test fun signedOutConnectionOpensSharedUpdaterAndChecksTheSelectedChannel() {
        val channelSelection = CountDownLatch(1)
        val calls = ConcurrentLinkedQueue<Pair<String, String?>>()
        val fake = ReleaseClient.publicClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val etag = request.header("If-None-Match")
            calls.add(url to etag)
            val stable = url == UpdatePolicy.LATEST
            val candidate = release("99.0.0-beta.1")
            val assets = listOf(candidate.apk, candidate.checksums).joinToString(",") {
                """{"name":"${it.name}","browser_download_url":"${it.url}","state":"uploaded","size":${it.size}}"""
            }
            val payload = if (stable) """{"tag_name":"v0.0.0","draft":false,"prerelease":false}"""
            else """[{"tag_name":"${candidate.tag}","draft":false,"prerelease":true,"body":"${candidate.notes}","assets":[$assets]}]"""
            if (!stable && etag == null) check(channelSelection.await(10, TimeUnit.SECONDS))
            Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1)
                .code(if (etag == null) 200 else 304).message("Test release metadata")
                .header("ETag", if (stable) "stable-cache" else "beta-cache")
                .body(if (etag == null) payload.toResponseBody() else "".toResponseBody())
                .build()
        }.build()

        val testCache = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "app-update-test").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getCacheDir() = testCache
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("${testCache.name}-$name", mode)
            override fun deleteSharedPreferences(name: String) = super.deleteSharedPreferences("${testCache.name}-$name")
        }
        isolated.getSharedPreferences("app-updates", 0).edit().putString("channel", UpdateChannel.Stable.name).apply()
        try {
            val updater = AppUpdater(isolated, ReleaseClient(fake))
            compose.setContent {
                MaterialTheme(colorScheme = lightColors) {
                    ConnectionScreen(MusicState(server = "offline.invalid"), { _, _, _, _ -> error("Unexpected sign-in") }, updater = updater)
                }
            }
            val entry = compose.onNodeWithTag("connection-app-updates")
            entry.performScrollTo().performClick()
            val screen = compose.onNodeWithTag("app-update-screen")
            val check = compose.onNodeWithTag("app-check-update")
            val channel = compose.onNodeWithTag("app-update-channel")
            screen.assertIsDisplayed()
            check.performClick()
            compose.waitUntil(5000) { updater.state.value.phase == UpdatePhase.Latest }
            assertEquals(listOf(UpdatePolicy.LATEST to null), calls.toList())

            channel.performClick()
            compose.onNodeWithTag("app-update-channel-Stable").assertIsSelected()
            compose.onNodeWithTag("app-update-channel-Beta").performClick()
            compose.waitUntil(5000) { calls.size == 2 }
            channel.assertIsNotEnabled()
            check.assertIsNotEnabled()
            updater.selectChannel(UpdateChannel.Alpha)
            assertEquals(UpdateChannel.Beta, updater.state.value.channel)
            channelSelection.countDown()
            compose.waitUntil(5000) { updater.state.value.phase == UpdatePhase.Available }

            compose.onNodeWithTag("app-update-action").performClick()
            compose.onNodeWithText(uiString(R.string.update_release_title, "99.0.0-beta.1")).assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.later)).performClick()
            check.performClick()
            compose.waitUntil(5000) { calls.size == 3 && updater.state.value.phase == UpdatePhase.Available }

            channel.performClick()
            compose.onNodeWithTag("app-update-channel-Stable").performClick()
            compose.waitUntil(5000) { updater.state.value.phase == UpdatePhase.Latest }
            assertNull(updater.state.value.release)
            assertFalse(updater.state.value.prompt)

            channel.performClick()
            compose.onNodeWithTag("app-update-channel-Beta").performClick()
            compose.waitUntil(5000) { updater.state.value.phase == UpdatePhase.Available }
            assertEquals(
                listOf(UpdatePolicy.LATEST to null, UpdatePolicy.RELEASES to null, UpdatePolicy.RELEASES to "beta-cache",
                    UpdatePolicy.LATEST to "stable-cache", UpdatePolicy.RELEASES to "beta-cache"),
                calls.toList(),
            )
            val restored = AppUpdater(isolated).state.value
            assertEquals(UpdateChannel.Beta, restored.channel)
            assertEquals("99.0.0-beta.1", restored.release?.version)
            compose.onNodeWithTag("app-update-back").performClick()
            screen.assertDoesNotExist()
            entry.assertIsDisplayed()
        } finally {
            channelSelection.countDown()
            for (name in listOf("app-updates", "app-updates-Beta")) isolated.deleteSharedPreferences(name)
            testCache.deleteRecursively()
        }
    }
}
