package com.amine.app.assistant

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** بطاقة تشغيل المساعد الصوتي «يا أمين» وصلاحياته. */
@Composable
fun AssistantCard(autoStartTick: Int = 0) {
    val context = LocalContext.current
    val running by AssistantService.running.collectAsStateWithLifecycle()
    val status by AssistantService.status.collectAsStateWithLifecycle()
    val heard by AssistantService.lastHeard.collectAsStateWithLifecycle()
    val voiceNote by AssistantService.voiceNote.collectAsStateWithLifecycle()
    var micGranted by remember { mutableStateOf(false) }
    var overlayGranted by remember { mutableStateOf(false) }
    var accessibilityOn by remember { mutableStateOf(false) }

    LifecycleResumeEffect(Unit) {
        micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        overlayGranted = Settings.canDrawOverlays(context)
        accessibilityOn = isAccessibilityEnabled(context)
        onPauseOrDispose { }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (granted) AssistantService.start(context)
    }

    // يعمل بعد حفظ مفتاح الـ API: يشغّل المساعد مباشرة (ويطلب الميكروفون إن لم يُمنح).
    LaunchedEffect(autoStartTick) {
        if (autoStartTick > 0 && !running) {
            if (micGranted) AssistantService.start(context)
            else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("المساعد الصوتي «يا أمين»", style = MaterialTheme.typography.titleSmall)
            Text(
                "يعمل في الخلفية ويستمع لنداءك. قل «يا أمين» ثم طلبك، فيرد عليك بصوته " +
                    "وينفذ: فتح التطبيقات، البحث، المنبه والمؤقت، الخرائط، وأوامر الشاشة. " +
                    "يبدأ تلقائياً بعد حفظ مفتاح الـ API، ويعود وحده كلما فتحت التطبيق."
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    when {
                        running -> AssistantService.stop(context)
                        micGranted -> AssistantService.start(context)
                        else -> askMic.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            ) { Text(if (running) "⏹ إيقاف المساعد" else "🎤 تشغيل المساعد") }
            if (status.isNotBlank()) {
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
            if (running && heard.isNotBlank()) {
                Text(heard, style = MaterialTheme.typography.bodySmall)
            }
            if (voiceNote.isNotBlank()) {
                Text(voiceNote, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = {
                    val opened = runCatching {
                        context.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    }.isSuccess
                    if (!opened) {
                        runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    }
                }) { Text("فتح إعدادات النطق (تثبيت الصوت العربي)") }
            }

            HorizontalDivider()
            Text("لكي يفتح التطبيقات والشاشة مغلقة:", style = MaterialTheme.typography.labelLarge)
            if (overlayGranted) {
                Text("✅ العرض فوق التطبيقات مفعّل.")
            } else {
                Text("يمنع أندرويد فتح التطبيقات من الخلفية إلا بهذه الصلاحية.")
                OutlinedButton(onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                }) { Text("السماح بالعرض فوق التطبيقات") }
            }

            Text("للتحكم بالشاشة (رجوع، ضغط، كتابة، تمرير):", style = MaterialTheme.typography.labelLarge)
            if (accessibilityOn) {
                Text("✅ خدمة التحكم مفعّلة.")
            } else {
                Text(
                    "مطلوب لإكمال المهام داخل التطبيقات. فعّل خدمة «أمين» من إعدادات إمكانية الوصول. " +
                        "عند المهام متعددة الخطوات يقرأ نصوص الشاشة ويرسلها إلى مزود الـ API الذي ضبطته " +
                        "(دون حقول كلمات المرور)."
                )
                OutlinedButton(onClick = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                }) { Text("فتح إعدادات إمكانية الوصول") }
            }

            Text(
                "يحتاج المساعد إلى اتصال بالإنترنت ومفتاح API مضبوطاً أعلاه. " +
                    "بعد إعادة تشغيل الهاتف يحاول العودة وحده؛ إن منعه النظام يظهر إشعار «اضغط ليعود أمين».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun isAccessibilityEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    val component = ComponentName(context, AmineAccessibilityService::class.java)
    val names = listOf(component.flattenToString(), component.flattenToShortString())
    return enabled.split(':').any { entry -> names.any { it.equals(entry, ignoreCase = true) } }
}
