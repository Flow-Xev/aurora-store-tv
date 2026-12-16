/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.providers

import android.content.Context
import android.util.Log
import com.aurora.gplayapi.PlayClient
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.StreamBundle
import com.aurora.gplayapi.model.StreamCluster
import com.aurora.store.util.PackageUtil
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android TV: lists come from Play's web store, which knows nothing about this device, so they
 * include apps Play will not serve to it ("No app details for package"). Ask the device-bound
 * session which of them it actually serves and hide the rest. Results are cached per process.
 * On phones nothing is filtered. If the check itself fails, the list is shown unfiltered.
 */
@Singleton
class CompatFilter @Inject constructor(
    private val playClient: PlayClient,
    @ApplicationContext private val context: Context
) {
    private val isTv by lazy { PackageUtil.isTv(context) }
    private val verdicts = ConcurrentHashMap<String, Boolean>()
    private val tvBuilds = ConcurrentHashMap<String, App>()
    private val tvMissing = ConcurrentHashMap<String, Boolean>()

    /** Swap phone apps for their TV build (YouTube -> YouTube for Android TV) when Play serves it. */
    private suspend fun preferTvBuilds(apps: List<App>): List<App> {
        val wanted = apps.mapNotNull { TvVariants.tvOf(it.packageName) }
            .filter { !tvBuilds.containsKey(it) && !tvMissing.containsKey(it) }.distinct()
        if (wanted.isNotEmpty()) {
            val got = runCatching { playClient.apps.details(wanted) }.getOrDefault(emptyList())
                .ifEmpty {
                    @Suppress("DEPRECATION")
                    runCatching { playClient.apps.fdfeBulkDetails(wanted) }.getOrDefault(emptyList())
                }
                .filter { it.packageName.isNotBlank() && it.displayName.isNotBlank() }
            got.forEach { tvBuilds[it.packageName] = it }
            wanted.filter { !tvBuilds.containsKey(it) }.forEach { tvMissing[it] = true }
        }
        val present = apps.map { it.packageName }.toSet()
        return apps.mapNotNull { app ->
            val tv = TvVariants.tvOf(app.packageName)?.let { tvBuilds[it] }
            when {
                tv == null -> app
                tv.packageName in present -> null // TV build already listed; drop the phone copy
                else -> tv
            }
        }.distinctBy { it.packageName }
    }

    suspend fun apps(apps: List<App>): List<App> {
        if (!isTv || apps.isEmpty()) return apps
        val unknown = apps.map { it.packageName }.filter { !verdicts.containsKey(it) }.distinct()
        if (unknown.isNotEmpty()) {
            try {
                unknown.chunked(50).forEach { chunk ->
                    val viaItems = playClient.apps.details(chunk).map { it.packageName }.toSet()
                    // getItems can come back empty for every app on some boxes (its signed
                    // request is rejected); /fdfe/bulkDetails is a second, independent lane.
                    @Suppress("DEPRECATION")
                    val served = viaItems.ifEmpty {
                        runCatching { playClient.apps.fdfeBulkDetails(chunk) }.getOrDefault(emptyList())
                            .filter { it.packageName.isNotBlank() && it.displayName.isNotBlank() }
                            .map { it.packageName }.toSet()
                    }
                    // An empty answer for a whole batch means the session served nothing at
                    // all (bad or stale session), not that every app is incompatible: hide
                    // nothing in that case.
                    if (served.isNotEmpty()) {
                        chunk.forEach { verdicts[it] = it in served }
                    } else {
                        Log.w("CompatFilter", "Session served none of ${chunk.size} apps, not filtering")
                    }
                }
            } catch (exception: Exception) {
                Log.w("CompatFilter", "Compatibility check failed, showing unfiltered", exception)
                return apps
            }
        }
        val kept = apps.filter { verdicts[it.packageName] != false }
        return runCatching { preferTvBuilds(kept) }.getOrDefault(kept).ifEmpty { kept }
    }

    suspend fun cluster(cluster: StreamCluster): StreamCluster =
        if (!isTv) cluster else cluster.copy(apps = apps(cluster.apps))

    suspend fun bundle(bundle: StreamBundle): StreamBundle =
        if (!isTv) bundle else bundle.copy(
            clusters = bundle.clusters.map { cluster(it) }.filter { it.apps.isNotEmpty() }
        )
}
