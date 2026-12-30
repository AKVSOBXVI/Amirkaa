package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.BlurStyle
import com.example.domain.model.BlurTarget
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.domain.model.PersonFilter
import com.example.ui.components.AudioGuardCard
import com.example.ui.components.ChipWrapRow
import com.example.ui.components.EmeraldChoiceChip
import com.example.ui.components.GhaddSegmentedTabs
import com.example.ui.components.GhaddScreenHeader
import com.example.ui.components.ltrToken
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: AppSettings,
    onFilterChange: (PersonFilter) -> Unit,
    onTargetChange: (BlurTarget) -> Unit,
    onStyleChange: (BlurStyle) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onGrayscaleChange: (Boolean) -> Unit,
    onSmartLockEnabledChange: (Boolean) -> Unit = {},
    onSmartLockBlurOthersChange: (Boolean) -> Unit = {},
    onAudioSensitivityChange: (AudioSensitivity) -> Unit = {},
    onAudioActionModeChange: (AudioActionMode) -> Unit = {},
    onAudioVibrateChange: (Boolean) -> Unit = {},
    onFemaleThresholdChange: (Float) -> Unit = {},
    onMaleThresholdChange: (Float) -> Unit = {},
    onRenderModeChange: (BlurRenderMode) -> Unit = {},
    onShowSmartLockChromeChange: (Boolean) -> Unit = {},
    onExportProfile: (Uri, (String) -> Unit) -> Unit = { _, _ -> },
    onImportProfile: (Uri, (String) -> Unit) -> Unit = { _, _ -> }
) {
    var backupStatus by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            onExportProfile(uri) { msg -> backupStatus = msg }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onImportProfile(uri) { msg -> backupStatus = msg }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GhaddScreenHeader(
            title = "الإعدادات والتوافق",
            subtitle = "تحكم كامل في الفلاتر والحفظ المحلي"
        )

        SettingCard(title = "نمط التمويه (الوسيط / الدرع)") {
            GhaddSegmentedTabs(
                labels = listOf("الوسيط (قناع البشرة)", "الدرع (ضبابية كثيفة)"),
                selectedIndex = if (settings.defaultRenderMode == BlurRenderMode.MEDIATOR_CONTOUR) 0 else 1,
                onSelect = { idx ->
                    onRenderModeChange(
                        if (idx == 0) BlurRenderMode.MEDIATOR_CONTOUR else BlurRenderMode.SHIELD_BOX
                    )
                },
                testTagPrefix = "settings_render_mode_tab"
            )
            Text(
                text = if (settings.defaultRenderMode == BlurRenderMode.MEDIATOR_CONTOUR) {
                    "الوسيط (مرجع الصورتين الأوليين): قناع بيضاوي عضوي ناعم يتكيّف مع لون البشرة والإضاءة المنخفضة والساطعة، ويبقي الشعر والقبعة واللحية والملابس واضحة."
                } else {
                    "الدرع (مرجع الصورة الثالثة): ضبابية كاملة كثيفة جداً بحواف متدرجة ناعمة تحافظ على التدرج اللوني العام مع خيار إظهار أو إخفاء القفل الذكي."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "إظهار الخطوط والزوايا الخضراء وشارة «قفل ذكي»",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.showSmartLockChrome,
                    onCheckedChange = onShowSmartLockChromeChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("settings_smart_lock_chrome_toggle")
                )
            }
            Text(
                text = "يُحفظ الاختيار محلياً ويُصدّر/يُستورد ضمن ملف JSON، ويُطبّق التبديل فوراً دون إعادة ضبط القناع النشط.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SettingCard(title = stringResource(R.string.person_filter_title)) {
            ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                PersonFilter.entries.forEach { filter ->
                    EmeraldChoiceChip(
                        selected = settings.personFilter == filter,
                        label = filter.displayNameAr,
                        onClick = { onFilterChange(filter) },
                        modifier = Modifier.testTag("settings_filter_${filter.name.lowercase()}")
                    )
                }
            }
        }

        SettingCard(title = "التدقيق المستقل للملامح") {
            val femaleSensitivityPct = (((0.75f - settings.femaleAuditThreshold) / 0.40f) * 100f).roundToInt().coerceIn(0, 100)
            val maleSensitivityPct = (((0.75f - settings.maleAuditThreshold) / 0.40f) * 100f).roundToInt().coerceIn(0, 100)
            Text(
                text = "حساسية مدقق ملامح المرأة ($femaleSensitivityPct%) • العتبة ${ltrToken("%.2f".format(settings.femaleAuditThreshold))}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Slider(
                value = (0.75f - settings.femaleAuditThreshold).coerceIn(0f, 0.40f),
                onValueChange = { onFemaleThresholdChange((0.75f - it).coerceIn(0.35f, 0.75f)) },
                valueRange = 0f..0.40f,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier.testTag("settings_female_sensitivity_slider")
            )
            Text(
                text = "حساسية مدقق ملامح الرجل ($maleSensitivityPct%) • العتبة ${ltrToken("%.2f".format(settings.maleAuditThreshold))}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Slider(
                value = (0.75f - settings.maleAuditThreshold).coerceIn(0f, 0.40f),
                onValueChange = { onMaleThresholdChange((0.75f - it).coerceIn(0.35f, 0.75f)) },
                valueRange = 0f..0.40f,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier.testTag("settings_male_sensitivity_slider")
            )
            Text(
                text = "يعمل كل مدقق بوزن وعتبة مستقلة تماماً لمنع التباس الوجوه أو تبدّل التصنيف، مع بقاء ${ltrToken("OVERRIDE_LINGERIE_BODY = 1.0f")} مفعّلاً دائماً كأولوية قصوى.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SettingCard(title = stringResource(R.string.blur_target_title)) {
            ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                BlurTarget.entries.forEach { target ->
                    EmeraldChoiceChip(
                        selected = settings.blurTarget == target,
                        label = target.displayNameAr,
                        onClick = { onTargetChange(target) },
                        modifier = Modifier.testTag("settings_target_${target.name.lowercase()}")
                    )
                }
            }
        }

        SettingCard(title = stringResource(R.string.blur_style_title)) {
            ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                BlurStyle.entries.forEach { style ->
                    EmeraldChoiceChip(
                        selected = settings.blurStyle == style,
                        label = style.displayNameAr,
                        onClick = { onStyleChange(style) },
                        modifier = Modifier.testTag("settings_style_${style.name.lowercase()}")
                    )
                }
            }
        }

        SettingCard(title = "${stringResource(R.string.blur_intensity_title)} (${(settings.blurIntensity * 100).roundToInt()}%)") {
            Slider(
                value = settings.blurIntensity,
                onValueChange = onIntensityChange,
                valueRange = 0.25f..1.0f,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier.testTag("settings_intensity_slider")
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "تمويه أحادي اللون ${ltrToken("(Grayscale)")}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.grayscaleBlur,
                    onCheckedChange = onGrayscaleChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("settings_grayscale_switch")
                )
            }
        }

        SettingCard(title = "القفل الذكي والتمويه المتعدد") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "تفعيل «قفل ذكي» تلقائياً على الوجه الرئيسي",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.smartLockEnabled,
                    onCheckedChange = onSmartLockEnabledChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("settings_smart_lock_switch")
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "تمويه بقية الأشخاص أثناء القفل الذكي",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.smartLockBlurOthers,
                    onCheckedChange = onSmartLockBlurOthersChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("settings_smart_lock_others_switch")
                )
            }
        }

        AudioGuardCard(
            settings = settings,
            onSensitivityChange = onAudioSensitivityChange,
            onActionModeChange = onAudioActionModeChange
        )

        SettingCard(title = "تنبيه الصوت والاهتزاز") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "اهتزاز فوري عند رصد صوت مرتفع مستمر",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Switch(
                    checked = settings.audioVibrateOnAlert,
                    onCheckedChange = onAudioVibrateChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("settings_audio_vibrate_switch")
                )
            }
        }

        SettingCard(title = "حفظ واستعادة الإعدادات (JSON محلي)") {
            Text(
                text = "صدّر التطبيقات المفعّلة وأوضاع الدرع والوسيط وعتبات المدققين إلى ملف JSON محلي لاستعادتها فوراً بعد تثبيت أي إصدار جديد.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { exportLauncher.launch("ghadd_al_basar_profile.json") },
                    shape = RoundedCornerShape(50.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_export_json_btn")
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("تصدير JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_import_json_btn")
                ) {
                    Icon(Icons.Outlined.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("استيراد JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            backupStatus?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("settings_backup_status")
                )
            }
        }

        SettingCard(title = "التوافق والحفظ المحلي") {
            Text(
                text = "التقاط وحفظ محلي • إمكانية حفظ الصور والملفات المموهة مباشرة على الجهاز.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "يدعم درع الشاشة إذن الظهور فوق التطبيقات والتقاط الشاشة ${ltrToken("(MediaProjection)")} وصلاحية الوصول للاستخدام ${ltrToken("(Usage Access)")} للعمل بالخلفية فوق التطبيقات الأصلية المثبتة.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SettingCard(title = "إعلانات ${ltrToken("Unity Ads")}") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "إعلانات غير مخصصة",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1
                )
                Surface(
                    shape = RoundedCornerShape(50.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = ltrToken(stringResource(R.string.unity_ads_interstitial_placement)),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        maxLines = 1
                    )
                }
            }
            Text(
                text = "بدون أي إعلانات بانر صغيرة؛ يُعرض إعلان بيني فقط عند الإيقاف عبر ${ltrToken("(BP_Interstitial_Android)")}.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp)),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = stringResource(R.string.gender_accuracy_disclaimer),
                modifier = Modifier.padding(14.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SettingCard(title: String, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            content()
        }
    }
}
