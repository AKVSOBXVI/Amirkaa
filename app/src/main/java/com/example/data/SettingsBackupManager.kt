package com.example.data

import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.BlurStyle
import com.example.domain.model.BlurTarget
import com.example.domain.model.PersonFilter
import com.example.domain.model.PowerProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Local portable JSON profile representing user-selected Shield, Media Mode,
 * Live Stream per-app permissions, and independent auditor thresholds so they
 * can be restored immediately after installing any new app build.
 *
 * Uses [kotlinx.serialization.json] DOM builders (no compiler plugin required).
 */
data class GhaddSettingsProfile(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val appVersionName: String = "",
    val personFilter: PersonFilter = PersonFilter.WOMEN_ONLY,
    val blurTarget: BlurTarget = BlurTarget.FULL_FACE,
    val blurStyle: BlurStyle = BlurStyle.GAUSSIAN,
    val blurIntensity: Float = 0.85f,
    val grayscaleBlur: Boolean = false,
    val powerProfile: PowerProfile = PowerProfile.BALANCED,
    val showTrackingIndicator: Boolean = false,
    val autoShieldEnabled: Boolean = false,
    val protectedPackages: Set<String> = emptySet(),
    val clonedAppIds: Set<String> = emptySet(),
    val smartLockEnabled: Boolean = false,
    val smartLockBlurOthers: Boolean = true,
    val audioGuardEnabled: Boolean = false,
    val audioSensitivity: AudioSensitivity = AudioSensitivity.MEDIUM,
    val audioActionMode: AudioActionMode = AudioActionMode.ALERT_ONLY,
    val audioVibrateOnAlert: Boolean = true,
    val femaleAuditThreshold: Float = 0.46f,
    val maleAuditThreshold: Float = 0.50f,
    val liveStreamPermittedApps: Set<String> = emptySet(),
    val liveFaceBlurEnabled: Boolean = true,
    val liveRenderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
    val showSmartLockChrome: Boolean = true
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromAppSettings(
            settings: AppSettings,
            appVersionName: String = "",
            liveFaceBlurEnabled: Boolean = true,
            liveRenderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR
        ): GhaddSettingsProfile = GhaddSettingsProfile(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            appVersionName = appVersionName,
            personFilter = settings.personFilter,
            blurTarget = settings.blurTarget,
            blurStyle = settings.blurStyle,
            blurIntensity = settings.blurIntensity.coerceIn(0.25f, 1.0f),
            grayscaleBlur = settings.grayscaleBlur,
            powerProfile = settings.powerProfile,
            showTrackingIndicator = settings.showTrackingIndicator,
            autoShieldEnabled = settings.autoShieldEnabled,
            protectedPackages = settings.protectedPackages.toSet(),
            clonedAppIds = settings.clonedAppIds.toSet(),
            smartLockEnabled = settings.smartLockEnabled,
            smartLockBlurOthers = settings.smartLockBlurOthers,
            audioGuardEnabled = settings.audioGuardEnabled,
            audioSensitivity = settings.audioSensitivity,
            audioActionMode = settings.audioActionMode,
            audioVibrateOnAlert = settings.audioVibrateOnAlert,
            femaleAuditThreshold = settings.femaleAuditThreshold.coerceIn(0.35f, 0.75f),
            maleAuditThreshold = settings.maleAuditThreshold.coerceIn(0.35f, 0.75f),
            liveStreamPermittedApps = settings.liveStreamPermittedApps.toSet(),
            liveFaceBlurEnabled = liveFaceBlurEnabled,
            liveRenderMode = liveRenderMode,
            showSmartLockChrome = settings.showSmartLockChrome
        )
    }
}

