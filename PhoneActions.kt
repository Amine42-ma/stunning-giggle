package com.amine.app.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import com.amine.app.service.AppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** ينفذ أوامر المساعد على الهاتف. أي أمر فاشل يرجع ملاحظة قصيرة ينطقها المساعد. */
class PhoneActions(private val context: Context) {

    private data class Outcome(val ok: Boolean = true, val note: String? = null)

    suspend fun run(actions: List<JsonObject>): List<String> {
        val notes = mutableListOf<String>()
        for (action in actions.take(MAX_ACTIONS)) {
            val type = action.argStr("type")?.trim()?.lowercase() ?: continue
            val outcome = try {
                execute(type, action)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome(false, "تعذر تنفيذ أحد الأوامر.")
            }
            outcome.note?.let { notes += it }
            if (type != "wait" && type != "stop") {
                delay(if (type in OPENS) OPEN_DELAY_MS else STEP_DELAY_MS)
            }
        }
        return notes
    }

    private suspend fun execute(type: String, a: JsonObject): Outcome {
        return when (type) {
            "open_app" -> openApp(a.argStr("name"))
            "open_url" -> openUrl(a.argStr("url"))
            "web_search" -> a.argStr("query")
                ?.let { openUrl("https://www.google.com/search?q=" + Uri.encode(it)) }
                ?: Outcome(false)
            "open_maps" -> a.argStr("query")
                ?.let { launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(it)))) }
                ?: Outcome(false)
            "dial" -> a.argStr("number")
                ?.let { launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", it, null))) }
                ?: Outcome(false)
            "compose_sms" -> composeSms(a.argStr("number"), a.argStr("text"))
            "set_alarm" -> setAlarm(a)
            "set_timer" -> setTimer(a)
            "open_settings" -> openSettings(a.argStr("page"))
            "system" -> accessibility { it.global(a.argStr("action").orEmpty()) }
            "click" -> accessibility { it.clickText(a.argStr("text").orEmpty()) }
            "type" -> accessibility { it.typeText(a.argStr("text").orEmpty()) }
            "scroll" -> accessibility { it.scroll(a.argStr("direction") != "up") }
            "wait" -> {
                delay((a.argInt("seconds") ?: 1).coerceIn(1, 10) * 1000L)
                Outcome()
            }
            "stop" -> Outcome()
            else -> Outcome(false, "أمر غير معروف.")
        }
    }

    // ───────────────────────── فتح الشاشات والتطبيقات ─────────────────────────

    private fun launch(intent: Intent): Outcome {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            // دون هذه الصلاحية قد يمنع أندرويد فتح الشاشات والتطبيق في الخلفية بصمت.
            if (!AppState.visible && !Settings.canDrawOverlays(context)) {
                Outcome(true, OVERLAY_HINT)
            } else {
                Outcome()
            }
        } catch (e: Exception) {
            Outcome(false, "لا يوجد تطبيق يستطيع تنفيذ ذلك.")
        }
    }

    private fun openUrl(url: String?): Outcome {
        val u = url?.trim().orEmpty()
        if (!(u.startsWith("https://") || u.startsWith("http://"))) {
            return Outcome(false, "الرابط غير صالح.")
        }
        return launch(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
    }

    private fun composeSms(number: String?, text: String?): Outcome {
        if (number == null) return Outcome(false)
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null))
            .putExtra("sms_body", text.orEmpty())
        return launch(intent)
    }

    private fun setAlarm(a: JsonObject): Outcome {
        val hour = a.argInt("hour") ?: return Outcome(false)
        val minute = a.argInt("minute") ?: 0
        if (hour !in 0..23 || minute !in 0..59) return Outcome(false, "وقت المنبه غير صالح.")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, a.argStr("label").orEmpty())
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return launch(intent)
    }

    private fun setTimer(a: JsonObject): Outcome {
        val seconds = a.argInt("seconds") ?: return Outcome(false)
        if (seconds !in 1..86_400) return Outcome(false, "مدة المؤقت غير صالحة.")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, a.argStr("label").orEmpty())
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return launch(intent)
    }

    private fun openSettings(page: String?): Outcome {
        val action = when (page?.trim()?.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return launch(Intent(action))
    }

    private fun openApp(name: String?): Outcome {
        val query = name?.trim().orEmpty()
        if (query.isEmpty()) return Outcome(false)
        val pkg = findPackage(query) ?: return Outcome(false, "لم أجد تطبيقاً باسم $query.")
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Outcome(false, "لا أستطيع فتح $query.")
        return launch(intent)
    }

    private fun findPackage(query: String): String? {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(main, 0)
        val q = ArabicText.normalize(query)
        val alias = ALIASES[q]
        var best: String? = null
        var bestScore = 0
        var bestLength = Int.MAX_VALUE
        for (info in apps) {
            val label = ArabicText.normalize(info.loadLabel(pm).toString())
            if (label.isEmpty()) continue
            val score = maxOf(score(label, q), alias?.let { score(label, it) } ?: 0)
            if (score == 0) continue
            if (score > bestScore || (score == bestScore && label.length < bestLength)) {
                best = info.activityInfo.packageName
                bestScore = score
                bestLength = label.length
            }
        }
        return best
    }

    private fun score(label: String, q: String): Int = when {
        label == q -> 3
        q.length >= 3 && label.contains(q) -> 2
        label.length >= 3 && q.contains(label) -> 2
        else -> 0
    }

    // ───────────────────────── التحكم عبر إمكانية الوصول ─────────────────────────

    private fun accessibility(block: (AmineAccessibilityService) -> Boolean): Outcome {
        val service = AmineAccessibilityService.instance
            ?: return Outcome(false, "فعّل خدمة التحكم لأمين من إعدادات إمكانية الوصول أولاً.")
        return if (block(service)) Outcome() else Outcome(false, "لم أستطع تنفيذ ذلك على الشاشة.")
    }

    private companion object {
        const val MAX_ACTIONS = 8
        const val OPEN_DELAY_MS = 1500L
        const val STEP_DELAY_MS = 300L
        const val OVERLAY_HINT =
            "إن لم يفتح التطبيق، فعّل خيار العرض فوق التطبيقات لأمين من إعدادات المساعد."

        val OPENS = setOf(
            "open_app", "open_url", "web_search", "open_maps",
            "dial", "compose_sms", "open_settings", "set_alarm", "set_timer"
        )

        val ALIASES: Map<String, String> = mapOf(
            "يوتيوب" to "youtube",
            "واتساب" to "whatsapp",
            "واتس اب" to "whatsapp",
            "فيسبوك" to "facebook",
            "فيس بوك" to "facebook",
            "انستقرام" to "instagram",
            "انستغرام" to "instagram",
            "تيليجرام" to "telegram",
            "تلغرام" to "telegram",
            "تويتر" to "twitter",
            "تيك توك" to "tiktok",
            "سناب شات" to "snapchat",
            "سناب" to "snapchat",
            "كروم" to "chrome",
            "كاميرا" to "camera",
            "الكاميرا" to "camera",
            "الاعدادات" to "settings",
            "اعدادات" to "settings",
            "خرائط" to "maps",
            "الخرائط" to "maps",
            "جيميل" to "gmail",
            "الساعه" to "clock",
            "ساعه" to "clock",
            "الاله الحاسبه" to "calculator",
            "حاسبه" to "calculator",
            "المعرض" to "gallery",
            "الصور" to "photos",
            "بلاي ستور" to "play store",
            "متجر بلاي" to "play store",
            "ديسكورد" to "discord",
            "نتفلكس" to "netflix",
            "سبوتيفاي" to "spotify"
        ).mapKeys { ArabicText.normalize(it.key) }
    }
}
