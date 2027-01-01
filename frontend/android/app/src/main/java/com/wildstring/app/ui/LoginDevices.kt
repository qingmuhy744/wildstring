package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.*
import retrofit2.HttpException

class QrLoginDisplay(val code: String, val image: Bitmap)

// Keep the exchange token in this coroutine only, separate from the display and saved UI state.
internal suspend fun awaitQrLogin(api: Api, show: (QrLoginDisplay) -> Unit) {
    val request = api.startQrLogin()
    val poll = QrPoll(request.request_id, request.poll_token)
    try {
        val png = Base64.getDecoder().decode(request.qr_png)
        val image = checkNotNull(BitmapFactory.decodeByteArray(png, 0, png.size)) {
            AppLanguage.string(R.string.srv_route_invalid_response)
        }
        show(QrLoginDisplay(request.code, image))
        val status = withTimeoutOrNull(request.expires_in * 1000) {
            var status = "pending"
            while (status == "pending") {
                delay(request.interval.coerceAtLeast(1) * 1000)
                status = api.pollQrLogin(poll).status
            }
            status
        }
        when (status) {
            "approved" -> return
            "denied" -> error(AppLanguage.string(R.string.qr_denied))
            "expired", null -> error(AppLanguage.string(R.string.qr_expired))
            else -> error(AppLanguage.string(R.string.srv_route_invalid_response))
        }
    } catch (e: CancellationException) {
        // The server also expires unclaimed requests if cancellation cannot reach it.
        withContext(NonCancellable) { runCatching { withTimeout(2000) { api.cancelQrLogin(poll) } } }
        throw e
    }
}

@Composable
internal fun QrLoginDialog(display: QrLoginDisplay, cancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(R.string.qr_login)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(display.image.asImageBitmap(), stringResource(R.string.qr_login), Modifier.size(208.dp),
                    filterQuality = FilterQuality.None)
                VerificationCode(display.code)
                Text(stringResource(R.string.qr_instructions))
            }
        },
        confirmButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun VerificationCode(code: String) {
    Text(stringResource(R.string.qr_code, code), style = WildStringType.numeric(MaterialTheme.typography.titleLarge))
}

private val loginQr = Regex("wildstring:login:([0-9a-f]{32})")
private data class PendingLogin(val requestId: String, val target: QrTarget)
private data class RevokeLogin(val device: LoginDevice?)

@Composable
internal fun HomeQrLoginButton(vm: MusicViewModel, state: MusicState) {
    val action = remember { FeatureAction() }
    val scan = rememberQrLoginScanner(vm.repository::api, state.server, state.account?.username.orEmpty(), action)
    LaunchedEffect(action.busy, action.message) {
        if (!action.busy) action.message?.let {
            vm.notify(it)
            action.message = null
        }
    }
    IconButton({ scan?.invoke() }, enabled = scan != null,
        modifier = Modifier.size(WildStringSizes.touchTarget).testTag("home-qr-scan")) {
        Icon(Icons.Default.QrCodeScanner, stringResource(R.string.home_scan))
    }
}

@Composable
private fun rememberQrLoginScanner(api: () -> Api, server: String, username: String, action: FeatureAction): (() -> Unit)? {
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<PendingLogin?>(null) }
    var scanning by remember { mutableStateOf(false) }
    val prompt = stringResource(R.string.qr_camera_prompt)
    fun qrAction(block: suspend () -> Unit) {
        scope.launch {
            action.run {
                try { block() } catch (e: HttpException) {
                    if (e.code() != 410) throw e
                    action.message = AppLanguage.string(R.string.qr_scan_expired)
                }
            }
        }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        scanning = false
        val contents = result.contents
        val requestId = contents?.let { loginQr.matchEntire(it)?.groupValues?.get(1) }
        when {
            result.originalIntent?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true ->
                action.message = AppLanguage.string(R.string.qr_camera_permission)
            contents == null -> action.message = null
            requestId == null -> action.message = AppLanguage.string(R.string.qr_invalid)
            else -> qrAction {
                pending = PendingLogin(requestId, api().inspectQrLogin(QrInspection(requestId)))
                action.message = null
            }
        }
    }
    pending?.let { request ->
        val target = request.target
        LaunchedEffect(request) {
            delay(target.expires_in * 1000)
            pending = null
            action.message = AppLanguage.string(R.string.qr_scan_expired)
        }
        fun decide(approve: Boolean) {
            pending = null
            qrAction {
                api().confirmQrLogin(QrDecision(request.requestId, approve))
                action.message = AppLanguage.string(if (approve) R.string.qr_approved else R.string.qr_rejected)
            }
        }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.qr_confirm_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(target.device + " · " + target.transport.uppercase(), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.qr_account, username))
                    Text(server)
                    VerificationCode(target.code)
                    if (target.transport == "http") Text(stringResource(R.string.qr_unencrypted),
                        color = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.qr_confirm_hint))
                }
            },
            confirmButton = { Button({ decide(true) }) { Text(stringResource(R.string.qr_approve)) } },
            dismissButton = { TextButton({ decide(false) }) { Text(stringResource(R.string.qr_deny)) } },
        )
    }
    if (action.busy || scanning) return null
    return {
        scanning = true
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setOrientationLocked(false).setPrompt(prompt).setBeepEnabled(false)
            .addExtra(Intents.Scan.SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false))
    }
}

