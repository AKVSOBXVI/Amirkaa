package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.example.domain.model.AppSettings
import com.example.domain.model.ScreenShieldStatus
import com.example.service.ScreenShieldService
import com.example.ui.components.ChipWrapRow
import com.example.ui.components.EmeraldChoiceChip
import com.example.ui.components.GhaddScreenHeader
import com.example.ui.components.ltrToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val PRIORITY_SOCIAL_PACKAGES = listOf(
    "com.instagram.android",
    "com.zhiliaoapp.musically",
    "com.ss.android.ugc.trill",
    "com.facebook.katana",
    "com.facebook.orca",
    "com.whatsapp",
    "com.whatsapp.w4b",
    "org.telegram.messenger",
    "com.google.android.youtube",
    "com.twitter.android",
    "com.snapchat.android",
    "com.pinterest",
    "com.reddit.frontpage"
)

private val PRIORITY_SOCIAL_SET = PRIORITY_SOCIAL_PACKAGES.toSet()

private data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap?,
    val isPopularSocial: Boolean
)

private fun queryInstalledLaunchableApps(
    context: Context,
    protectedPackages: Set<String>
): List<InstalledAppItem> {
    val pm = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }
    }.getOrDefault(emptyList())

    val seen = HashSet<String>()
    val items = ArrayList<InstalledAppItem>()
    for (info in resolved) {
        val pkg = info.activityInfo?.packageName ?: continue
        if (pkg == context.packageName || !seen.add(pkg)) continue
        val label = runCatching { info.loadLabel(pm).toString().trim() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: pkg
        val iconBitmap = runCatching {
            info.loadIcon(pm).toBitmap(width = 96, height = 96).asImageBitmap()
        }.getOrNull()
        items.add(
            InstalledAppItem(
                packageName = pkg,
                label = label,
                icon = iconBitmap,
                isPopularSocial = pkg in PRIORITY_SOCIAL_SET
            )
        )
    }

    return items.sortedWith(
        compareBy<InstalledAppItem>(
            { if (it.packageName in protectedPackages) 0 else 1 },
            {
                val idx = PRIORITY_SOCIAL_PACKAGES.indexOf(it.packageName)
                if (idx >= 0) idx else Int.MAX_VALUE
            },
            { it.label.lowercase() }
        )
    )
}

private fun launchNativeApp(context: Context, packageName: String): Boolean = runCatching {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(launchIntent)
    true
}.getOrDefault(false)

