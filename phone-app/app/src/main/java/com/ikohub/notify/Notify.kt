package com.ikohub.notify

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ikohub.SettingSwitch
import com.ikohub.agenda.AgendaTimeRows
import com.ikohub.ui.kit.RowPlace

/** What may buzz the phone. Each kind has its own switch in Settings. */
internal enum class NotifyCategory(val title: String, val description: String, val default: Boolean) {
    /** `MailAlerts` reads this switch. */
    Mail("Email", "New email marked important or urgent.", true),
    /** `UpdateAlerts` reads this switch. */
    Updates("Updates", "System updates are ready for the PC or the laptop, or didn't work.", true),
    /** `Agenda` reads this switch. */
    Agenda("Agenda", "Reminders for your to-dos and events.", true),
}

internal object NotifyPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("hub_alerts", Context.MODE_PRIVATE)
    private fun key(c: NotifyCategory) = "notify_${c.name}"

    fun enabled(context: Context): Set<NotifyCategory> = prefs(context).let { p ->
        NotifyCategory.entries.filter { p.getBoolean(key(it), it.default) }.toSet()
    }

    fun set(context: Context, category: NotifyCategory, on: Boolean) =
        prefs(context).edit().putBoolean(key(category), on).apply()
}

/** One switch per category, as rows of Settings. The Agenda comes last, with its two times right under it. */
@Composable
internal fun NotificationChoices() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(NotifyPrefs.enabled(context)) }
    Column {
        NotifyCategory.entries.forEachIndexed { i, category ->
            SettingSwitch(category.title, category.description, category in enabled, if (i == 0) RowPlace.First else RowPlace.Middle) { on ->
                NotifyPrefs.set(context, category, on)
                enabled = NotifyPrefs.enabled(context)
            }
        }
        AgendaTimeRows(NotifyCategory.Agenda in enabled)
    }
}
