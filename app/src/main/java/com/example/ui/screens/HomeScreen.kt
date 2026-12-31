package com.example.ui.screens

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.R
import com.example.domain.model.AppSettings
import com.example.domain.model.PersonFilter
import com.example.domain.model.ScreenShieldStatus
import com.example.domain.model.AudioGuardStatus
import com.example.service.AudioGuardService
import com.example.service.ScreenShieldService
import com.example.ui.PhotoCropPreset
import com.example.ui.StudioUiState
import com.example.ui.components.ActiveShieldStatusIndicator
import com.example.ui.components.GhaddSegmentedTabs
import com.example.ui.components.LocalPrivacyBadge
import com.example.ui.components.ltrToken
import com.example.ui.theme.ActiveShieldRed

@Composable
fun HomeScreen(
    settings: AppSettings,
    shieldStatus: ScreenShieldStatus,
    studioState: StudioUiState,
    selectedModeIndex: Int,
    onSelectMode: (Int) -> Unit,
    onPickPhotoUri: (Uri) -> Unit,
    onPickVideoUri: (Uri) -> Unit,
    onCreateCameraUri: (Context) -> Uri?,
    onCreateVideoUri: (Context) -> Uri? = { null },
    onCropPreset: (PhotoCropPreset) -> Unit = {},
    onNotifyMessage: (String) -> Unit,
    onFilterChange: (PersonFilter) -> Unit,
    onToggleSmartLockAt: (Float, Float) -> Unit = { _, _ -> },
    onClearSmartLock: () -> Unit = {},
    onSave: () -> Unit,
    onShare: (Context) -> Unit,
    onOpenShield: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenSettings: () -> Unit,
    onPhotoCapturedUri: (Uri) -> Unit = onPickPhotoUri,
    onVideoCapturedUri: (Uri) -> Unit = onPickVideoUri,
    onDiscardCapture: () -> Unit = {},
    onContinueCapture: () -> Unit = {}
) {
    val shieldActive = shieldStatus == ScreenShieldStatus.RUNNING
    val renderMode by ScreenShieldService.renderModeFlow.collectAsStateWithLifecycle()
    val audioStatus by AudioGuardService.statusFlow.collectAsStateWithLifecycle()
    val safeModeIndex = selectedModeIndex.coerceIn(0, 1)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ghadd_official_logo),
                        contentDescription = stringResource(R.string.app_name),
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                                shape = RoundedCornerShape(12.dp)
                            )
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.app_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                LocalPrivacyBadge(isActiveShield = shieldActive)
            }
        }

        // AMOLED black & charcoal hero card; red appears strictly only on ActiveShieldStatusIndicator when running
        item {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .border(
                        width = 1.dp,
                        color = if (shieldActive) ActiveShieldRed.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outline,
                        shape = RoundedCornerShape(22.dp)
                    ),
                shape = RoundedCornerShape(22.dp),
                color = Color.Transparent
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    MaterialTheme.colorScheme.surface,
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    MaterialTheme.colorScheme.primaryContainer
                                )
                            )
                        )
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        ActiveShieldStatusIndicator(status = shieldStatus)
                        Text(
                            text = "طبقة واحدة ${ltrToken("(LAYER_A)")}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = stringResource(R.string.hero_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "التقاط وحفظ محلي • حماية بالخلفية فوق التطبيقات الأصلية",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Primary mode tabs: الوسائط / الوسيط (internal browser removed from primary flow)
        item {
            GhaddSegmentedTabs(
                labels = listOf("الوسائط", "الوسيط"),
                selectedIndex = safeModeIndex,
                onSelect = onSelectMode,
                testTagPrefix = "home_mode_tab"
            )
        }

        if (safeModeIndex == 0) {
            item {
                MediaStudioPanel(
                    settings = settings,
                    state = studioState,
                    onPickPhotoUri = onPickPhotoUri,
                    onPickVideoUri = onPickVideoUri,
                    onCreateCameraUri = onCreateCameraUri,
                    onCreateVideoUri = onCreateVideoUri,
                    onCropPreset = onCropPreset,
                    onNotifyMessage = onNotifyMessage,
                    onFilterChange = onFilterChange,
                    onToggleSmartLockAt = onToggleSmartLockAt,
                    onClearSmartLock = onClearSmartLock,
                    onSave = onSave,
                    onShare = onShare,
                    onPhotoCapturedUri = onPhotoCapturedUri,
                    onVideoCapturedUri = onVideoCapturedUri,
                    onDiscardCapture = onDiscardCapture,
                    onContinueCapture = onContinueCapture
                )
            }
        } else {
            item {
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
                        Text(
                            text = "الحماية بالخلفية فوق التطبيقات الأصلية",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "النمط الحالي للدرع: ${if (renderMode == BlurRenderMode.SHIELD_BOX) "الدرع (مربع ضبابي طبيعي)" else "الوسيط (قناع بيضاوي/عضوي)"} • حارس الصوت: ${when (audioStatus) {
                                AudioGuardStatus.LISTENING -> "يستمع محلياً"
                                AudioGuardStatus.ALERTING -> "تنبيه نشط"
                                AudioGuardStatus.PAUSED -> "متوقف مؤقتاً"
                                AudioGuardStatus.ERROR -> "تعذر"
                                AudioGuardStatus.STOPPED -> "متوقف"
                            }}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = onOpenApps,
                            shape = RoundedCornerShape(50.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("home_open_apps_primary_btn")
                        ) {
                            Icon(Icons.Outlined.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("اختيار تطبيق وتفعيل الدرع", fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }
            item {
                ActionCard(
                    title = "إدارة درع الشاشة",
                    subtitle = "تبديل النمط المباشر وإيقاف أو استئناف الحماية",
                    icon = Icons.Outlined.Shield,
                    testTag = "home_open_shield_btn",
                    onClick = onOpenShield
                )
            }
            item {
                ActionCard(
                    title = "التطبيقات المحمية",
                    subtitle = "إدارة ${settings.protectedPackages.size} تطبيق مثبّت ومراقب بالخلفية",
                    icon = Icons.Outlined.Apps,
                    testTag = "home_open_apps_btn",
                    onClick = onOpenApps
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.stats_photos_label),
                    value = settings.photosProtected.toString()
                )
                StatCard(
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.stats_people_label),
                    value = settings.elementsBlurred.toString()
                )
            }
        }

        item {
            ActionCard(
                title = "إعدادات التوافق",
                subtitle = "الفلاتر، النمط، ${ltrToken("(Usage Access)")}",
                icon = Icons.Outlined.Settings,
                testTag = "home_open_settings_btn",
                onClick = onOpenSettings
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatCard(modifier: Modifier, label: String, value: String) {
    Surface(
        modifier = modifier.border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
            .clip(RoundedCornerShape(20.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
