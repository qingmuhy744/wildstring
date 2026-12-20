package com.wildstring.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.wildstring.app.AppLanguage
import com.wildstring.app.BuildConfig
import com.wildstring.app.R
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UpdatePhase { Idle, Checking, Available, Latest, Downloading, Verifying, Ready, Error, Cancelled }
data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val release: AppRelease? = null,
    val message: String? = null,
    val downloaded: Long = 0,
    val total: Long = 0,
    val checkedAt: Long = 0,
    val prompt: Boolean = false,
    val channel: UpdateChannel = UpdatePolicy.defaultChannel(BuildConfig.VERSION_NAME),
) {
    val isBusy: Boolean get() = phase == UpdatePhase.Checking || phase == UpdatePhase.Downloading || phase == UpdatePhase.Verifying
}

object ApkVerifier {
    @Suppress("DEPRECATION")
    private fun identity(info: PackageInfo): PackageIdentity {
        val certificates = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.toList().orEmpty() else info.signatures?.toList().orEmpty()
        return PackageIdentity(info.packageName, if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(), info.versionName.orEmpty(),
            certificates.map { signature -> MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet())
    }
    @Suppress("DEPRECATION")
    fun installed(context: Context): PackageIdentity = identity(context.packageManager.getPackageInfo(context.packageName,
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES))
    @Suppress("DEPRECATION")
    fun archive(context: Context, apk: File): PackageIdentity {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath,
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES) ?: throw UpdateFailure("apk_invalid")
        return identity(info)
    }
}

