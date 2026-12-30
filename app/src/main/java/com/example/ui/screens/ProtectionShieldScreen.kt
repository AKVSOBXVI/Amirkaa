package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockState
import com.example.R
import com.example.ads.UnityAdsManager
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.ScreenShieldStatus
import com.example.service.ScreenShieldService
import com.example.ui.components.ActiveShieldStatusIndicator
import com.example.ui.components.AudioGuardCard
import com.example.ui.components.GhaddSegmentedTabs
import com.example.ui.components.GhaddScreenHeader
import com.example.ui.components.ltrToken
import com.example.ui.theme.ActiveShieldRed

@Composable
fun ProtectionShieldScreen(
    settings: AppSettings,
    status: ScreenShieldStatus,
    onTargetChange: (com.example.domain.model.BlurTarget) -> Unit = {},
    onSmartLockEnabledChange: (Boolean) -> Unit = {},
    onSmartLockBlurOthersChange: (Boolean) -> Unit = {},
    onShowSmartLockChromeChange: (Boolean) -> Unit = {},
    onAudioSensitivityChange: (AudioSensitivity) -> Unit = {},
    onAudioActionModeChange: (AudioActionMode) -> Unit = {},
    onOpenAppsTab: () -> Unit = {}
) {
    val context = LocalContext.current
    val activity = context.findActivity()
    val isRunning = status == ScreenShieldStatus.RUNNING
    val renderMode by ScreenShieldService.renderModeFlow.collectAsStateWithLifecycle()
    val lockedTrackId by ScreenShieldService.lockedTrackIdFlow.collectAsStateWithLifecycle()
    val smartLockState by ScreenShieldService.smartLockStateFlow.collectAsStateWithLifecycle()

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(context, ScreenShieldService::class.java).apply {
                action = ScreenShieldService.ACTION_START
                putExtra(ScreenShieldService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShieldService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val mgr = context.getSystemService(MediaProjectionManager::class.java) ?: return@rememberLauncherForActivityResult
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    fun launchShield() {
        if (!Settings.canDrawOverlays(context)) {
            val overlayIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            context.startActivity(overlayIntent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val mgr = context.getSystemService(MediaProjectionManager::class.java) ?: return
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        }
    }

    fun switchRenderMode(targetMode: BlurRenderMode) {
        if (status == ScreenShieldStatus.STOPPED || status == ScreenShieldStatus.ERROR) {
            ScreenShieldService.setRenderMode(targetMode)
        } else {
            context.startService(
                Intent(context, ScreenShieldService::class.java).apply {
                    action = ScreenShieldService.ACTION_SWITCH_RENDER_MODE
                    putExtra(ScreenShieldService.EXTRA_RENDER_MODE, targetMode.name)
                }
            )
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
            title = stringResource(R.string.shield_title),
            subtitle = "حماية حية بالخلفية فوق التطبيقات",
            isActiveShield = isRunning
        )

        // Active shield card — red ONLY on the active shield icon ring/dot indicator when running
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .border(
                    width = if (isRunning) 1.25.dp else 1.dp,
                    color = if (isRunning) ActiveShieldRed.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline,
                    shape = RoundedCornerShape(22.dp)
                ),
            shape = RoundedCornerShape(22.dp),
            color = Color.Transparent
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.surface
                            )
                        )
                    )
                    .padding(20.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surface)
                            .border(
                                width = if (isRunning) 2.dp else 1.5.dp,
                                color = if (isRunning) ActiveShieldRed else MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape
                            )
                            .padding(4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ghadd_official_logo),
                            contentDescription = stringResource(R.string.app_name),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                        )
                    }
                    ActiveShieldStatusIndicator(status = status)
                    Text(
                        text = when (status) {
                            ScreenShieldStatus.RUNNING -> "الدرع نشط بطبقة واحدة مستمرة"
                            ScreenShieldStatus.PAUSED -> "درع الشاشة متوقف مؤقتاً"
                            ScreenShieldStatus.ERROR -> "تعذر تشغيل التقاط الشاشة"
                            ScreenShieldStatus.STOPPED -> "درع الشاشة متوقف"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "الفلتر: ${settings.personFilter.displayNameAr} • النمط: ${settings.blurStyle.displayNameAr}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Live Shield Box vs Mediator Facial Contour render mode toggle synced with persistent notification
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "شكل التمويه المباشر",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1
                    )
                }
                GhaddSegmentedTabs(
                    labels = listOf("الدرع (تمويه كثيف ناعم)", "الوسيط (قناع الوجه العضوي)"),
                    selectedIndex = if (renderMode == BlurRenderMode.SHIELD_BOX) 0 else 1,
                    onSelect = { idx ->
                        switchRenderMode(
                            if (idx == 0) BlurRenderMode.SHIELD_BOX else BlurRenderMode.MEDIATOR_CONTOUR
                        )
                    },
                    testTagPrefix = "shield_render_mode_tab"
                )
                Text(
                    text = if (renderMode == BlurRenderMode.SHIELD_BOX) {
                        "تمويه مربع/مستطيل ضبابي كثيف جداً بحواف ناعمة يغطي ملامح الشخص بالكامل دون إظهار تفاصيل واضحة، مع إمكانية إظهار أو إخفاء الخطوط الخضراء وشارة «قفل ذكي»."
                    } else {
                        "قناع وجه بيضاوي عضوي ناعم متدرج الحواف يتكيّف مع لون البشرة والإضاءة ويغطي ملامح الوجه فقط مع إبقاء الشعر والقبعة واللحية والملابس واضحة."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "هدف التمويه في الدرع",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                GhaddSegmentedTabs(
                    labels = listOf("الوجه الكامل", "الجسم الكامل"),
                    selectedIndex = if (settings.blurTarget == com.example.domain.model.BlurTarget.FULL_PERSON || settings.blurTarget == com.example.domain.model.BlurTarget.PERSONS_AND_FACES) 1 else 0,
                    onSelect = { idx ->
                        onTargetChange(
                            if (idx == 0) com.example.domain.model.BlurTarget.FULL_FACE
                            else com.example.domain.model.BlurTarget.FULL_PERSON
                        )
                    },
                    testTagPrefix = "shield_target_tab"
                )
            }
        }

        // Smart Lock Face Blur card
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "القفل الذكي الثابت (قفل ذكي)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1
                        )
                        Text(
                            text = when (smartLockState) {
                                SmartLockState.LOCKED -> "مثبت حالياً على الوجه #${lockedTrackId ?: "-"}"
                                SmartLockState.HOLDING_OCCLUDED -> "احتفاظ مؤقت بالوجه أثناء الانقطاع القصير"
                                SmartLockState.WAITING_TARGET -> "بانتظار رصد وجه لتثبيت القفل"
                                SmartLockState.UNLOCKED -> "يثبّت مربع تمويه ضبابي طبيعي بشارة «قفل ذكي» وزوايا تتبع"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.smartLockEnabled,
                        onCheckedChange = { enabled ->
                            onSmartLockEnabledChange(enabled)
                            if (status != ScreenShieldStatus.STOPPED && status != ScreenShieldStatus.ERROR) {
                                context.startService(
                                    Intent(context, ScreenShieldService::class.java).setAction(
                                        if (enabled) ScreenShieldService.ACTION_TOGGLE_SMART_LOCK
                                        else ScreenShieldService.ACTION_UNLOCK_SMART_LOCK
                                    )
                                )
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                            uncheckedBorderColor = MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier.testTag("shield_smart_lock_switch")
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "تمويه بقية الأشخاص عند تفعيل القفل",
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
                        modifier = Modifier.testTag("shield_smart_lock_others_switch")
                    )
                }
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
                        modifier = Modifier.testTag("shield_smart_lock_chrome_toggle")
                    )
                }
                if (smartLockState != SmartLockState.UNLOCKED && status != ScreenShieldStatus.STOPPED) {
                    OutlinedButton(
                        onClick = {
                            onSmartLockEnabledChange(false)
                            context.startService(
                                Intent(context, ScreenShieldService::class.java).setAction(ScreenShieldService.ACTION_UNLOCK_SMART_LOCK)
                            )
                        },
                        shape = RoundedCornerShape(50.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("shield_unlock_smart_lock_btn")
                    ) {
                        Text("إلغاء القفل الذكي يدوياً", color = MaterialTheme.colorScheme.onBackground)
                    }
                }
            }
        }

        if (status == ScreenShieldStatus.STOPPED || status == ScreenShieldStatus.ERROR) {
            Button(
                onClick = ::launchShield,
                shape = RoundedCornerShape(50.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("start_shield_button")
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "تشغيل درع الشاشة",
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        context.startService(
                            Intent(context, ScreenShieldService::class.java).setAction(ScreenShieldService.ACTION_TOGGLE_PAUSE)
                        )
                    },
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("pause_shield_button")
                ) {
                    Icon(
                        if (status == ScreenShieldStatus.PAUSED) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (status == ScreenShieldStatus.PAUSED) "استئناف" else "إيقاف مؤقت",
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1
                    )
                }
                Button(
                    onClick = {
                        context.startService(
                            Intent(context, ScreenShieldService::class.java).setAction(ScreenShieldService.ACTION_STOP)
                        )
                        if (activity != null) {
                            UnityAdsManager.showInterstitialIfReady(activity)
                        }
                    },
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onBackground
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("stop_shield_button")
                ) {
                    Icon(Icons.Outlined.Stop, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("إيقاف", maxLines = 1)
                }
            }
        }

        // Native-app background launch hook card replacing WebView cloning
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Apps,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "الحماية فوق التطبيقات الأصلية",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1
                    )
                }
                Text(
                    text = "لديك ${settings.protectedPackages.size} تطبيق في قائمة الحماية. افتح تبويب «التطبيقات» لاختيار أي تطبيق مثبّت فعلياً على جهازك (مثل Instagram أو TikTok أو Facebook) وتشغيله مباشرة تحت طبقة الدرع، مع إمكانية الإيقاف وتبديل النمط من الإشعار المستمر.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onOpenAppsTab,
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("shield_open_apps_btn")
                ) {
                    Icon(Icons.Outlined.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("اختيار تطبيق محمي وتشغيله", fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }

        // Optional local Audio Listener / Sound Guard
        AudioGuardCard(
            settings = settings,
            onSensitivityChange = onAudioSensitivityChange,
            onActionModeChange = onAudioActionModeChange
        )

        // Explicit local capture & save support
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp)),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "التقاط وحفظ محلي",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1
                )
                Text(
                    text = "التقاط وحفظ محلي • إمكانية حفظ الصور والملفات المموهة مباشرة على الجهاز ومشاركتها بأمان.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "يُفعّل تمويه الجسم الكامل ${ltrToken("(BlurMode.BODY)")} بكثافة 100% تلقائياً عند رصد محتوى كاشف مؤكد عبر ${ltrToken("OVERRIDE_LINGERIE_BODY")} مع قفل جلسة 60 دقيقة وحظر أي قناع عشوائي بلا هدف حقيقي.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "ملاحظة: لا يسمح أندرويد باستنساخ تطبيقات الطرف الثالث كاملةً أو حقن الشيفرة بداخلها، لذا يعتمد الدرع على إذن الظهور فوق التطبيقات و${ltrToken("MediaProjection")} فقط.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
