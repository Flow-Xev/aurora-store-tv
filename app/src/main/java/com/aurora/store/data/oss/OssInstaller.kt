/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.content.Context
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.aurora.store.AuroraApp
import com.aurora.store.data.event.InstallerEvent
import com.aurora.store.data.installer.AppInstaller
import com.aurora.store.data.room.download.Download
import com.aurora.store.data.room.suite.ExternalApk
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.PathUtil
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Progress of one open-source download/install, keyed by [OssRef.key]. */
data class OssTask(
    val status: Status,
    val progress: Int = 0,
    val downloaded: Long = 0,
    val total: Long = 0,
    val error: OssError? = null,
    val detail: String = ""
) {
    enum class Status { DOWNLOADING, VERIFYING, INSTALLING, FAILED }

    val isActive: Boolean get() = status != Status.FAILED
}

enum class OssError {
    NETWORK,
    CHECKSUM,
    NOT_AN_APK,
    WRONG_PACKAGE,
    SIGNATURE_MISMATCH,
    DOWNGRADE,
    INSTALLER
}

/**
 * Downloads a release APK, checks it, and hands it to Aurora's installer (the same system
 * install prompt Play downloads use). Never installs over an app signed by someone else and
 * never installs anything without the system prompt.
 */
@Singleton
class OssInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: OssHttp,
    private val repository: OssRepository,
    private val appInstaller: AppInstaller
) {
    companion object {
        private const val TAG = "OssInstaller"
    }

    private val _tasks = MutableStateFlow<Map<String, OssTask>>(emptyMap())
    val tasks: StateFlow<Map<String, OssTask>> = _tasks.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val pending = ConcurrentHashMap<String, Download>()
    private val packageOfKey = ConcurrentHashMap<String, String>()

    init {
        AuroraApp.events.installerEvent.onEach { event ->
            when (event) {
                is InstallerEvent.Installed -> {
                    clearByPackage(event.packageName)
                    repository.dropUpdate(event.packageName)
                }

                is InstallerEvent.Failed -> {
                    val key = keyForPackage(event.packageName) ?: return@onEach
                    set(key, OssTask(OssTask.Status.FAILED, error = OssError.INSTALLER, detail = event.error.orEmpty()))
                }

                else -> Unit
            }
        }.launchIn(AuroraApp.scope)
    }

    private fun keyForPackage(packageName: String): String? =
        packageOfKey.entries.firstOrNull { it.value == packageName }?.key

    private fun clearByPackage(packageName: String) {
        keyForPackage(packageName)?.let { key ->
            packageOfKey.remove(key)
            pending.remove(key)
            _tasks.value = _tasks.value - key
        }
    }

    private fun set(key: String, task: OssTask?) {
        _tasks.value = if (task == null) _tasks.value - key else _tasks.value + (key to task)
    }

    fun dismiss(key: String) = set(key, null)

    fun cancel(key: String) {
        jobs.remove(key)?.cancel()
        set(key, null)
    }

    /** Shows the system install prompt again for an APK that is already downloaded. */
    fun installAgain(key: String): Boolean {
        val download = pending[key] ?: return false
        if (!download.hasDownloadedFiles(context)) return false
        set(key, OssTask(OssTask.Status.INSTALLING, progress = 100))
        runCatching { appInstaller.getPreferredInstaller().install(download) }
            .onFailure { fail(key, OssError.INSTALLER, it.message.orEmpty()) }
        return true
    }

    fun install(ref: OssRef, release: OssRelease, asset: OssAsset) {
        val key = ref.key
        if (jobs[key]?.isActive == true) return
        set(key, OssTask(OssTask.Status.DOWNLOADING, total = asset.size))
        jobs[key] = AuroraApp.scope.launch(Dispatchers.IO) {
            runCatching { run(ref, release, asset) }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) return@onFailure
                Log.e(TAG, "Install of ${ref.repo} failed", it)
                set(key, OssTask(OssTask.Status.FAILED, error = OssError.NETWORK, detail = it.message.orEmpty()))
            }
            jobs.remove(key)
        }
    }

    private suspend fun run(ref: OssRef, release: OssRelease, asset: OssAsset) {
        val key = ref.key
        val workDir = File(context.cacheDir, "oss_downloads").apply { mkdirs() }
        val part = File(workDir, key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".apk.part")
        part.delete()

        download(key, asset, part)

        set(key, OssTask(OssTask.Status.VERIFYING, progress = 100))
        asset.sha256?.let { expected ->
            if (!sha256(part).equals(expected, ignoreCase = true)) {
                part.delete()
                fail(key, OssError.CHECKSUM)
                return
            }
        }

        val (info, archiveSigners) = OssSignatures.archive(context, part.absolutePath)
        if (info == null) {
            part.delete()
            fail(key, OssError.NOT_AN_APK)
            return
        }
        val packageName = info.packageName
        if (ref.packageName != null && ref.packageName != packageName) {
            part.delete()
            fail(key, OssError.WRONG_PACKAGE, "${ref.packageName} ≠ $packageName")
            return
        }

        if (PackageUtil.isInstalled(context, packageName)) {
            val installedSigners = OssSignatures.installed(context, packageName)
            if (installedSigners.isNotEmpty() && archiveSigners.isNotEmpty() &&
                installedSigners.none { it in archiveSigners }
            ) {
                part.delete()
                fail(key, OssError.SIGNATURE_MISMATCH)
                return
            }
            val installedCode = PackageUtil.getInstalledVersionCode(context, packageName)
            if (installedCode > PackageInfoCompat.getLongVersionCode(info)) {
                part.delete()
                fail(key, OssError.DOWNGRADE)
                return
            }
        }

        val versionCode = PackageInfoCompat.getLongVersionCode(info)
        val dir = PathUtil.getAppDownloadDir(context, packageName, versionCode)
        dir.deleteRecursively()
        dir.mkdirs()
        val apk = File(dir, "base.apk")
        if (!part.renameTo(apk)) {
            part.copyTo(apk, overwrite = true)
            part.delete()
        }

        if (ref.packageName == null) repository.rememberPackage(ref, packageName)
        repository.saveRecord(
            OssInstallRecord(
                packageName = packageName,
                source = ref.source,
                repo = ref.repo,
                signers = archiveSigners,
                tag = release.tag
            )
        )
        packageOfKey[key] = packageName
        set(key, OssTask(OssTask.Status.INSTALLING, progress = 100))

        val label = info.applicationInfo?.let {
            it.sourceDir = apk.absolutePath
            it.publicSourceDir = apk.absolutePath
            runCatching { context.packageManager.getApplicationLabel(it).toString() }.getOrNull()
        } ?: ref.name

        val download = Download.fromExternalApk(
            ExternalApk(
                packageName = packageName,
                versionCode = versionCode,
                versionName = info.versionName.orEmpty(),
                displayName = label,
                iconURL = ref.icon,
                developerName = ref.owner,
                fileList = emptyList()
            )
        )
        pending[key] = download
        withContext(Dispatchers.Main) {
            runCatching { appInstaller.getPreferredInstaller().install(download) }
                .onFailure { fail(key, OssError.INSTALLER, it.message.orEmpty()) }
        }
    }

    private fun fail(key: String, error: OssError, detail: String = "") {
        set(key, OssTask(OssTask.Status.FAILED, error = error, detail = detail))
    }

    private suspend fun download(key: String, asset: OssAsset, target: File) {
        val request = Request.Builder().url(asset.url)
            .header("User-Agent", "AuroraStoreTV")
            .header("Accept", "application/octet-stream")
            .build()
        http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body
            val total = body.contentLength().takeIf { it > 0 } ?: asset.size
            var downloaded = 0L
            var lastPercent = -1
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (!kotlin.coroutines.coroutineContext.isActive) {
                            throw kotlinx.coroutines.CancellationException("cancelled")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else 0
                        if (percent != lastPercent) {
                            lastPercent = percent
                            set(
                                key,
                                OssTask(
                                    OssTask.Status.DOWNLOADING,
                                    progress = percent.coerceIn(0, 100),
                                    downloaded = downloaded,
                                    total = total
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
