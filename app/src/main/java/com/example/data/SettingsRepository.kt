package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.BlurStyle
import com.example.domain.model.BlurTarget
import com.example.domain.model.PersonFilter
import com.example.domain.model.PowerProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.ghaddSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "ghadd_settings")

class SettingsRepository(private val context: Context) {

    val settingsFlow: Flow<AppSettings> = context.ghaddSettingsDataStore.data.map { prefs ->
        AppSettings(
            personFilter = prefs[KEY_PERSON_FILTER]?.let { runCatching { PersonFilter.valueOf(it) }.getOrNull() }
                ?: PersonFilter.WOMEN_ONLY,
            blurTarget = prefs[KEY_BLUR_TARGET]?.let { runCatching { BlurTarget.valueOf(it) }.getOrNull() }
                ?: BlurTarget.FULL_FACE,
            blurStyle = prefs[KEY_BLUR_STYLE]?.let { runCatching { BlurStyle.valueOf(it) }.getOrNull() }
                ?: BlurStyle.GAUSSIAN,
            blurIntensity = (prefs[KEY_BLUR_INTENSITY] ?: 0.85f).coerceIn(0.25f, 1.0f),
            grayscaleBlur = prefs[KEY_GRAYSCALE] ?: false,
            powerProfile = prefs[KEY_POWER_PROFILE]?.let { runCatching { PowerProfile.valueOf(it) }.getOrNull() }
                ?: PowerProfile.BALANCED,
            showTrackingIndicator = prefs[KEY_TRACK_INDICATOR] ?: false,
            autoShieldEnabled = prefs[KEY_AUTO_SHIELD] ?: false,
            protectedPackages = prefs[KEY_PROTECTED_PKGS] ?: emptySet(),
            clonedAppIds = prefs[KEY_CLONED_APP_IDS] ?: emptySet(),
            photosProtected = prefs[KEY_PHOTOS_COUNT] ?: 0,
            videosProtected = prefs[KEY_VIDEOS_COUNT] ?: 0,
            elementsBlurred = prefs[KEY_ELEMENTS_COUNT] ?: 0,
            smartLockEnabled = prefs[KEY_SMART_LOCK_ENABLED] ?: false,
            smartLockBlurOthers = prefs[KEY_SMART_LOCK_BLUR_OTHERS] ?: true,
            audioGuardEnabled = prefs[KEY_AUDIO_GUARD_ENABLED] ?: false,
            audioSensitivity = prefs[KEY_AUDIO_SENSITIVITY]?.let { runCatching { AudioSensitivity.valueOf(it) }.getOrNull() }
                ?: AudioSensitivity.MEDIUM,
            audioActionMode = prefs[KEY_AUDIO_ACTION_MODE]?.let { runCatching { AudioActionMode.valueOf(it) }.getOrNull() }
                ?: AudioActionMode.ALERT_ONLY,
            audioVibrateOnAlert = prefs[KEY_AUDIO_VIBRATE] ?: true,
            femaleAuditThreshold = (prefs[KEY_FEMALE_AUDIT_THRESHOLD] ?: 0.46f).coerceIn(0.35f, 0.75f),
            maleAuditThreshold = (prefs[KEY_MALE_AUDIT_THRESHOLD] ?: 0.50f).coerceIn(0.35f, 0.75f),
            liveStreamPermittedApps = prefs[KEY_LIVE_PERMITTED_APPS] ?: emptySet(),
            showSmartLockChrome = prefs[KEY_SHOW_SMART_LOCK_CHROME] ?: true,
            defaultRenderMode = prefs[KEY_DEFAULT_RENDER_MODE]?.let { runCatching { BlurRenderMode.valueOf(it) }.getOrNull() }
                ?: BlurRenderMode.MEDIATOR_CONTOUR
        )
    }

    suspend fun updatePersonFilter(filter: PersonFilter) {
        context.ghaddSettingsDataStore.edit { it[KEY_PERSON_FILTER] = filter.name }
    }

    suspend fun updateBlurTarget(target: BlurTarget) {
        context.ghaddSettingsDataStore.edit { it[KEY_BLUR_TARGET] = target.name }
    }

    suspend fun updateBlurStyle(style: BlurStyle) {
        context.ghaddSettingsDataStore.edit { it[KEY_BLUR_STYLE] = style.name }
    }

    suspend fun updateBlurIntensity(intensity: Float) {
        context.ghaddSettingsDataStore.edit { it[KEY_BLUR_INTENSITY] = intensity.coerceIn(0.25f, 1.0f) }
    }

