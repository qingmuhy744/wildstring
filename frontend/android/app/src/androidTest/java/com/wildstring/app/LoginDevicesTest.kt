package com.wildstring.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.CaptureActivity
import com.wildstring.app.data.Account
import com.wildstring.app.ui.AndroidLayoutMode
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.androidLayoutMode
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LoginDevicesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val auditTheme = InstrumentationRegistry.getArguments().getString("auditTheme")
    private val requestId = "0123456789abcdef0123456789abcdef"
    private val payload = "wildstring:login:$requestId"
    private val requests = ConcurrentLinkedQueue<RecordedRequest>()
    private val status = AtomicReference("pending")
    private fun waitText(text: String) = compose.waitUntil(10000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
    private fun click(id: Int) = compose.onNode(hasText(uiString(id)) and hasClickAction()).performClick()
    private fun scan(contents: String, fromHome: Boolean = false) {
        val result = Intent().putExtra(Intents.Scan.RESULT, contents)
        val monitor = instrumentation.addMonitor(CaptureActivity::class.java.name,
            Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
        try {
            if (fromHome) compose.onNodeWithTag("home-qr-scan")
                .assertContentDescriptionEquals(uiString(R.string.home_scan))
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                .assertIsEnabled().performTouchInput { click() }
            else click(R.string.qr_scan)
            compose.waitUntil(5000) { monitor.hits > 0 }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun applyAuditTheme(vm: MusicViewModel) {
        val theme = auditTheme ?: return
        compose.runOnIdle { vm.settings.appearance(theme) }
        compose.waitUntil(10000) { compose.onAllNodesWithTag("appearance-$theme").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        if (auditTheme == null) return
        compose.waitForIdle()
        // Dialog windows can still be fading in when Compose semantics are ready.
        instrumentation.uiAutomation.waitForIdle(300, 5000)
        SystemClock.sleep(300)
        auditShot(name)
    }

    private fun fixture(test: (MusicViewModel, String) -> Unit) {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        compose.runOnIdle { vm.repository.session.invalidate() }
        compose.waitUntil(10000) { !vm.state.value.connected }
        applyAuditTheme(vm)
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
        val png = ByteArrayOutputStream()
        Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
            for (x in 0..255) for (y in 0..255) setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            compress(Bitmap.CompressFormat.PNG, 100, png)
            recycle()
        }
        val image = Base64.getEncoder().encodeToString(png.toByteArray())
        val dates = """"created_at":"2026-12-21T13:00:00Z","last_seen_at":"2026-12-26T13:07:00Z","expires_at":"2026-12-28T13:00:00Z""""
        val devices = """{"items":[
            {"id":"self","device":"Android","transport":"https","current":true,$dates},
            {"id":"old","device":"Firefox · Windows","transport":"https","current":false,$dates},
            {"id":"legacy","device":"WildString","transport":"","current":false,$dates}]}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath.removePrefix("/api/v1/")
                    // The previous login is still valid for background requests (e.g. podcast preferences).
                    val previous = request.getHeader("Cookie")?.contains("wildstring_session=previous") == true
                    val authenticated = previous || request.getHeader("Cookie")?.contains("wildstring_session=fixture") == true
                    val user = if (previous) """{"id":"previous","username":"Other"}"""
                        else """{"id":"one","username":"Mia","profile":"user","enabled":true,"version":1}"""
                    fun json(value: String) = MockResponse().setBody(value).setHeader("Content-Type", "application/json")
                    fun signedIn(value: String) = json(value).setHeader("Set-Cookie", "wildstring_session=fixture; Path=/; Max-Age=3600; HttpOnly")
                    if (path.startsWith("auth/")) requests.add(request)
                    return when {
                        path == "auth/status" -> json("""{"configured":true,"authenticated":$authenticated,"user":${if (authenticated) user else "null"}}""")
                        path == "auth/login" && request.body.clone().readUtf8().contains("wrong") -> MockResponse().setResponseCode(401)
                        path == "auth/login" -> signedIn(user)
                        path == "auth/qr/start" -> json("""{"request_id":"$requestId","code":"012345","poll_token":"fixture-poll","qr_png":"$image","expires_in":120,"interval":1}""")
                        path == "auth/qr/cancel" || path == "auth/logout" -> MockResponse().setResponseCode(204)
                        path == "auth/qr/poll" -> if (status.get() == "approved") signedIn("""{"status":"approved"}""") else json("""{"status":"${status.get()}"}""")
                        !authenticated -> MockResponse().setResponseCode(401)
                        path == "auth/qr/inspect" -> json("""{"device":"Chrome · macOS","code":"012345","transport":"http","expires_in":120}""")
                        path == "auth/qr/confirm" || request.method == "DELETE" -> MockResponse().setResponseCode(204)
                        path == "auth/devices" -> json(devices)
                        path in listOf("tracks", "playlists", "albums", "missing-tracks") -> json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            try { test(vm, server.url("/").toString()) }
            finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun failedPasswordAndCancelledScanPreserveSavedLogin() = fixture { vm, url ->
        val session = vm.repository.session
        val saved = "wildstring_session=previous; Path=/; Max-Age=3600; HttpOnly"
        val original = compose.runOnIdle {
            session.configure(url, true)
            session.write(saved)
            session.bindAccount(Account("previous", "Other"))
            session.storageScope()
        }
        compose.runOnIdle { vm.connect(url, "Mia", "wrong", true) }
        waitText(uiString(R.string.vm_invalid_credentials))
        assertTrue("The saved login must survive a failed or cancelled attempt", session.read() == saved)
        compose.runOnIdle { vm.connectQr(url, true) }
        waitText(uiString(R.string.qr_code, "012345"))
        click(R.string.cancel)
        compose.waitUntil(10000) { !vm.state.value.connecting }
        assertTrue("The saved login must survive a failed or cancelled attempt", session.read() == saved)
        assertEquals("previous", session.account?.id)
        assertEquals(original, session.storageScope())
        assertTrue(requests.none { it.getHeader("Cookie") != null })
        status.set("approved")
        compose.runOnIdle { vm.connectQr(url, true) }
        compose.waitUntil(15000) { vm.state.value.connected }
        assertNotEquals(original, session.storageScope())
        assertEquals("Mia", session.account?.username)
    }

    @Test fun padSignsInOnlyAfterApprovalAndCanCancelOrRetry() {
        val config = compose.activity.resources.configuration
        if (androidLayoutMode(config.screenWidthDp, config.screenHeightDp) == AndroidLayoutMode.Phone) {
            compose.onNodeWithText(uiString(R.string.qr_login)).assertDoesNotExist()
            return
        }
        fixture { vm, url ->
            compose.runOnIdle { vm.clearConnectionError() }
            capture("login-form")
            val server = compose.onAllNodes(hasSetTextAction())[0]
            server.performClick().performTextClearance()
            compose.onNode(hasText(uiString(R.string.qr_login)) and hasClickAction()).performScrollTo().performClick()
            val field = server.assertIsFocused().fetchSemanticsNode()
            assertTrue("Server address must be fully visible", field.boundsInRoot.height >= field.size.height - 1f)
            compose.onNodeWithText(uiString(R.string.qr_server_required), useUnmergedTree = true).assertIsDisplayed()
            assertTrue(requests.none { it.path?.endsWith("/qr/start") == true })
            capture("login-address-hint")
            server.performTextReplacement(url)
            fun start() {
                compose.onNode(hasText(uiString(R.string.qr_login)) and hasClickAction()).performScrollTo().performClick()
            }
            start()
            waitText(uiString(R.string.http_warning_title))
            assertTrue(requests.none { it.path?.endsWith("/qr/start") == true })
            click(R.string.http_warning_confirm)
            waitText(uiString(R.string.qr_code, "012345"))
            capture("login-qr")
            click(R.string.cancel)
            compose.waitUntil(10000) { !vm.state.value.connecting }
            assertTrue(requests.any { it.path?.endsWith("/qr/cancel") == true })
            for ((response, error) in listOf("denied" to R.string.qr_denied, "expired" to R.string.qr_expired)) {
                status.set(response)
                start()
                waitText(uiString(error))
                assertFalse(vm.state.value.connected)
            }
            status.set("approved")
            start()
            compose.waitUntil(15000) { vm.state.value.connected }
            assertEquals("Mia", vm.state.value.account?.username)
            assertTrue(requests.none { it.path?.endsWith("/auth/login") == true || it.path?.contains("fixture-poll") == true })
            val poll = requests.first { it.path?.endsWith("/qr/poll") == true }
            assertEquals("android", poll.getHeader("X-Wildstring-Client"))
            assertTrue(JsonParser.parseString(poll.body.readUtf8()).asJsonObject["poll_token"].asString == "fixture-poll")
        }
    }

    @Test fun homeScannerOpensCameraDirectlyAndWaitsForConsent() = fixture { vm, url ->
        compose.runOnIdle { vm.connect(url, "Mia", "fixture", true) }
        compose.waitUntil(15_000) { vm.state.value.connected && compose.onNodeWithTag("home-qr-scan").isDisplayed() }
        applyAuditTheme(vm)
        scan(payload, fromHome = true)
        waitText(uiString(R.string.qr_code, "012345"))
        compose.onNodeWithText(uiString(R.string.qr_account, "Mia")).assertExists()
        compose.onNodeWithText("Chrome · macOS · HTTP").assertExists()
        compose.onNodeWithText(uiString(R.string.qr_unencrypted)).assertExists()
        assertEquals(1, requests.count { it.path?.endsWith("/qr/inspect") == true })
        assertTrue(requests.none { it.path?.endsWith("/qr/confirm") == true || it.path?.endsWith("/auth/devices") == true })
        capture("home-login-confirm")
        click(R.string.qr_approve)
        waitText(uiString(R.string.qr_approved))
        val confirmation = requests.single { it.path?.endsWith("/qr/confirm") == true }
        val body = JsonParser.parseString(confirmation.body.readUtf8()).asJsonObject
        assertEquals(requestId, body["request_id"].asString)
        assertTrue(body["approve"].asBoolean)
        compose.onNodeWithTag("discovery-page").assertIsDisplayed()
    }

    @Test fun scanRequiresExplicitConsentAndRevocationKeepsThisDevice() = fixture { vm, url ->
        compose.runOnIdle { vm.connect(url, "Mia", "fixture", true) }
        compose.waitUntil(15000) { vm.state.value.connected && compose.onAllNodesWithTag("nav-profile").fetchSemanticsNodes().isNotEmpty() }
        // The signed-in account has its own appearance preference.
        applyAuditTheme(vm)
        compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
        compose.onNodeWithTag("setting-category-account").performClick()
        compose.onNodeWithText(uiString(R.string.login_devices)).performScrollTo().assertIsDisplayed()
        capture("login-account-security")
        click(R.string.login_devices)
        waitText(uiString(R.string.login_current))
        capture("login-devices")
        fun listRequests() = requests.filter { it.path == "/api/v1/auth/devices" && it.method == "GET" }
        val initial = listRequests().single()
        assertEquals("android", initial.getHeader("X-Wildstring-Client"))
        assertNotNull(initial.getHeader("Cookie"))
        compose.onNodeWithContentDescription(uiString(R.string.refresh)).performClick()
        compose.waitUntil(10000) { listRequests().size == 2 &&
            compose.onAllNodes(hasText(uiString(R.string.qr_scan)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(uiString(R.string.logout)) and hasAnyAncestor(hasTestTag("login-device-self"))).assertDoesNotExist()
        scan("https://invalid.example/$payload")
        waitText(uiString(R.string.qr_invalid))
        assertTrue(requests.none { it.path?.endsWith("/qr/inspect") == true })
        for (approve in listOf(false, true)) {
            scan(payload)
            waitText(uiString(R.string.qr_code, "012345"))
            compose.onNode(hasText(url) and hasAnyAncestor(isDialog())).assertExists()
            compose.onNodeWithText(uiString(R.string.qr_account, "Mia")).assertExists()
            compose.onNodeWithText("Chrome · macOS · HTTP").assertExists()
            assertEquals(if (approve) 1 else 0, requests.count { it.path?.endsWith("/qr/confirm") == true })
            if (!approve) capture("login-confirm")
            click(if (approve) R.string.qr_approve else R.string.qr_deny)
            waitText(uiString(if (approve) R.string.qr_approved else R.string.qr_rejected))
            val confirmation = requests.last { it.path?.endsWith("/qr/confirm") == true }
            val body = JsonParser.parseString(confirmation.body.readUtf8()).asJsonObject
            assertEquals(requestId, body["request_id"].asString)
            assertEquals(approve, body["approve"].asBoolean)
        }
        val logout = hasText(uiString(R.string.logout))
        compose.onNode(logout and hasAnyAncestor(hasTestTag("login-device-old"))).performScrollTo().performClick()
        assertTrue(requests.none { it.method == "DELETE" })
        compose.onNode(logout and hasAnyAncestor(isDialog()) and !hasAnyAncestor(hasTestTag("feature-login-devices"))).performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithTag("login-device-old").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(uiString(R.string.login_revoke_others)).performScrollTo().performClick()
        compose.onNode(logout and hasAnyAncestor(isDialog()) and !hasAnyAncestor(hasTestTag("feature-login-devices"))).performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithTag("login-device-legacy").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("/api/v1/auth/devices/old", "/api/v1/auth/devices"), requests.filter { it.method == "DELETE" }.map { it.path })
        compose.onNodeWithText(uiString(R.string.login_current)).assertExists()
    }
}