object SettingsBackupManager {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun encodeProfile(profile: GhaddSettingsProfile): String {
        val obj = buildJsonObject {
            put("schemaVersion", profile.schemaVersion)
            put("appVersionName", profile.appVersionName)
            put("personFilter", profile.personFilter.name)
            put("blurTarget", profile.blurTarget.name)
            put("blurStyle", profile.blurStyle.name)
            put("blurIntensity", profile.blurIntensity.coerceIn(0.25f, 1.0f))
            put("grayscaleBlur", profile.grayscaleBlur)
            put("powerProfile", profile.powerProfile.name)
            put("showTrackingIndicator", profile.showTrackingIndicator)
            put("autoShieldEnabled", profile.autoShieldEnabled)
            put("protectedPackages", buildJsonArray { profile.protectedPackages.sorted().forEach { add(JsonPrimitive(it)) } })
            put("clonedAppIds", buildJsonArray { profile.clonedAppIds.sorted().forEach { add(JsonPrimitive(it)) } })
            put("smartLockEnabled", profile.smartLockEnabled)
            put("smartLockBlurOthers", profile.smartLockBlurOthers)
            put("audioGuardEnabled", profile.audioGuardEnabled)
            put("audioSensitivity", profile.audioSensitivity.name)
            put("audioActionMode", profile.audioActionMode.name)
            put("audioVibrateOnAlert", profile.audioVibrateOnAlert)
            put("femaleAuditThreshold", profile.femaleAuditThreshold.coerceIn(0.35f, 0.75f))
            put("maleAuditThreshold", profile.maleAuditThreshold.coerceIn(0.35f, 0.75f))
            put("liveStreamPermittedApps", buildJsonArray { profile.liveStreamPermittedApps.sorted().forEach { add(JsonPrimitive(it)) } })
            put("liveFaceBlurEnabled", profile.liveFaceBlurEnabled)
            put("liveRenderMode", profile.liveRenderMode.name)
            put("showSmartLockChrome", profile.showSmartLockChrome)
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    fun decodeProfile(rawJson: String): Result<GhaddSettingsProfile> = runCatching {
        require(rawJson.isNotBlank()) { "ملف الإعدادات فارغ" }
        val root = json.parseToJsonElement(rawJson).jsonObject
        val schemaVersion = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull
            ?: error("صيغة ملف الإعدادات غير صالحة (schemaVersion مفقود)")
        require(schemaVersion in 1..GhaddSettingsProfile.CURRENT_SCHEMA_VERSION) {
            "إصدار ملف الإعدادات ($schemaVersion) غير مدعوم"
        }

        GhaddSettingsProfile(
            schemaVersion = schemaVersion,
            appVersionName = root.stringValue("appVersionName") ?: "",
            personFilter = root.enumValue("personFilter", PersonFilter.WOMEN_ONLY),
            blurTarget = root.enumValue("blurTarget", BlurTarget.FULL_FACE),
            blurStyle = root.enumValue("blurStyle", BlurStyle.GAUSSIAN),
            blurIntensity = (root.floatValue("blurIntensity") ?: 0.85f).coerceIn(0.25f, 1.0f),
            grayscaleBlur = root.booleanValue("grayscaleBlur") ?: false,
            powerProfile = root.enumValue("powerProfile", PowerProfile.BALANCED),
            showTrackingIndicator = root.booleanValue("showTrackingIndicator") ?: false,
            autoShieldEnabled = root.booleanValue("autoShieldEnabled") ?: false,
            protectedPackages = root.stringSetValue("protectedPackages"),
            clonedAppIds = root.stringSetValue("clonedAppIds"),
            smartLockEnabled = root.booleanValue("smartLockEnabled") ?: false,
            smartLockBlurOthers = root.booleanValue("smartLockBlurOthers") ?: true,
            audioGuardEnabled = root.booleanValue("audioGuardEnabled") ?: false,
            audioSensitivity = root.enumValue("audioSensitivity", AudioSensitivity.MEDIUM),
            audioActionMode = root.enumValue("audioActionMode", AudioActionMode.ALERT_ONLY),
            audioVibrateOnAlert = root.booleanValue("audioVibrateOnAlert") ?: true,
            femaleAuditThreshold = (root.floatValue("femaleAuditThreshold") ?: 0.46f).coerceIn(0.35f, 0.75f),
            maleAuditThreshold = (root.floatValue("maleAuditThreshold") ?: 0.50f).coerceIn(0.35f, 0.75f),
            liveStreamPermittedApps = root.stringSetValue("liveStreamPermittedApps"),
            liveFaceBlurEnabled = root.booleanValue("liveFaceBlurEnabled") ?: true,
            liveRenderMode = root.enumValue("liveRenderMode", BlurRenderMode.MEDIATOR_CONTOUR),
            showSmartLockChrome = root.booleanValue("showSmartLockChrome") ?: true
        )
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.booleanValue(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.floatValue(key: String): Float? =
        (this[key] as? JsonPrimitive)?.floatOrNull

    private fun JsonObject.stringSetValue(key: String): Set<String> {
        val arr = this[key] as? JsonArray ?: return emptySet()
        return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }.toSet()
    }

    private inline fun <reified T : Enum<T>> JsonObject.enumValue(key: String, fallback: T): T {
        val raw = stringValue(key) ?: return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }
}