/** Application-scoped and independent from music servers and user accounts. */
class AppUpdater internal constructor(
    private val context: Context,
    private val checkClient: ReleaseClient = ReleaseClient(),
) {
    private val preferences = context.getSharedPreferences("app-updates", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadClient = ReleaseClient()
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    @Volatile private var downloading = false
    @Volatile private var requested: AppRelease? = null
    private val directory = File(context.cacheDir, "updates")
    private val ready = File(directory, "verified.apk")
    private var readyHash: String? = null
    init {
        // Incomplete or old APKs are not automatically installed or resumed after process death.
        directory.mkdirs(); directory.listFiles()?.forEach { it.delete() }
        val savedChannel = preferences.getString("channel", null)
        val channel = UpdateChannel.entries.firstOrNull { it.name == savedChannel }
            ?: UpdatePolicy.defaultChannel(BuildConfig.VERSION_NAME)
        val cache = cacheFor(channel)
        val checkedAt = cache.getLong("checked", 0)
        val release = cache.getString("metadata", null)
            ?.takeIf { System.currentTimeMillis() - checkedAt in 0 until CACHE_TTL }
            ?.let { runCatching { UpdatePolicy.selectRelease(it, channel, BuildConfig.VERSION_NAME, Build.SUPPORTED_ABIS.toList()) }.getOrNull() }
        mutable.value = UpdateState(
            phase = if (release == null) UpdatePhase.Idle else UpdatePhase.Available,
            release = release,
            checkedAt = if (release == null) 0 else checkedAt,
            channel = channel,
        )
    }

    private fun cacheFor(channel: UpdateChannel) =
        if (channel == UpdateChannel.Stable) preferences
        else context.getSharedPreferences("app-updates-${channel.name}", Context.MODE_PRIVATE)

    @Synchronized fun selectChannel(channel: UpdateChannel) {
        val before = mutable.value
        if (before.isBusy || downloading || requested != null) return
        preferences.edit().putString("channel", channel.name).apply()
        if (before.channel == channel) return
        val readyVersion = before.release?.version
        if (before.phase == UpdatePhase.Ready && readyVersion != null && UpdatePolicy.accepts(channel, readyVersion)) {
            mutable.value = before.copy(channel = channel, prompt = false)
        } else {
            ready.delete()
            readyHash = null
            mutable.value = UpdateState(channel = channel)
        }
        check()
    }

    fun checkAutomatically() { if (!BuildConfig.DEBUG) check(false) }

    @Synchronized fun check(manual: Boolean = true) {
        val before = mutable.value
        if (before.isBusy || downloading || requested != null) return
        val cache = cacheFor(before.channel)
        val now = System.currentTimeMillis()
        if (!manual && now - cache.getLong("attempted", 0) in 0 until CHECK_INTERVAL) return
        cache.edit().putLong("attempted", now).apply()
        mutable.value = before.copy(phase = UpdatePhase.Checking, message = null, prompt = false)
        scope.launch {
            try {
                checkClient.begin()
                val metadata = checkClient.metadata(before.channel, cache.getString("etag", null))
                val body = metadata.body ?: cache.getString("metadata", null) ?: throw UpdateFailure("release_invalid")
                val release = UpdatePolicy.selectRelease(body, before.channel, BuildConfig.VERSION_NAME, Build.SUPPORTED_ABIS.toList())
                val checkedAt = System.currentTimeMillis()
                cache.edit().putString("metadata", body).putString("etag", metadata.etag).putLong("checked", checkedAt).apply()
                val keepReady = before.phase == UpdatePhase.Ready && release != null &&
                    release.apk == before.release?.apk && release.checksums == before.release.checksums
                if (!keepReady) {
                    ready.delete()
                    readyHash = null
                }
                val phase = when {
                    keepReady -> UpdatePhase.Ready
                    release != null -> UpdatePhase.Available
                    else -> UpdatePhase.Latest
                }
                val message = when (phase) {
                    UpdatePhase.Latest -> AppLanguage.string(R.string.app_upd_already_latest)
                    UpdatePhase.Ready -> AppLanguage.string(R.string.app_upd_ready_confirm_install)
                    else -> null
                }
                mutable.value = UpdateState(
                    phase, release, message, checkedAt = checkedAt, channel = before.channel,
                    prompt = !manual && !keepReady && release != null && cache.getString("dismissed", null) != release.tag,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val phase = if (before.phase == UpdatePhase.Ready) UpdatePhase.Ready else UpdatePhase.Error
                mutable.value = before.copy(phase = phase, message = updateMessage(error), prompt = false)
            }
        }
    }

    fun dismissPrompt() {
        val state = mutable.value
        state.release?.let { cacheFor(state.channel).edit().putString("dismissed", it.tag).apply() }
        mutable.value = state.copy(prompt = false)
    }
    @Synchronized fun requestDownload() {
        val release = mutable.value.release ?: return
        if (downloading || requested != null || mutable.value.phase == UpdatePhase.Checking) return
        if (context.packageName != "com.wildstring.app") { mutable.value = mutable.value.copy(message = AppLanguage.string(R.string.app_upd_debug_build_isolation)); return }
        requested = release
        mutable.value = mutable.value.copy(phase = UpdatePhase.Downloading, message = null, downloaded = 0, total = release.apk.size, prompt = false)
        try { ContextCompat.startForegroundService(context, Intent(context, UpdateDownloadService::class.java)) }
        catch (_: Exception) { requested = null; mutable.value = mutable.value.copy(phase = UpdatePhase.Error, message = AppLanguage.string(R.string.app_upd_cannot_start_download)) }
    }
    suspend fun download(progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        // Claiming a download and resetting its client must be atomic with cancellation.
        val release = synchronized(this@AppUpdater) { if (downloading) null else requested?.also { downloading = true; requested = null; downloadClient.begin() } } ?: return@withContext
        val partial = File(directory, "download.part")
        try {
            directory.mkdirs(); partial.delete(); ready.delete(); readyHash = null
            val checksums = downloadClient.checksums(release.checksums)
            release.checksums.digest?.let { expected -> val actual = MessageDigest.getInstance("SHA-256").digest(checksums.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }; if (actual != expected) throw UpdateFailure("checksum_mismatch") }
            val expected = UpdatePolicy.checksum(checksums, release.apk.name)
            if (release.apk.digest != null && release.apk.digest != expected) throw UpdateFailure("checksum_mismatch")
            var lastProgress = 0L
            downloadClient.download(release.apk, partial) { bytes, total ->
                val now = System.currentTimeMillis()
                if (now - lastProgress > 200 || bytes == total) { lastProgress = now; mutable.value = mutable.value.copy(downloaded = bytes, total = total); progress(bytes, total) }
            }
            downloadClient.ensureActive(); mutable.value = mutable.value.copy(phase = UpdatePhase.Verifying)
            if (UpdatePolicy.hash(partial) != expected) throw UpdateFailure("checksum_mismatch")
            UpdatePolicy.verifyPackage(ApkVerifier.archive(context, partial), ApkVerifier.installed(context), release)
            downloadClient.ensureActive()
            if (!partial.renameTo(ready)) throw UpdateFailure("storage_failed")
            readyHash = expected; mutable.value = mutable.value.copy(phase = UpdatePhase.Ready, message = AppLanguage.string(R.string.app_upd_ready_confirm_install))
        } catch (_: CancellationException) { partial.delete(); mutable.value = mutable.value.copy(phase = UpdatePhase.Cancelled, message = AppLanguage.string(R.string.app_upd_download_cancelled)); throw CancellationException() }
        catch (error: Exception) { partial.delete(); ready.delete(); readyHash = null
            val cancelled = downloadClient.wasCancelled() || error is UpdateFailure && error.reason == "cancelled"
            mutable.value = mutable.value.copy(phase = if (cancelled) UpdatePhase.Cancelled else UpdatePhase.Error, message = if (cancelled) AppLanguage.string(R.string.app_upd_download_cancelled) else updateMessage(error))
        }
        finally { downloading = false }
    }
    @Synchronized fun cancelDownload() {
        if (requested == null && !downloading) return
        requested = null; downloadClient.cancel()
        mutable.value = mutable.value.copy(phase = if (downloading) mutable.value.phase else UpdatePhase.Cancelled,
            message = if (downloading) AppLanguage.string(R.string.app_upd_cancelling_download) else AppLanguage.string(R.string.app_upd_download_cancelled), prompt = false)
    }
    suspend fun installationFile(): File = withContext(Dispatchers.IO) {
        val release = mutable.value.release ?: throw UpdateFailure("download_invalid")
        if (mutable.value.phase != UpdatePhase.Ready || !ready.isFile || readyHash == null || UpdatePolicy.hash(ready) != readyHash) throw UpdateFailure("checksum_mismatch")
        UpdatePolicy.verifyPackage(ApkVerifier.archive(context, ready), ApkVerifier.installed(context), release)
        ready
    }
    fun report(error: Exception) { mutable.value = mutable.value.copy(message = updateMessage(error)) }
    companion object {
        private const val CHECK_INTERVAL = 12L * 60 * 60 * 1000
        private const val CACHE_TTL = 7L * 24 * 60 * 60 * 1000
        @Volatile private var instance: AppUpdater? = null
        fun get(context: Context): AppUpdater = instance ?: synchronized(this) { instance ?: AppUpdater(context.applicationContext).also { instance = it } }
    }
}
fun updateMessage(error: Exception): String = if (error is java.io.IOException) AppLanguage.string(R.string.app_upd_io_error) else when ((error as? UpdateFailure)?.reason) {
    "cancelled" -> AppLanguage.string(R.string.app_upd_download_cancelled)
    "github_rate_limit" -> AppLanguage.string(R.string.app_upd_rate_limited)
    "network_failed", "github_unavailable" -> AppLanguage.string(R.string.app_upd_github_unreachable)
    "asset_missing" -> AppLanguage.string(R.string.app_upd_asset_missing)
    "checksum_missing", "checksum_mismatch" -> AppLanguage.string(R.string.app_upd_checksum_mismatch)
    "package_mismatch", "signature_mismatch" -> AppLanguage.string(R.string.app_upd_signature_mismatch)
    "version_not_newer", "version_mismatch" -> AppLanguage.string(R.string.app_upd_version_invalid)
    "unsafe_download_url" -> AppLanguage.string(R.string.app_upd_untrusted_url)
    "storage_failed" -> AppLanguage.string(R.string.app_upd_storage_failed)
    else -> AppLanguage.string(R.string.app_upd_generic_error)
}
