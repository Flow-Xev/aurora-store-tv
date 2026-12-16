/*
 * SPDX-FileCopyrightText: 2021 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.providers

import android.content.Context
import android.util.Log
import androidx.core.app.LocaleManagerCompat
import com.aurora.extensions.TAG
import com.aurora.extensions.isHuawei
import com.aurora.extensions.toast
import com.aurora.extensions.withPlayRegion
import com.aurora.gplayapi.android.NativeDeviceProperties
import com.aurora.gplayapi.device.DeviceProfile
import com.aurora.gplayapi.device.DeviceRegistry
import com.aurora.store.R
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.Preferences
import com.aurora.store.util.Preferences.PREFERENCE_DOWNLOAD_SYSTEM_LANGUAGES
import com.aurora.store.util.Preferences.PREFERENCE_LANGUAGES
import com.aurora.store.util.Preferences.PREFERENCE_VENDING_VERSION
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import java.util.Properties
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json

/**
 * Provider class to work with device and locale spoofs
 */
@Singleton
class SpoofProvider @Inject constructor(
    private val json: Json,
    @ApplicationContext val context: Context
) : SpoofDeviceProvider(context) {

    companion object {
        private const val LOCALE_SPOOF_ENABLED = "LOCALE_SPOOF_ENABLED"
        private const val LOCALE_SPOOF_LANG = "LOCALE_SPOOF_LANG"
        private const val LOCALE_SPOOF_COUNTRY = "LOCALE_SPOOF_COUNTRY"

        private const val DEVICE_SPOOF_ENABLED = "DEVICE_SPOOF_ENABLED"
        private const val DEVICE_SPOOF_PROPERTIES = "DEVICE_SPOOF_PROPERTIES"

        /**
         * Gated decision 4: the live path always sends these, regardless of what GSF/Vending
         * build is actually installed. [NativeDeviceProperties] reads the real installed
         * versions - right for the device-config export flow, which wants the true values -
         * but Aurora's protocol (Finsky's User-Agent, `PsRhSigner.finskyVersion`, `AuthParams`,
         * `CheckinRequestBuilder`) has only ever been exercised against this exact vintage.
         * Sending the real installed version on the live path would announce a current Play
         * Store build while still speaking a 21.5.17-vintage protocol, a combination no real
         * Aurora install has ever sent.
         */
        private const val PINNED_GSF_VERSION = "203019037"
        private const val PINNED_VENDING_VERSION = "82151710"
        const val TV_PROFILE_FALLBACK = "TV_PROFILE_FALLBACK"
        private const val PINNED_VENDING_VERSION_STRING = "21.5.17-21 [0] [PR] 326734551"
    }

    val availableSpoofDeviceProperties get() = availableDeviceProperties
    val availableLocales: List<Locale> = Locale.getAvailableLocales()
        .map { it.withPlayRegion() }
        .filter { it.language.isNotBlank() }
        .distinct()
        .sortedBy { it.displayName }

    val deviceProperties: Properties
        get() {
            val currentProperties = if (isDeviceSpoofEnabled) {
                spoofDeviceProperties
            } else {
                nativeDeviceProperties
            }
            setVendingVersion(currentProperties)
            return currentProperties
        }

    /**
     * The running device's real properties: gplayapi-android's [NativeDeviceProperties] reading
     * plus two things that are app policy rather than device reading, so the library
     * deliberately leaves them out - the live-path GSF/Vending version pin (see
     * [PINNED_GSF_VERSION]) and, on Huawei hardware, the Pixel 7a substitution
     * ([stripHuaweiProperties]), which depends on Aurora's own [isHuawei] and chooses which
     * device to present rather than reading the one actually running.
     *
     * Returns a fresh copy of [cachedNativeDeviceProperties] each time, since callers such as
     * [setVendingVersion] write into it.
     */
    val nativeDeviceProperties: Properties
        get() = Properties().apply { putAll(cachedNativeDeviceProperties) }

    /**
     * Read once per process. [deviceProfile] backs every Play call through gplayapi's session
     * supplier, and [NativeDeviceProperties.read] enumerates every EGL config, so reading it
     * per call cost GPU-driver work on each request.
     *
     * Deliberately never refreshed mid-process: gplayapi only uses the signed-in session while
     * its device fingerprint matches this profile, so a profile that moved under a running
     * process (a display-size change, a keyboard plugged in) would silently drop every call to
     * an anonymous session until restart. Frozen, the session keeps matching; the next cold
     * start sees the new profile and AuthProvider re-authenticates against it.
     */
    private val cachedNativeDeviceProperties: Properties by lazy {
        val native = NativeDeviceProperties.read(context)
        val properties = if (PackageUtil.isTv(context)) tvPhoneProfile(native) else native
        properties.setProperty("GSF.version", PINNED_GSF_VERSION)
        properties.setProperty("Vending.version", PINNED_VENDING_VERSION)
        properties.setProperty("Vending.versionString", PINNED_VENDING_VERSION_STRING)
        if (isHuawei && !PackageUtil.isTv(context)) stripHuaweiProperties(properties)
        properties
    }

    /** Play request languages, primary first; the rest are fetched as extra language splits. */
    val languages: List<Locale>
        get() {
            val stored = Preferences.getString(context, PREFERENCE_LANGUAGES)
            if (stored.isNotBlank()) {
                val tags = runCatching { json.decodeFromString<List<String>>(stored) }
                    .getOrDefault(emptyList())
                val locales = tags.map { Locale.forLanguageTag(it).withPlayRegion() }
                    .filter { it.language.isNotBlank() }
                if (locales.isNotEmpty()) return locales.distinct()
            }
            return defaultLanguages()
        }

    fun setLanguages(locales: List<Locale>) {
        Preferences.putString(
            context,
            PREFERENCE_LANGUAGES,
            json.encodeToString(locales.map { it.toLanguageTag() })
        )
    }

    // What the user had before the language list existed: a spoofed locale, else the device
    // language, plus every system language when "Download all my languages" was on
    private fun defaultLanguages(): List<Locale> {
        val primary = if (Preferences.getBoolean(context, LOCALE_SPOOF_ENABLED)) {
            spoofLocale
        } else {
            Locale.getDefault()
        }.withPlayRegion()
        if (!Preferences.getBoolean(context, PREFERENCE_DOWNLOAD_SYSTEM_LANGUAGES)) {
            return listOf(primary)
        }
        val configured = LocaleManagerCompat.getSystemLocales(context)
        val system = (0 until configured.size())
            .mapNotNull { configured[it] }
            .filter { it.language.isNotBlank() }
            .map { it.withPlayRegion() }
        return (listOf(primary) + system).distinctBy { it.language }
    }

    val locale: Locale
        get() = languages.first()

    val additionalLocales: List<Locale>
        get() = languages.drop(1).filter {
            it.language != locale.language
        }.distinctBy { it.language }

    /**
     * [deviceProperties] as a v4 [DeviceProfile] - what `PlayClientModule`'s `PlaySessions`
     * and `AuthProvider` build sessions against.
     *
     * A device config selected before gplayapi v4 validated (33 required keys, 11 numeric)
     * can fail that validation now. Rather than let an [IllegalArgumentException] break every
     * Play call, an invalid *active* spoof is disabled here so this and future calls fall back
     * to the real device, and the user is told once rather than left to wonder why Play
     * requests started failing.
     */
    fun deviceProfile(): DeviceProfile {
        val properties = deviceProperties
        return try {
            DeviceRegistry.parse(properties.getProperty("Build.PRODUCT", "spoofed"), properties)
        } catch (exception: IllegalArgumentException) {
            Log.e(TAG, "Active device spoof is invalid, disabling it", exception)
            if (isDeviceSpoofEnabled) {
                removeSpoofDeviceProperties()
                context.toast(R.string.toast_spoof_device_invalid)
            }
            DeviceRegistry.default
        }
    }

    val isDeviceSpoofEnabled: Boolean
        get() = Preferences.getBoolean(context, DEVICE_SPOOF_ENABLED)

    private val spoofLocale: Locale
        get() = Locale.Builder()
            .setLanguage(Preferences.getString(context, LOCALE_SPOOF_LANG))
            .setRegion(Preferences.getString(context, LOCALE_SPOOF_COUNTRY))
            .build()

    private val spoofDeviceProperties: Properties
        get() = json.decodeFromString<Properties>(
            Preferences.getString(context, DEVICE_SPOOF_PROPERTIES)
        )

    fun setSpoofDeviceProperties(properties: Properties) {
        Preferences.putBoolean(context, DEVICE_SPOOF_ENABLED, true)
        Preferences.putString(context, DEVICE_SPOOF_PROPERTIES, json.encodeToString(properties))
    }

    fun removeSpoofDeviceProperties() {
        Preferences.remove(context, DEVICE_SPOOF_ENABLED)
        Preferences.remove(context, DEVICE_SPOOF_PROPERTIES)
    }

    private fun setVendingVersion(currentProperties: Properties) {
        val vendingVersionIndex = Preferences.getInteger(context, PREFERENCE_VENDING_VERSION)
        if (vendingVersionIndex > 0) {
            val resources = context.resources
            val versionCodes = resources.getStringArray(R.array.pref_vending_version_codes)
            val versionStrings = resources.getStringArray(R.array.pref_vending_version)

            currentProperties.setProperty("Vending.version", versionCodes[vendingVersionIndex])
            currentProperties.setProperty(
                "Vending.versionString",
                versionStrings[vendingVersionIndex]
            )
        }
    }

    /**
     * Android TV fix: a native TV profile advertises leanback/television features and no
     * touchscreen, so Play filters out every phone-only app and details() fails with
     * "App not found" for its package name. Present the TV as a touch device instead, so the
     * full catalogue resolves. ABI, SDK level and screen stay real, so incompatible builds
     * are still filtered correctly.
     */
    /**
     * Android TV: Play serves almost nothing to a real TV identity (leanback, no touchscreen).
     * Hybrid profile: the device *identity* (Build.* fingerprint, model, GSF-facing fields)
     * comes from gplayapi's known-good phone profile, so Play accepts the session, while every
     * *compatibility* field (CPU ABIs, SDK, screen size/density/layout, GL, shared libraries,
     * hardware features) is the box's real value, so Play only offers apps that fit this TV.
     * TV-only features are swapped for touchscreen so phone apps are not hidden outright.
     */
    /**
     * Android TV: Play hides phone apps from a leanback device, so present the box as a real,
     * complete phone whose CPU ABIs and Android level the box can actually run (Aurora's own
     * advice: same architecture, same or lower API). Never mix keys from different devices:
     * a Pixel identity with a 32-bit TV ABI made Play serve nothing at all.
     */
    private fun tvPhoneProfile(native: Properties): Properties {
        fun abis(p: Properties) = p.getProperty("Platforms").orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        fun sdk(p: Properties) = p.getProperty("Build.VERSION.SDK_INT")?.toIntOrNull() ?: 0
        val nativeAbis = abis(native)
        val nativeSdk = sdk(native).takeIf { it > 0 } ?: android.os.Build.VERSION.SDK_INT
        // Self-heal: if Play served nothing to the matched profile, the details screen sets
        // TV_PROFILE_FALLBACK and restarts; then use the default phone profile with the box's
        // real ABI/SDK (known to be served by Play).
        if (Preferences.getBoolean(context, TV_PROFILE_FALLBACK)) {
            val phone = Properties().apply { putAll(DeviceRegistry.default.toProperties()) }
            listOf("Platforms", "Build.VERSION.SDK_INT").forEach { key ->
                native.getProperty(key)?.takeIf { it.isNotBlank() }?.let { phone.setProperty(key, it) }
            }
            Log.i(TAG, "TV: fallback profile ${phone.getProperty("UserReadableName")}")
            return phone
        }
        val match = DeviceRegistry.available().map { it.toProperties() }
            .filter { p ->
                val features = p.getProperty("Features").orEmpty()
                abis(p).isNotEmpty() && nativeAbis.containsAll(abis(p)) &&
                    sdk(p) in 1..nativeSdk &&
                    "android.software.leanback" !in features &&
                    "android.hardware.type.pc" !in features &&
                    "touchscreen" in features
            }
            .maxByOrNull { sdk(it) }
        if (match != null) {
            // Unmodified phone profile: mixing in TV values made Play reject the identity.
            Log.i(TAG, "TV: presenting as ${match.getProperty("UserReadableName")}")
            return match
        }
        Log.w(TAG, "TV: no matching phone profile, using native profile as touch device")
        return presentTvAsTouchDevice(Properties().apply { putAll(native) })
    }

    private fun presentTvAsTouchDevice(properties: Properties): Properties {
        val tvOnly = setOf(
            "android.software.leanback",
            "android.software.leanback_only",
            "android.hardware.type.television",
            "android.software.live_tv"
        )
        val touch = listOf(
            "android.hardware.touchscreen",
            "android.hardware.touchscreen.multitouch",
            "android.hardware.touchscreen.multitouch.distinct",
            "android.hardware.faketouch",
            "android.hardware.screen.portrait",
            "android.hardware.screen.landscape"
        )
        val features = properties.getProperty("Features").orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() && it !in tvOnly }
        properties.setProperty("Features", (features + touch).distinct().joinToString(","))
        properties.setProperty("TouchScreen", "3")
        return properties
    }

    private fun stripHuaweiProperties(properties: Properties): Properties {
        properties["Build.HARDWARE"] = "lynx"
        properties["Build.BOOTLOADER"] = "lynx-1.0-9716681"
        properties["Build.BRAND"] = "google"
        properties["Build.DEVICE"] = "lynx"
        properties["Build.MODEL"] = "Pixel 7a"
        properties["Build.MANUFACTURER"] = "Google"
        properties["Build.PRODUCT"] = "lynx"
        properties["Build.ID"] = "TQ2A.230505.002"
        return properties
    }
}