@Composable
fun ProtectedAppsScreen(
    settings: AppSettings,
    shieldStatus: ScreenShieldStatus,
    onToggleProtectedPackage: (String) -> Unit,
    onToggleAutoShield: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val isRunning = shieldStatus == ScreenShieldStatus.RUNNING
    val isPaused = shieldStatus == ScreenShieldStatus.PAUSED
    var installedApps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }
    var isLoadingApps by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var filterIndex by remember { mutableIntStateOf(0) } // 0 = الكل, 1 = التواصل والوسائط, 2 = المحمية
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var pendingLaunchPkg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(context) {
        isLoadingApps = true
        installedApps = withContext(Dispatchers.IO) {
            queryInstalledLaunchableApps(context, settings.protectedPackages)
        }
        isLoadingApps = false
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val targetPkg = pendingLaunchPkg
        pendingLaunchPkg = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(context, ScreenShieldService::class.java).apply {
                action = ScreenShieldService.ACTION_START
                putExtra(ScreenShieldService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShieldService.EXTRA_RESULT_DATA, result.data)
                if (!targetPkg.isNullOrBlank()) {
                    putExtra(ScreenShieldService.EXTRA_LAUNCH_PACKAGE, targetPkg)
                }
            }
            ContextCompat.startForegroundService(context, serviceIntent)
            feedbackMessage = "تم تفعيل الدرع بالخلفية وتشغيل التطبيق الأصلي"
        } else {
            feedbackMessage = "لم يُمنح إذن التقاط الشاشة اللازم لتشغيل الدرع فوق التطبيق"
        }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val mgr = context.getSystemService(MediaProjectionManager::class.java)
            ?: return@rememberLauncherForActivityResult
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    fun activateShieldAndLaunch(app: InstalledAppItem) {
        if (app.packageName !in settings.protectedPackages) {
            onToggleProtectedPackage(app.packageName)
        }
        when {
            isRunning -> {
                val ok = launchNativeApp(context, app.packageName)
                feedbackMessage = if (ok) {
                    "تم فتح ${app.label} مع استمرار عمل الدرع في الخلفية"
                } else {
                    "تعذر فتح ${app.label} على هذا الجهاز"
                }
            }
            isPaused -> {
                context.startService(
                    Intent(context, ScreenShieldService::class.java)
                        .setAction(ScreenShieldService.ACTION_TOGGLE_PAUSE)
                )
                val ok = launchNativeApp(context, app.packageName)
                feedbackMessage = if (ok) {
                    "تم استئناف الدرع وفتح ${app.label}"
                } else {
                    "تم استئناف الدرع، لكن تعذر فتح ${app.label}"
                }
            }
            else -> {
                if (!Settings.canDrawOverlays(context)) {
                    feedbackMessage = "فعّل إذن الظهور فوق التطبيقات أولاً ثم أعد الضغط لتشغيل ${app.label}"
                    val overlayIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    context.startActivity(overlayIntent)
                    return
                }
                pendingLaunchPkg = app.packageName
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    val mgr = context.getSystemService(MediaProjectionManager::class.java) ?: return
                    projectionLauncher.launch(mgr.createScreenCaptureIntent())
                }
            }
        }
    }

    val filteredApps = remember(installedApps, searchQuery, filterIndex, settings.protectedPackages) {
        val q = searchQuery.trim().lowercase()
        installedApps.filter { item ->
            val matchesFilter = when (filterIndex) {
                1 -> item.isPopularSocial
                2 -> item.packageName in settings.protectedPackages
                else -> true
            }
            val matchesQuery = q.isEmpty() ||
                item.label.lowercase().contains(q) ||
                item.packageName.lowercase().contains(q)
            matchesFilter && matchesQuery
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(8.dp))
            GhaddScreenHeader(
                title = "التطبيقات المثبّتة",
                subtitle = "حماية حية بالخلفية فوق التطبيقات الأصلية",
                isActiveShield = isRunning
            )
        }

        // Honest Android sandbox notice explaining why native overlay protection replaces APK cloning
        item {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                                )
                            )
                        )
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                text = "مراقبة التطبيقات بالخلفية",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "المحمية: ${settings.protectedPackages.size} • طبقة واحدة ${ltrToken("(LAYER_A)")}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(
                            checked = settings.autoShieldEnabled,
                            onCheckedChange = onToggleAutoShield,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = MaterialTheme.colorScheme.primary,
                                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                                uncheckedBorderColor = MaterialTheme.colorScheme.outline
                            ),
                            modifier = Modifier.testTag("apps_autoshield_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 2.dp).size(18.dp)
                        )
                        Text(
                            text = "لا يسمح نظام أندرويد لتطبيق عادي باستنساخ تطبيقات الطرف الثالث كاملةً أو حقن الشيفرة بداخلها. لذلك يفتح «غضّ البصر» التطبيق الأصلي المثبّت مباشرة ويشغّل الدرع بالخلفية فوقه عبر ${ltrToken("MediaProjection")} وطبقة الظهور فوق التطبيقات.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Search and filter controls
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("apps_search_input"),
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "ابحث عن تطبيق مثبّت (مثل Instagram أو TikTok)",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        focusedTextColor = MaterialTheme.colorScheme.onBackground,
                        unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
                        focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )

                ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                    EmeraldChoiceChip(
                        selected = filterIndex == 0,
                        label = "الكل (${installedApps.size})",
                        onClick = { filterIndex = 0 },
                        modifier = Modifier.testTag("apps_filter_all")
                    )
                    EmeraldChoiceChip(
                        selected = filterIndex == 1,
                        label = "التواصل والوسائط",
                        onClick = { filterIndex = 1 },
                        modifier = Modifier.testTag("apps_filter_social")
                    )
                    EmeraldChoiceChip(
                        selected = filterIndex == 2,
                        label = "المحمية (${settings.protectedPackages.size})",
                        onClick = { filterIndex = 2 },
                        modifier = Modifier.testTag("apps_filter_protected")
                    )
                }
            }
        }

        feedbackMessage?.let { msg ->
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
        }

        if (isLoadingApps) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "جارٍ قراءة التطبيقات المثبّتة على الجهاز...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else if (filteredApps.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp)),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Apps,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp)
                        )
                        Text(
                            text = if (filterIndex == 2 && settings.protectedPackages.isEmpty()) {
                                "لم تُضف أي تطبيقات محمية بعد"
                            } else {
                                "لا توجد تطبيقات مطابقة للبحث"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "اضغط «الكل» لاستعراض جميع التطبيقات المثبتة فعلياً على هاتفك.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(filteredApps, key = { it.packageName }) { app ->
                val isProtected = app.packageName in settings.protectedPackages
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = if (isProtected) 1.25.dp else 1.dp,
                            color = if (isProtected) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.outline,
                            shape = RoundedCornerShape(18.dp)
                        ),
                    shape = RoundedCornerShape(18.dp),
                    color = if (isProtected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (app.icon != null) {
                                    Image(
                                        bitmap = app.icon,
                                        contentDescription = app.label,
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.Apps,
                                        contentDescription = app.label,
                                        tint = if (isProtected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = ltrToken(app.label),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = buildString {
                                        if (isProtected) append("محمي • ")
                                        else if (app.isPopularSocial) append("تواصل/وسائط • ")
                                        append(ltrToken(app.packageName))
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    onToggleProtectedPackage(app.packageName)
                                    feedbackMessage = if (!isProtected) {
                                        "تمت إضافة ${app.label} إلى قائمة التطبيقات المحمية"
                                    } else {
                                        "تمت إزالة ${app.label} من القائمة المحمية"
                                    }
                                },
                                shape = RoundedCornerShape(50.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (isProtected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                ),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("protect_toggle_${app.packageName}")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Shield,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (isProtected) "محمي" else "إضافة",
                                    maxLines = 1
                                )
                            }
                        }

                        Button(
                            onClick = { activateShieldAndLaunch(app) },
                            shape = RoundedCornerShape(50.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("launch_shield_app_${app.packageName}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "تفعيل الدرع وتشغيل التطبيق",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }
}
