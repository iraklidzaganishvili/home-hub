package com.ikohub.agenda

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ikohub.ui.kit.HubTextButton
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

// Android's own day and clock pickers in the app's colours. The kit has none.

/** The picker counts days in UTC whatever the phone's zone is; in local time it would be a day off. */
private fun LocalDate.pickerMs() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
private fun pickerDay(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()

/** Days before [first] can't be chosen. [clear]: a way to have no date at all. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DayDialog(day: LocalDate?, first: LocalDate, confirm: String, onClose: () -> Unit, clear: String? = null, onClear: () -> Unit = {},
    onPick: (LocalDate) -> Unit) {
    val days = remember(first) {
        object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= first.pickerMs()
            override fun isSelectableYear(year: Int) = year >= first.year
        }
    }
    val shown = day?.takeIf { it >= first }
    val state = rememberDatePickerState(shown?.pickerMs(), (shown ?: first).pickerMs(), first.year..first.year + 5, selectableDates = days)
    val colors = DatePickerDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    DatePickerDialog(onDismissRequest = onClose, colors = colors,
        confirmButton = { HubTextButton(confirm, enabled = state.selectedDateMillis != null) { state.selectedDateMillis?.let { onPick(pickerDay(it)) } } },
        dismissButton = {
            Row {
                if (clear != null) HubTextButton(clear, onClick = onClear)
                HubTextButton("Cancel", onClick = onClose)
            }
        }) {
        DatePicker(state, Modifier.verticalScroll(rememberScrollState()), colors = colors, title = null, headline = null, showModeToggle = false)
    }
}

/** [note] says what is wrong with a time, or null when it can be taken. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClockDialog(title: String, time: LocalTime, confirm: String, onClose: () -> Unit, note: (LocalTime) -> String? = { null },
    onPick: (LocalTime) -> Unit) {
    val state = rememberTimePickerState(time.hour, time.minute, is24Hour = false)
    val picked = LocalTime.of(state.hour, state.minute)
    val wrong = note(picked)
    AlertDialog(onDismissRequest = onClose, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                val c = MaterialTheme.colorScheme
                TimePicker(state, colors = TimePickerDefaults.colors(periodSelectorSelectedContainerColor = c.primaryContainer,
                    periodSelectorSelectedContentColor = c.onPrimaryContainer))
                Text(wrong ?: " ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { HubTextButton(confirm, enabled = wrong == null) { onPick(picked) } },
        dismissButton = { HubTextButton("Cancel", onClick = onClose) })
}
