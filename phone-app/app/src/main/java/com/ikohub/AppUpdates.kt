package com.ikohub

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class AppRelease(
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
    val size: Long,
) {
    fun isNewerThan(installed: Int) = versionCode > installed

    companion object {
        fun parse(raw: String): AppRelease {
            val json = JSONObject(raw)
            return AppRelease(
                json.getInt("versionCode"),
                json.getString("versionName"),
                json.getString("sha256"),
                json.getLong("size"),
            ).also {
                require(it.versionCode > 0 && it.versionName.isNotBlank() && it.size > 0 &&
                    it.sha256.matches(Regex("[0-9a-fA-F]{64}"))) { "Invalid update information." }
            }
        }
    }
}

/** The file that came is not the update that was announced; the message is shown as it is. */
internal class BadUpdate(message: String) : IOException(message)

internal fun copyVerifiedApk(
    input: InputStream,
    output: OutputStream,
    release: AppRelease,
    onProgress: (Long) -> Unit,
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    while (true) {
        val count = input.read(buffer)
        if (count == -1) break
        if (count > release.size - copied) throw BadUpdate("The update has the wrong size.")
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        copied += count
        onProgress(copied)
    }
    if (copied != release.size) throw BadUpdate("The update download is incomplete.")
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    if (!actual.equals(release.sha256, ignoreCase = true)) {
        throw BadUpdate("The update arrived damaged.")
    }
}

internal data class UpdateState(
    val release: AppRelease? = null,
    val checking: Boolean = false,
    val progress: Int? = null,
    val installing: Boolean = false,
    val confirmation: Intent? = null,
    val message: String? = null,
    val failed: Boolean = false,
) {
    val busy get() = checking || progress != null || installing
}

internal class UpdatesModel(private val app: Application) : AndroidViewModel(app) {
    private val state = MutableStateFlow(UpdateState())
    val updates = state.asStateFlow()
    private val installer get() = app.packageManager.packageInstaller
    private var releaseConfig: HubConfig? = null
    private var launchConfig: HubConfig? = null
    private var activeSession: Int? = null

    init {
        viewModelScope.launch {
            InstallResultReceiver.results.collect { result ->
                if (result == null || result.sessionId != activeSession) return@collect
                when (result.status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        if (result.confirmation != null) {
                            state.update { it.copy(confirmation = result.confirmation) }
                        } else {
                            attempt { installer.abandonSession(result.sessionId) }
                            finishInstall("Android did not provide an installation prompt.", failed = true)
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> finishInstall("Update installed.", failed = false)
                    PackageInstaller.STATUS_FAILURE_ABORTED -> finishInstall("Installation canceled.", failed = true)
                    else -> finishInstall(result.message ?: "Installation failed.", failed = true)
                }
            }
        }
    }

    fun checkOnLaunch(config: HubConfig) {
        if (launchConfig == config || state.value.busy) return
        launchConfig = config
        check(config, manual = false)
    }

    fun check(config: HubConfig, manual: Boolean = true) {
        if (state.value.busy) return
        state.value = UpdateState(checking = true)
        viewModelScope.launch {
            val result = attempt {
                val api = HubApi(config)
                val raw = api.execute(api.request(config.hub, "api", "app", "latest").build()) {
                    it.bodyOrThrow().string()
                }
                AppRelease.parse(raw).takeIf { it.isNewerThan(BuildConfig.VERSION_CODE) }
            }
            releaseConfig = config
            state.value = result.fold(
                onSuccess = {
                    UpdateState(release = it, message = if (manual && it == null) "You're up to date." else null)
                },
                onFailure = {
                    UpdateState(message = if (manual) "Couldn't check. Is Tailscale on?" else null,
                        failed = manual)
                },
            )
        }
    }

    fun download(config: HubConfig) {
        val release = state.value.release ?: return
        if (state.value.busy || releaseConfig != config || !app.packageManager.canRequestPackageInstalls()) return
        state.update { it.copy(progress = 0, message = null, failed = false) }
        viewModelScope.launch {
            var sessionId: Int? = null
            var committed = false
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                    setSize(release.size)
                }
                val id = installer.createSession(params)
                sessionId = id
                val api = HubApi(config)
                val request = api.request(config.hub, "api", "app", "apk").build()
                api.execute(request) { response ->
                    installer.openSession(id).use { session ->
                        session.openWrite("base.apk", 0, release.size).use { output ->
                            response.bodyOrThrow().byteStream().use { input ->
                                copyVerifiedApk(input, output, release) { copied ->
                                    val percent = (copied.toDouble() / release.size * 100).toInt()
                                    state.update { it.copy(progress = percent) }
                                }
                            }
                            session.fsync(output)
                        }
                    }
                }
                activeSession = id
                state.update { it.copy(progress = null, installing = true) }
                val callback = InstallResultReceiver.callback(app, id)
                try {
                    installer.openSession(id).use { it.commit(callback.intentSender) }
                    committed = true
                } finally {
                    if (!committed) callback.cancel()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w("Updates", "download failed", error)
                finishInstall((error as? BadUpdate)?.message ?: "The download stopped. Check the connection.", failed = true)
            } finally {
                if (!committed && sessionId != null) {
                    attempt { installer.abandonSession(sessionId) }
                }
            }
        }
    }

    fun installPermissionNeeded() {
        state.update { it.copy(message = "Allow home hub to install apps, then try again.", failed = true) }
    }

    fun confirmationShown() {
        state.update { it.copy(confirmation = null) }
    }

    fun confirmationFailed() {
        activeSession?.let { id ->
            viewModelScope.launch(Dispatchers.IO) { attempt { installer.abandonSession(id) } }
        }
        finishInstall("Android could not open the installation prompt.", failed = true)
    }

    private fun finishInstall(message: String, failed: Boolean) {
        activeSession = null
        state.update {
            it.copy(release = if (failed) it.release else null, installing = false, progress = null,
                confirmation = null, message = message, failed = failed)
        }
    }
}

internal data class InstallResult(val sessionId: Int, val status: Int, val confirmation: Intent?, val message: String?)

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        if (id < 0 || status == Int.MIN_VALUE) return
        val confirmation = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        results.value = InstallResult(id, status, confirmation,
            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) callback(context, id).cancel()
    }

    companion object {
        internal val results = MutableStateFlow<InstallResult?>(null)

        internal fun callback(context: Context, sessionId: Int): PendingIntent =
            PendingIntent.getBroadcast(context, sessionId, Intent(context, InstallResultReceiver::class.java),
                PendingIntent.FLAG_MUTABLE)
    }
}
