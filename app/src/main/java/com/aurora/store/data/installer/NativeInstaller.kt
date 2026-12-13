/*
 * SPDX-FileCopyrightText: 2021 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.installer

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.util.Log
import com.aurora.extensions.TAG
import com.aurora.extensions.runOnUiThread
import com.aurora.gplayapi.model.AppFile
import com.aurora.store.BuildConfig
import com.aurora.store.R
import com.aurora.store.data.installer.base.InstallerBase
import com.aurora.store.data.model.BuildType
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.InstallerInfo
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.PathUtil
import com.aurora.store.util.Preferences
import com.aurora.store.util.Preferences.PREFERENCE_SHIZUKU_INSTALLER
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

@Singleton
class NativeInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionInstaller: SessionInstaller
) : InstallerBase(context) {

    companion object {
        const val SHIZUKU_INSTALLER_PACKAGE = "io.github.vvb2060.packageinstaller"
        private val ZIP_MIMES =
            listOf("application/zip", "application/vnd.apks", "application/octet-stream")
        private const val APK_MIME = "application/vnd.android.package-archive"

        val installerInfo: InstallerInfo
            get() = InstallerInfo(
                id = 1,
                installer = Installer.NATIVE,
                installerPackageNames = BuildType.PACKAGE_NAMES,
                title = R.string.pref_install_mode_native,
                subtitle = R.string.native_installer_subtitle,
                description = R.string.native_installer_desc
            )
    }

    /**
     * The system's install intent only accepts one APK. Split APKs and shared libraries have to
     * be handed over through a PackageInstaller session, which still ends in the system popup.
     */
    fun needsSession(download: Download): Boolean = download.sharedLibs.isNotEmpty() ||
        getFiles(download.packageName, download.versionCode).size > 1

    /** MIME type under which Shizuku Installer takes this download, or null if it can't. */
    private fun handOffType(download: Download): String? {
        if (!Preferences.getBoolean(context, PREFERENCE_SHIZUKU_INSTALLER, true)) return null
        // It installs one package at a time, so shared libraries stay with Aurora's session
        if (download.sharedLibs.isNotEmpty()) return null

        val split = needsSession(download)
        // APK_MIME last: the app may not register any archive type, yet still open one
        val types = if (split) ZIP_MIMES + APK_MIME else listOf(APK_MIME)
        // Same extension as the real file, for intent filters that match on the path
        val extension = if (split) "zip" else "apk"
        val probe =
            Uri.parse("content://${BuildConfig.APPLICATION_ID}.fileProvider/probe.$extension")
        return types.firstOrNull {
            handOffIntent(probe, it).resolveActivity(context.packageManager) != null
        }
    }

    private fun handOffIntent(uri: Uri, type: String) = Intent(Intent.ACTION_VIEW).apply {
        setPackage(SHIZUKU_INSTALLER_PACKAGE)
        setDataAndType(uri, type)
        flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
    }

    /** Whether [install] will leave a session waiting on the system popup. */
    fun waitsForSession(download: Download): Boolean =
        handOffType(download) == null && needsSession(download)

    override fun install(download: Download) {
        // Zipping splits is slow, so it must stay off the main thread
        if (Looper.myLooper() == Looper.getMainLooper()) {
            thread { route(download) }
        } else {
            route(download)
        }
    }

    private fun route(download: Download) {
        val type = handOffType(download)
        when {
            type != null -> runCatching { handOff(download, type) }
                .onFailure { postError(download.packageName, it.localizedMessage, null) }

            needsSession(download) -> sessionInstaller.install(download)

            else -> xInstall(
                getFiles(download.packageName, download.versionCode).single(),
                download.packageName
            )
        }
    }

    private fun handOff(download: Download, type: String) {
        val files = getFiles(download.packageName, download.versionCode)
        val file = files.singleOrNull() ?: zipSplits(download, files)
        val intent = handOffIntent(getUri(file), type)
        runOnUiThread {
            runCatching { context.startActivity(intent) }
                .onFailure { postError(download.packageName, it.localizedMessage, null) }
        }
    }

    /**
     * Bundles base and splits into one uncompressed "APK dump": a plain zip laid out the way
     * `pm path` names an installed app. Not named `.apks`, which means a bundletool archive
     * (with a table of contents this one lacks).
     */
    private fun zipSplits(download: Download, files: List<File>): File {
        val archive = File(
            PathUtil.getAppDownloadDir(context, download.packageName, download.versionCode),
            "${download.packageName}.zip"
        )
        val baseName = download.fileList.firstOrNull { it.type == AppFile.Type.BASE }?.name
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            files.forEach { apk ->
                val name = if (apk.name == baseName) "base.apk" else "split_${apk.name}"
                zip.putNextEntry(storedEntry(name, apk))
                apk.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return archive
    }

    /** A STORED entry has to declare its size and checksum before its data is written. */
    private fun storedEntry(name: String, file: File): ZipEntry {
        val checksum = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                checksum.update(buffer, 0, read)
            }
        }
        return ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = file.length()
            compressedSize = file.length()
            crc = checksum.value
        }
    }

    override fun cancelInstall(packageName: String) =
        sessionInstaller.cancelInstall(packageName)

    private fun xInstall(file: File, packageName: String) {
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            getUri(file)
        } else {
            Uri.fromFile(file)
        }

        @Suppress("DEPRECATION")
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, APK_MIME)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        }

        runOnUiThread {
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                // Some TV firmwares only answer to ACTION_VIEW
                runCatching { context.startActivity(intent.setAction(Intent.ACTION_VIEW)) }
                    .onFailure { postError(packageName, it.localizedMessage, null) }
            }
        }
    }
}
