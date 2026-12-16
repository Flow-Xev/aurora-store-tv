/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.oss

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request

/** GitHub's anonymous quota (60 requests an hour) is used up; try again after [resetAtMillis]. */
class OssRateLimitException(val resetAtMillis: Long) : IOException("GitHub rate limit reached")

class OssNotFoundException(url: String) : IOException("Not found: $url")

/**
 * Tiny JSON client for the GitHub and GitLab APIs. Responses are kept on disk with their ETag
 * for [DEFAULT_TTL]; after that they are revalidated with `If-None-Match`, which GitHub does not
 * count against the anonymous quota. When the quota runs out, the last good copy is served.
 */
@Singleton
class OssHttp @Inject constructor(
    @ApplicationContext context: Context,
    okHttpClient: OkHttpClient,
    private val json: Json
) {
    companion object {
        private const val TAG = "OssHttp"
        val DEFAULT_TTL: Long = TimeUnit.HOURS.toMillis(6)
    }

    // Aurora's client pins some hosts (gitlab.com among them) for its own feeds; release pages
    // and CDNs rotate certificates, so this client keeps the proxy but uses normal TLS checks.
    val client: OkHttpClient = okHttpClient.newBuilder()
        .cache(null)
        .certificatePinner(CertificatePinner.DEFAULT)
        .build()

    private val dir = File(context.cacheDir, "oss_api").apply { mkdirs() }

    @Volatile
    var rateLimitedUntil: Long = 0L
        private set

    val isRateLimited: Boolean get() = System.currentTimeMillis() < rateLimitedUntil

    @Serializable
    private data class Cached(val etag: String = "", val fetchedAt: Long = 0, val body: String = "")

    private fun fileFor(url: String): File {
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return File(dir, digest.joinToString("") { "%02x".format(it) } + ".json")
    }

    private fun read(file: File): Cached? = runCatching {
        json.decodeFromString(Cached.serializer(), file.readText())
    }.getOrNull()

    private fun write(file: File, cached: Cached) {
        runCatching { file.writeText(json.encodeToString(Cached.serializer(), cached)) }
    }

    /** Cached body of [url] regardless of age, if any. */
    fun peek(url: String): String? = read(fileFor(url))?.body

    suspend fun get(url: String, ttl: Long = DEFAULT_TTL): String = withContext(Dispatchers.IO) {
        val file = fileFor(url)
        val cached = read(file)
        val now = System.currentTimeMillis()
        val isGitHub = url.startsWith("https://api.github.com")

        if (cached != null && now - cached.fetchedAt < ttl) return@withContext cached.body
        if (isGitHub && isRateLimited) {
            return@withContext cached?.body ?: throw OssRateLimitException(rateLimitedUntil)
        }

        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "AuroraStoreTV")
        if (isGitHub) {
            builder.header("Accept", "application/vnd.github+json")
            builder.header("X-GitHub-Api-Version", "2022-11-28")
        }
        cached?.etag?.takeIf { it.isNotBlank() }?.let { builder.header("If-None-Match", it) }

        val result: String = try {
            client.newCall(builder.build()).execute().use { response ->
                val code = response.code
                when {
                    code == 304 && cached != null -> {
                        write(file, cached.copy(fetchedAt = now))
                        cached.body
                    }

                    response.isSuccessful -> {
                        val body = response.body.string()
                        write(file, Cached(response.header("ETag").orEmpty(), now, body))
                        body
                    }

                    isGitHub && (code == 429 || (code == 403 &&
                        response.header("X-RateLimit-Remaining") == "0")) -> {
                        val reset = response.header("X-RateLimit-Reset")?.toLongOrNull()
                            ?.times(1000) ?: (now + TimeUnit.HOURS.toMillis(1))
                        rateLimitedUntil = reset
                        Log.w(TAG, "GitHub rate limit reached until $reset")
                        cached?.body ?: throw OssRateLimitException(reset)
                    }

                    code == 404 -> throw OssNotFoundException(url)
                    else -> cached?.body ?: throw IOException("HTTP $code for $url")
                }
            }
        } catch (exception: OssRateLimitException) {
            throw exception
        } catch (exception: OssNotFoundException) {
            throw exception
        } catch (exception: IOException) {
            Log.w(TAG, "Request failed for $url", exception)
            cached?.body ?: throw exception
        }
        result
    }
}
