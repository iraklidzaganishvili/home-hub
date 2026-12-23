package com.ikohub.agenda

import android.content.Context
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ikohub.SettingSwitch
import com.ikohub.ui.kit.HubTextButton
import com.ikohub.ui.kit.RowPlace
import java.time.LocalTime
import java.time.ZoneId
import org.json.JSONObject

/**
 * When the phone speaks up by itself, beside the reminders of each item, by its own clock wherever it is. [morning] is for
 * the [summary] and for real deadlines, which ring whatever the switch says; [evenings] is the switch of the [evening].
 */
internal data class AgendaTimes(val morning: LocalTime = LocalTime.of(8, 30), val evening: LocalTime = LocalTime.of(19, 0),
    val summary: Boolean = true, val evenings: Boolean = true) {
    fun json(): JSONObject = JSONObject().put("morning", "$morning").put("evening", "$evening").put("summary", summary).put("evenings", evenings)

    companion object {
        private const val KEY = "times"
        private fun prefs(context: Context) = context.getSharedPreferences("agenda_times", Context.MODE_PRIVATE)

        /** Throws on what [json] did not write. */
        fun parse(json: JSONObject) = AgendaTimes(LocalTime.parse(json.getString("morning")), LocalTime.parse(json.getString("evening")),
            json.getBoolean("summary"), json.getBoolean("evenings"))

        /** Never throws: every alarm waits for this. */
        fun read(context: Context): AgendaTimes =
            runCatching { prefs(context).getString(KEY, null)?.let { parse(JSONObject(it)) } }.getOrNull() ?: AgendaTimes()

        fun save(context: Context, times: AgendaTimes) = prefs(context).edit().putString(KEY, "${times.json()}").apply()
    }
}

/**
 * What still rings for this to-do beside its own reminders, a line each: "At 7:00 PM today", "At 8:30 AM on the real
 * deadline's last 3 days", or the days that are left of those.
 */
internal fun pingLines(item: AgendaItem, times: AgendaTimes, now: Long, zone: ZoneId): List<String> {
    fun day(at: Long) = dayWord(dayOf(at, zone), dayOf(now, zone)).let { if (it == "today" || it == "tomorrow") it else "on $it" }
    val evening = AgendaAlarms.eveningPing(item, times, zone)?.takeIf { it > now }
    val deadline = AgendaAlarms.deadlinePings(item, times, zone).filter { it > now }
    return listOfNotNull(evening?.let { "At ${clockText(times.evening)} ${day(it)}" }, when (deadline.size) {
        0 -> null
        3 -> "At ${clockText(times.morning)} on the real deadline's last 3 days"
        else -> "At ${clockText(times.morning)} ${deadline.joinToString(" and ", transform = ::day)}, for the real deadline"
    })
}

/** The last two rows of Settings' notification switches, each with its time. [on]: the Agenda may notify at all. */
@Composable
internal fun AgendaTimeRows(on: Boolean) {
    val context = LocalContext.current
    var times by remember { mutableStateOf(AgendaTimes.read(context)) }
    var picking by remember { mutableStateOf<Boolean?>(null) }
    fun set(new: AgendaTimes) { times = new; Agenda.retime(context, new) }
    SettingSwitch("Morning summary", "Your day in a few lines. Real deadlines ring then too in their last 3 days, also with this off.",
        times.summary, RowPlace.Middle, on, aside = { TimeButton(times.morning, on) { picking = true } }) { set(times.copy(summary = it)) }
    SettingSwitch("Evening reminder", "For a to-do due that day, unless its own reminder rings around then.",
        times.evenings, RowPlace.Last, on, aside = { TimeButton(times.evening, on && times.evenings) { picking = false } }) { set(times.copy(evenings = it)) }
    picking?.let { morning ->
        ClockDialog(if (morning) "Morning summary" else "Evening reminder", if (morning) times.morning else times.evening, "Save", onClose = { picking = null }) {
            picking = null
            set(if (morning) times.copy(morning = it) else times.copy(evening = it))
        }
    }
}

/** Its text ends where the switch above it does. */
@Composable
private fun TimeButton(time: LocalTime, enabled: Boolean, onClick: () -> Unit) =
    HubTextButton(clockText(time), Modifier.offset(x = 12.dp), enabled = enabled, onClick = onClick)
