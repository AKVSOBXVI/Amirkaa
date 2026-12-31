package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.components.ProtectedBrowserPanel
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LiveStreamBlurScreen
import com.example.ui.screens.ProtectedAppsScreen
import com.example.ui.screens.ProtectionShieldScreen
import com.example.ui.screens.SettingsScreen

enum class AppTab(
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    HOME(R.string.nav_home, Icons.Filled.Home, Icons.Outlined.Home, "nav_home"),
    LIVE(R.string.nav_live, Icons.Filled.Videocam, Icons.Outlined.Videocam, "nav_live"),
    SHIELD(R.string.nav_shield, Icons.Filled.Shield, Icons.Outlined.Shield, "nav_shield"),
    APPS(R.string.nav_apps, Icons.Filled.Apps, Icons.Outlined.Apps, "nav_apps"),
    SETTINGS(R.string.nav_settings, Icons.Filled.Settings, Icons.Outlined.Settings, "nav_settings")
}

@Composable
fun GhaddAlBasarApp(
    viewModel: GhaddViewModel,
    initialBrowserUrl: String? = null,
    onConsumeBrowserUrl: () -> Unit = {}
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val shieldStatus by viewModel.shieldStatus.collectAsStateWithLifecycle()
    val studioState by viewModel.studioState.collectAsStateWithLifecycle()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.HOME) }
    // Primary Home mode tabs: 0 = الوسائط, 1 = الوسيط (internal browser isolated & hidden by default)
    var homeModeIndex by rememberSaveable { mutableIntStateOf(0) }
    var browserUrl by rememberSaveable { mutableStateOf("") }
    var showSecondaryBrowser by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(initialBrowserUrl) {
        if (!initialBrowserUrl.isNullOrBlank()) {
            browserUrl = initialBrowserUrl
            showSecondaryBrowser = true
            onConsumeBrowserUrl()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Column {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outline
                )
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp
                ) {
                    AppTab.entries.forEach { tab ->
                        val selected = !showSecondaryBrowser && tab == currentTab
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                showSecondaryBrowser = false
                                currentTab = tab
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = stringResource(tab.labelRes)
                                )
                            },
                            label = {
                                Text(
                                    text = stringResource(tab.labelRes),
                                    maxLines = 1
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onBackground,
                                selectedTextColor = MaterialTheme.colorScheme.onBackground,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            modifier = Modifier.testTag(tab.testTag)
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (showSecondaryBrowser && browserUrl.isNotBlank()) {
                BackHandler { showSecondaryBrowser = false }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "عارض ويب ثانوي",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        TextButton(
                            onClick = { showSecondaryBrowser = false },
                            modifier = Modifier.testTag("close_secondary_browser_btn")
                        ) {
                            Text("إغلاق")
                        }
                    }
                    ProtectedBrowserPanel(
                        initialUrl = browserUrl,
                        shieldStatus = shieldStatus,
                        onCaptureAndBlurFrame = viewModel::processAndSaveSnapshot,
                        onInvalidUrl = viewModel::notifyStudioMessage
                    )
                }
            } else {
                when (currentTab) {
                    AppTab.HOME -> HomeScreen(
                        settings = settings,
                        shieldStatus = shieldStatus,
                        studioState = studioState,
                        selectedModeIndex = homeModeIndex.coerceIn(0, 1),
                        onSelectMode = { homeModeIndex = it.coerceIn(0, 1) },
                        onPickPhotoUri = viewModel::loadAndBlurImage,
                        onPickVideoUri = viewModel::loadAndBlurVideoFrame,
                        onCreateCameraUri = viewModel::createCameraCaptureUri,
                        onCreateVideoUri = viewModel::createVideoCaptureUri,
                        onCropPreset = viewModel::cropStudioPhoto,
                        onNotifyMessage = viewModel::notifyStudioMessage,
                        onFilterChange = viewModel::setPersonFilter,
                        onToggleSmartLockAt = viewModel::toggleStudioSmartLockAt,
                        onClearSmartLock = viewModel::clearStudioSmartLock,
                        onSave = viewModel::saveBlurredToGallery,
                        onShare = viewModel::shareBlurredImage,
                        onOpenShield = { currentTab = AppTab.SHIELD },
                        onOpenApps = { currentTab = AppTab.APPS },
                        onOpenSettings = { currentTab = AppTab.SETTINGS },
                        onPhotoCapturedUri = { uri -> viewModel.loadAndBlurImage(uri, isFromCapture = true) },
                        onVideoCapturedUri = { uri -> viewModel.loadAndBlurVideoFrame(uri, isFromCapture = true) },
                        onDiscardCapture = viewModel::discardCaptureResult,
                        onContinueCapture = viewModel::confirmCaptureResult
                    )
                    AppTab.LIVE -> LiveStreamBlurScreen(
                        settings = settings,
                        onSetLiveAppPermission = viewModel::setLiveStreamAppPermission,
                        onNotifyMessage = viewModel::notifyStudioMessage
                    )
                    AppTab.SHIELD -> ProtectionShieldScreen(
                        settings = settings,
                        status = shieldStatus,
                        onTargetChange = viewModel::setBlurTarget,
                        onSmartLockEnabledChange = viewModel::setSmartLockEnabled,
                        onSmartLockBlurOthersChange = viewModel::setSmartLockBlurOthers,
                        onShowSmartLockChromeChange = viewModel::setShowSmartLockChrome,
                        onAudioSensitivityChange = viewModel::setAudioSensitivity,
                        onAudioActionModeChange = viewModel::setAudioActionMode,
                        onOpenAppsTab = { currentTab = AppTab.APPS }
                    )
                    AppTab.APPS -> ProtectedAppsScreen(
                        settings = settings,
                        shieldStatus = shieldStatus,
                        onToggleProtectedPackage = viewModel::toggleProtectedPackage,
                        onToggleAutoShield = viewModel::setAutoShield
                    )
                    AppTab.SETTINGS -> SettingsScreen(
                        settings = settings,
                        onFilterChange = viewModel::setPersonFilter,
                        onTargetChange = viewModel::setBlurTarget,
                        onStyleChange = viewModel::setBlurStyle,
                        onIntensityChange = viewModel::setBlurIntensity,
                        onGrayscaleChange = viewModel::setGrayscale,
                        onSmartLockEnabledChange = viewModel::setSmartLockEnabled,
                        onSmartLockBlurOthersChange = viewModel::setSmartLockBlurOthers,
                        onAudioSensitivityChange = viewModel::setAudioSensitivity,
                        onAudioActionModeChange = viewModel::setAudioActionMode,
                        onAudioVibrateChange = viewModel::setAudioVibrate,
                        onFemaleThresholdChange = viewModel::setFemaleAuditThreshold,
                        onMaleThresholdChange = viewModel::setMaleAuditThreshold,
                        onRenderModeChange = viewModel::setDefaultRenderMode,
                        onShowSmartLockChromeChange = viewModel::setShowSmartLockChrome,
                        onExportProfile = viewModel::exportSettingsProfileToUri,
                        onImportProfile = viewModel::importSettingsProfileFromUri
                    )
                }
            }
        }
    }
}