@Composable
internal fun LoginDevicesPanel(api: Api, server: String, username: String) {
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    var devices by remember { mutableStateOf<List<LoginDevice>?>(null) }
    var revoke by remember { mutableStateOf<RevokeLogin?>(null) }
    suspend fun refresh() = action.run {
        devices = api.loginDevices().items
        action.message = null
    }
    LaunchedEffect(server) { refresh() }
    val scan = rememberQrLoginScanner({ api }, server, username, action)
    val enabled = scan != null
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Button({ scan?.invoke() }, enabled = enabled, shape = WildStringShapes.control) {
                            Icon(Icons.Default.QrCodeScanner, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.qr_scan))
                        }
                        OutlinedIconButton({ scope.launch { refresh() } }, enabled = enabled) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.refresh))
                        }
                    }
                    ActionStatus(action)
                    if (devices?.isEmpty() == true) {
                        Text(stringResource(R.string.login_devices_empty), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        items(devices.orEmpty(), key = { it.id }) { device ->
            LoginDeviceRow(device, enabled) { revoke = RevokeLogin(device) }
        }
        if (devices.orEmpty().any { !it.current }) item {
            OutlinedButton(
                { revoke = RevokeLogin(null) },
                enabled = enabled,
                shape = WildStringShapes.control,
                colors = destructiveOutlinedColors(),
                border = destructiveOutlinedBorder(),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) {
                Text(stringResource(R.string.login_revoke_others))
            }
        }
    }
    revoke?.let { request ->
        val device = request.device
        AlertDialog(
            onDismissRequest = { revoke = null },
            title = { Text(if (device == null) stringResource(R.string.login_revoke_all_title)
                else stringResource(R.string.login_revoke_title, device.device)) },
            text = { Text(stringResource(R.string.login_revoke_message)) },
            confirmButton = {
                TextButton({
                    revoke = null
                    scope.launch {
                        action.run {
                            if (device == null) api.revokeOtherLogins() else api.revokeLogin(device.id)
                            devices = devices.orEmpty().filter { it.current || (device != null && it.id != device.id) }
                            action.message = AppLanguage.string(R.string.login_revoked)
                        }
                    }
                }) { Text(stringResource(R.string.logout), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ revoke = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun LoginDeviceRow(device: LoginDevice, enabled: Boolean, revoke: () -> Unit) {
    val time = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()) }
    fun localTime(value: String) = time.format(Instant.parse(value))
    Surface(
        Modifier.fillMaxWidth().testTag("login-device-${device.id}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (device.transport.isBlank()) device.device else device.device + " · " + device.transport.uppercase(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (device.current) {
                    Surface(shape = WildStringShapes.pill, color = MaterialTheme.colorScheme.primaryContainer) {
                        Text(
                            stringResource(R.string.login_current),
                            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                } else {
                    OutlinedButton(revoke, enabled = enabled, shape = WildStringShapes.control) {
                        Text(stringResource(R.string.logout))
                    }
                }
            }
            val style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.login_last_seen, localTime(device.last_seen_at)), style = style)
            Text(stringResource(R.string.login_created, localTime(device.created_at)), style = style)
            Text(stringResource(R.string.login_expires, localTime(device.expires_at)), style = style)
        }
    }
}
