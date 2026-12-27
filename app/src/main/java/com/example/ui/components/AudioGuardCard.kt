package com.example.ui.components

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioGuardStatus
import com.example.domain.model.AudioSensitivity
import com.example.service.AudioGuardService

@Composable
fun AudioGuardCard(
    settings: AppSettings,
    onSensitivityChange: (AudioSensitivity) -> Unit,
    onActionModeChange: (AudioActionMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val status by AudioGuardService.statusFlow.collectAsStateWithLifecycle()
    val liveLevel by AudioGuardService.liveLevelFlow.collectAsStateWithLifecycle()
    val liveReason by AudioGuardService.liveReasonFlow.collectAsStateWithLifecycle()
    val isMuted by AudioGuardService.isMediaMutedFlow.collectAsStateWithLifecycle()
    val lastAlert by AudioGuardService.lastAlertFlow.collectAsStateWithLifecycle()
    var permissionDeniedMsg by remember { mutableStateOf<String?>(null) }

    fun startServiceInternal() {
        permissionDeniedMsg = null
        ContextCompat.startForegroundService(
            context,
            Intent(context, AudioGuardService::class.java).setAction(AudioGuardService.ACTION_START)
        )
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        startServiceInternal()
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startServiceInternal()
            }
        } else {
            permissionDeniedMsg = "يرجى منح إذن الميكروفون لتفعيل حارس الصوت المحلي."
        }
    }

    fun requestAndStartAudioGuard() {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startServiceInternal()
            }
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val isActive = status == AudioGuardStatus.LISTENING || status == AudioGuardStatus.ALERTING || status == AudioGuardStatus.PAUSED
    val statusLabel = when (status) {
        AudioGuardStatus.STOPPED -> "متوقف"
        AudioGuardStatus.LISTENING -> "يستمع محلياً"
        AudioGuardStatus.PAUSED -> "متوقف مؤقتاً"
        AudioGuardStatus.ALERTING -> "تنبيه نشط"
        AudioGuardStatus.ERROR -> "تعذر التشغيل"
    }

    Surface(
        modifier = modifier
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isActive) Icons.Outlined.GraphicEq else Icons.Outlined.Mic,
                        contentDescription = "حارس الصوت المحلي",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "حارس الصوت المحلي",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50.dp),
                    color = if (isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        maxLines = 1
                    )
                }
            }

            Text(
                text = "معالجة صوتية محلية 100% داخل الجهاز فقط — لا يتم تسجيل أو حفظ أو رفع أي صوت إلى أي خادم. يكتشف المقاطع الصوتية المرتفعة أو المستمرة لإرسال تنبيه واهتزاز أو كتم/إيقاف الوسائط مؤقتاً.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isActive) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { liveLevel.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(50.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surface
                    )
                    Text(
                        text = liveReason,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            lastAlert?.takeIf { isActive }?.let { alert ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = "آخر تنبيه: ${alert.reasonAr} • ${alert.actionTakenAr}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            permissionDeniedMsg?.let { msg ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            Text(
                text = "حساسية الرصد",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                AudioSensitivity.entries.forEach { sensitivity ->
                    EmeraldChoiceChip(
                        selected = settings.audioSensitivity == sensitivity,
                        label = sensitivity.displayNameAr,
                        onClick = { onSensitivityChange(sensitivity) },
                        modifier = Modifier.testTag("audio_sensitivity_${sensitivity.name.lowercase()}")
                    )
                }
            }

            Text(
                text = "الإجراء عند الرصد",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            ChipWrapRow(horizontalSpacing = 8.dp, verticalSpacing = 8.dp) {
                AudioActionMode.entries.forEach { mode ->
                    EmeraldChoiceChip(
                        selected = settings.audioActionMode == mode,
                        label = mode.displayNameAr,
                        onClick = { onActionModeChange(mode) },
                        modifier = Modifier.testTag("audio_action_${mode.name.lowercase()}")
                    )
                }
            }

            if (!isActive) {
                Button(
                    onClick = ::requestAndStartAudioGuard,
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("start_audio_guard_button")
                ) {
                    Icon(Icons.Outlined.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("تشغيل الاستماع الصوتي", fontWeight = FontWeight.Bold, maxLines = 1)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            context.startService(
                                Intent(context, AudioGuardService::class.java).setAction(AudioGuardService.ACTION_TOGGLE_PAUSE)
                            )
                        },
                        shape = RoundedCornerShape(50.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("pause_audio_guard_button")
                    ) {
                        Icon(
                            if (status == AudioGuardStatus.PAUSED) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (status == AudioGuardStatus.PAUSED) "استئناف" else "إيقاف مؤقت",
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            context.startService(
                                Intent(context, AudioGuardService::class.java).setAction(AudioGuardService.ACTION_TOGGLE_MUTE)
                            )
                        },
                        shape = RoundedCornerShape(50.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("mute_audio_guard_button")
                    ) {
                        Icon(
                            if (isMuted) Icons.Outlined.VolumeUp else Icons.Outlined.VolumeOff,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isMuted) "إلغاء الكتم" else "كتم",
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1
                        )
                    }
                }
                Button(
                    onClick = {
                        context.startService(
                            Intent(context, AudioGuardService::class.java).setAction(AudioGuardService.ACTION_STOP)
                        )
                    },
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onBackground
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("stop_audio_guard_button")
                ) {
                    Icon(Icons.Outlined.MicOff, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("إيقاف الاستماع الصوتي", maxLines = 1)
                }
            }
        }
    }
}