    suspend fun updatePowerProfile(profile: PowerProfile) {
        context.ghaddSettingsDataStore.edit { it[KEY_POWER_PROFILE] = profile.name }
    }

    suspend fun updateGrayscale(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_GRAYSCALE] = enabled }
    }

    suspend fun updateTrackingIndicator(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_TRACK_INDICATOR] = enabled }
    }

    suspend fun updateAutoShield(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_AUTO_SHIELD] = enabled }
    }

    suspend fun toggleProtectedPackage(packageName: String) {
        context.ghaddSettingsDataStore.edit { prefs ->
            val current = prefs[KEY_PROTECTED_PKGS]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(packageName)) current.remove(packageName)
            prefs[KEY_PROTECTED_PKGS] = current
        }
    }

    suspend fun toggleClonedApp(appId: String, packageName: String) {
        context.ghaddSettingsDataStore.edit { prefs ->
            val cloned = prefs[KEY_CLONED_APP_IDS]?.toMutableSet() ?: mutableSetOf()
            val protectedSet = prefs[KEY_PROTECTED_PKGS]?.toMutableSet() ?: mutableSetOf()
            if (cloned.add(appId)) {
                protectedSet.add(packageName)
                prefs[KEY_AUTO_SHIELD] = true
            } else {
                cloned.remove(appId)
                protectedSet.remove(packageName)
            }
            prefs[KEY_CLONED_APP_IDS] = cloned
            prefs[KEY_PROTECTED_PKGS] = protectedSet
        }
    }

    suspend fun incrementProtectedPhoto(elementsCount: Int) {
        context.ghaddSettingsDataStore.edit { prefs ->
            prefs[KEY_PHOTOS_COUNT] = (prefs[KEY_PHOTOS_COUNT] ?: 0) + 1
            prefs[KEY_ELEMENTS_COUNT] = (prefs[KEY_ELEMENTS_COUNT] ?: 0) + elementsCount.coerceAtLeast(0)
        }
    }

    suspend fun incrementProtectedVideo(elementsCount: Int) {
        context.ghaddSettingsDataStore.edit { prefs ->
            prefs[KEY_VIDEOS_COUNT] = (prefs[KEY_VIDEOS_COUNT] ?: 0) + 1
            prefs[KEY_ELEMENTS_COUNT] = (prefs[KEY_ELEMENTS_COUNT] ?: 0) + elementsCount.coerceAtLeast(0)
        }
    }

    suspend fun updateSmartLockEnabled(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_SMART_LOCK_ENABLED] = enabled }
    }

    suspend fun updateSmartLockBlurOthers(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_SMART_LOCK_BLUR_OTHERS] = enabled }
    }

    suspend fun updateAudioGuardEnabled(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_AUDIO_GUARD_ENABLED] = enabled }
    }

    suspend fun updateAudioSensitivity(sensitivity: AudioSensitivity) {
        context.ghaddSettingsDataStore.edit { it[KEY_AUDIO_SENSITIVITY] = sensitivity.name }
    }

    suspend fun updateAudioActionMode(mode: AudioActionMode) {
        context.ghaddSettingsDataStore.edit { it[KEY_AUDIO_ACTION_MODE] = mode.name }
    }

    suspend fun updateAudioVibrate(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_AUDIO_VIBRATE] = enabled }
    }

    suspend fun updateFemaleAuditThreshold(threshold: Float) {
        context.ghaddSettingsDataStore.edit { it[KEY_FEMALE_AUDIT_THRESHOLD] = threshold.coerceIn(0.35f, 0.75f) }
    }

    suspend fun updateMaleAuditThreshold(threshold: Float) {
        context.ghaddSettingsDataStore.edit { it[KEY_MALE_AUDIT_THRESHOLD] = threshold.coerceIn(0.35f, 0.75f) }
    }

    suspend fun setLiveStreamAppPermission(appId: String, granted: Boolean) {
        context.ghaddSettingsDataStore.edit { prefs ->
            val current = prefs[KEY_LIVE_PERMITTED_APPS]?.toMutableSet() ?: mutableSetOf()
            if (granted) current.add(appId) else current.remove(appId)
            prefs[KEY_LIVE_PERMITTED_APPS] = current
        }
    }

    suspend fun updateShowSmartLockChrome(enabled: Boolean) {
        context.ghaddSettingsDataStore.edit { it[KEY_SHOW_SMART_LOCK_CHROME] = enabled }
    }

    suspend fun updateDefaultRenderMode(mode: BlurRenderMode) {
        context.ghaddSettingsDataStore.edit { it[KEY_DEFAULT_RENDER_MODE] = mode.name }
    }

    suspend fun applyImportedProfile(profile: GhaddSettingsProfile) {
        context.ghaddSettingsDataStore.edit { prefs ->
            prefs[KEY_PERSON_FILTER] = profile.personFilter.name
            prefs[KEY_BLUR_TARGET] = profile.blurTarget.name
            prefs[KEY_BLUR_STYLE] = profile.blurStyle.name
            prefs[KEY_BLUR_INTENSITY] = profile.blurIntensity.coerceIn(0.25f, 1.0f)
            prefs[KEY_GRAYSCALE] = profile.grayscaleBlur
            prefs[KEY_POWER_PROFILE] = profile.powerProfile.name
            prefs[KEY_TRACK_INDICATOR] = profile.showTrackingIndicator
            prefs[KEY_AUTO_SHIELD] = profile.autoShieldEnabled
            prefs[KEY_PROTECTED_PKGS] = profile.protectedPackages
            prefs[KEY_CLONED_APP_IDS] = profile.clonedAppIds
            prefs[KEY_SMART_LOCK_ENABLED] = profile.smartLockEnabled
            prefs[KEY_SMART_LOCK_BLUR_OTHERS] = profile.smartLockBlurOthers
            prefs[KEY_AUDIO_GUARD_ENABLED] = profile.audioGuardEnabled
            prefs[KEY_AUDIO_SENSITIVITY] = profile.audioSensitivity.name
            prefs[KEY_AUDIO_ACTION_MODE] = profile.audioActionMode.name
            prefs[KEY_AUDIO_VIBRATE] = profile.audioVibrateOnAlert
            prefs[KEY_FEMALE_AUDIT_THRESHOLD] = profile.femaleAuditThreshold.coerceIn(0.35f, 0.75f)
            prefs[KEY_MALE_AUDIT_THRESHOLD] = profile.maleAuditThreshold.coerceIn(0.35f, 0.75f)
            prefs[KEY_LIVE_PERMITTED_APPS] = profile.liveStreamPermittedApps
            prefs[KEY_SHOW_SMART_LOCK_CHROME] = profile.showSmartLockChrome
            prefs[KEY_DEFAULT_RENDER_MODE] = profile.liveRenderMode.name
        }
    }

    companion object {
        private val KEY_PERSON_FILTER = stringPreferencesKey("person_filter")
        private val KEY_BLUR_TARGET = stringPreferencesKey("blur_target")
        private val KEY_BLUR_STYLE = stringPreferencesKey("blur_style")
        private val KEY_BLUR_INTENSITY = floatPreferencesKey("blur_intensity")
        private val KEY_GRAYSCALE = booleanPreferencesKey("grayscale_blur")
        private val KEY_POWER_PROFILE = stringPreferencesKey("power_profile")
        private val KEY_TRACK_INDICATOR = booleanPreferencesKey("tracking_indicator")
        private val KEY_AUTO_SHIELD = booleanPreferencesKey("auto_shield_enabled")
        private val KEY_PROTECTED_PKGS = stringSetPreferencesKey("protected_packages")
        private val KEY_CLONED_APP_IDS = stringSetPreferencesKey("cloned_app_ids")
        private val KEY_PHOTOS_COUNT = intPreferencesKey("photos_protected")
        private val KEY_VIDEOS_COUNT = intPreferencesKey("videos_protected")
        private val KEY_ELEMENTS_COUNT = intPreferencesKey("elements_blurred")
        private val KEY_SMART_LOCK_ENABLED = booleanPreferencesKey("smart_lock_enabled")
        private val KEY_SMART_LOCK_BLUR_OTHERS = booleanPreferencesKey("smart_lock_blur_others")
        private val KEY_AUDIO_GUARD_ENABLED = booleanPreferencesKey("audio_guard_enabled")
        private val KEY_AUDIO_SENSITIVITY = stringPreferencesKey("audio_sensitivity")
        private val KEY_AUDIO_ACTION_MODE = stringPreferencesKey("audio_action_mode")
        private val KEY_AUDIO_VIBRATE = booleanPreferencesKey("audio_vibrate_on_alert")
        private val KEY_FEMALE_AUDIT_THRESHOLD = floatPreferencesKey("female_audit_threshold")
        private val KEY_MALE_AUDIT_THRESHOLD = floatPreferencesKey("male_audit_threshold")
        private val KEY_LIVE_PERMITTED_APPS = stringSetPreferencesKey("live_stream_permitted_apps")
        private val KEY_SHOW_SMART_LOCK_CHROME = booleanPreferencesKey("show_smart_lock_chrome")
        private val KEY_DEFAULT_RENDER_MODE = stringPreferencesKey("default_render_mode")
    }
}
