@file:OptIn(ExperimentalMaterial3Api::class)

package com.habitlair.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.habitlair.app.data.Habit
import com.habitlair.app.data.HabitType
import com.habitlair.app.data.fmtDuration
import com.habitlair.app.data.fmtNum
import kotlinx.coroutines.delay

/** Sets the exact amount (numeric habits) or minutes (timer habits) for a day. */
@Composable
fun HabitValueDialog(habit: Habit, current: Double, onSave: (Double) -> Unit, onDismiss: () -> Unit) {
    val isTimer = habit.type == HabitType.TIMER
    var text by remember { mutableStateOf(if (current > 0) fmtNum(current) else "") }
    val parsed = text.replace(',', '.').toDoubleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(habit.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    text, { text = it }, singleLine = true,
                    label = { Text(if (isTimer) "Minutes done today" else "Amount done today" + if (habit.unit.isBlank()) "" else " (${habit.unit})") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    isError = text.isNotBlank() && (parsed == null || parsed < 0)
                )
                Text(
                    (if (habit.limitMode == 1) "Limit: " else "Goal: ") + habit.progressText(),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { TextButton({ onSave(parsed ?: 0.0) }, enabled = text.isBlank() || (parsed != null && parsed >= 0)) { Text("Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

private fun Habit.progressText(): String =
    if (type == HabitType.TIMER) fmtDuration(target) else fmtNum(target) + if (unit.isBlank()) "" else " $unit"

/** A simple stopwatch for timer habits: start, pause, then add the time to today's total. */
@Composable
fun HabitTimerDialog(habit: Habit, onAdd: (Double) -> Unit, onDismiss: () -> Unit) {
    var running by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(running) {
        if (running) {
            var last = SystemClock.elapsedRealtime()
            while (true) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                elapsedMs += now - last
                last = now
            }
        }
    }
    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text(habit.name) },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(fmtDuration(elapsedMs / 60000.0), style = MaterialTheme.typography.displayMedium)
                Text(
                    (if (habit.limitMode == 1) "Limit: " else "Goal: ") + fmtDuration(habit.target),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FilledTonalButton({ running = !running }) { Text(if (running) "Pause" else if (elapsedMs > 0) "Resume" else "Start") }
            }
        },
        confirmButton = { TextButton({ onAdd(elapsedMs / 60000.0) }, enabled = elapsedMs >= 1000) { Text("Add to today") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}
