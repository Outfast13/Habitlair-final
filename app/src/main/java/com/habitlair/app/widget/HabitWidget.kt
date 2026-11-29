package com.habitlair.app.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextDecoration
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.habitlair.app.HabitLairApp
import com.habitlair.app.MainActivity
import com.habitlair.app.R
import com.habitlair.app.data.Dates
import com.habitlair.app.data.HabitType
import com.habitlair.app.data.isScheduled
import com.habitlair.app.data.progressLabel
import com.habitlair.app.data.step
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter

val KindKey = ActionParameters.Key<Int>("widget_kind")
val IdKey = ActionParameters.Key<Long>("widget_id")
val HabitKey = ActionParameters.Key<Long>("widget_habit")

const val KIND_HABIT = 0
const val KIND_TASK = 1
const val KIND_SUB = 2

/** One line of the widget: a habit, a task, or one item of a checklist habit. */
data class WidgetItem(
    val kind: Int, val id: Long, val habitId: Long, val title: String, val subtitle: String,
    val done: Boolean, val opensApp: Boolean = false
)

private class Palette(
    val bg: ColorProvider, val text: ColorProvider, val muted: ColorProvider,
    val accent: ColorProvider, val track: ColorProvider, val outline: ColorProvider
)

@Composable
private fun paletteFor(style: Int): Palette = when (style) {
    1 -> Palette( // Midnight
        ColorProvider(Color(0xFF0F1B2D)), ColorProvider(Color(0xFFEAF2FF)), ColorProvider(Color(0xFF9FB3CC)),
        ColorProvider(Color(0xFF4DA3FF)), ColorProvider(Color(0xFF22344D)), ColorProvider(Color(0xFF6C84A3))
    )
    2 -> Palette( // Sunrise
        ColorProvider(Color(0xFFFFF4E6)), ColorProvider(Color(0xFF3B2A1A)), ColorProvider(Color(0xFF8A6D52)),
        ColorProvider(Color(0xFFF2762E)), ColorProvider(Color(0xFFFFD9B3)), ColorProvider(Color(0xFFC9A27E))
    )
    else -> Palette( // Material You: follows the wallpaper
        GlanceTheme.colors.widgetBackground, GlanceTheme.colors.onSurface, GlanceTheme.colors.onSurfaceVariant,
        GlanceTheme.colors.primary, GlanceTheme.colors.secondaryContainer, GlanceTheme.colors.outline
    )
}

/** Shared by the three widgets; only the colour palette differs. Resizes from 2 icons wide upwards. */
abstract class BaseHabitWidget(private val style: Int) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(
        setOf(
            DpSize(110.dp, 110.dp), DpSize(110.dp, 220.dp),
            DpSize(180.dp, 140.dp), DpSize(180.dp, 260.dp), DpSize(180.dp, 380.dp),
            DpSize(260.dp, 200.dp), DpSize(260.dp, 320.dp), DpSize(260.dp, 440.dp)
        )
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val items = loadItems(context)
        val dateText = LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, MMM d"))
        provideContent { GlanceTheme { WidgetContent(context, items, dateText, paletteFor(style)) } }
    }
}

private suspend fun loadItems(context: Context): List<WidgetItem> {
    val c = (context.applicationContext as HabitLairApp).container
    val day = Dates.today()
    val doneIds = c.db.habits().doneIds(day).toSet()
    val progress = c.db.habits().allProgress().filter { it.epochDay == day }.associate { it.habitId to it.value }
    val subs = c.db.habits().allSubs().groupBy { it.habitId }
    val subDoneToday = c.db.habits().allSubDone().filter { it.epochDay == day }.map { it.subId }.toSet()
    val out = mutableListOf<WidgetItem>()
    c.db.habits().all()
        .filter { !it.archived && it.isScheduled(day) }
        .sortedWith(compareBy({ it.sortOrder }, { it.id }))
        .forEach { h ->
            val time = if (h.timeMinutes != null) " · " + Dates.fmtTime(h.timeMinutes) else ""
            val list = subs[h.id].orEmpty()
            val sub = when (h.type) {
                HabitType.NUMERIC, HabitType.TIMER -> h.progressLabel(progress[h.id] ?: 0.0) + time
                HabitType.CHECKLIST -> "Checklist " + list.count { it.id in subDoneToday } + "/" + list.size + time
                else -> "Habit$time"
            }
            // yes/no and numeric habits change right in the widget; checklist items are ticked individually; timers open the app
            out += WidgetItem(KIND_HABIT, h.id, h.id, h.name, sub, h.id in doneIds, opensApp = h.type == HabitType.TIMER || h.type == HabitType.CHECKLIST)
            if (h.type == HabitType.CHECKLIST) list.forEach { s ->
                out += WidgetItem(KIND_SUB, s.id, h.id, s.title, "", s.id in subDoneToday)
            }
        }
    c.db.tasks().all()
        .filter { it.parentId == null && it.dueEpochDay != null && (it.dueEpochDay == day || (it.dueEpochDay < day && !it.done)) }
        .sortedBy { it.sortOrder }
        .forEach { t ->
            val sub = if (t.dueEpochDay != null && t.dueEpochDay < day) "Task · overdue" else "Task · due today"
            out += WidgetItem(KIND_TASK, t.id, 0L, t.title, sub, t.done)
        }
    return out
}

class DynamicWidget : BaseHabitWidget(0)
class MidnightWidget : BaseHabitWidget(1)
class SunriseWidget : BaseHabitWidget(2)

class DynamicWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = DynamicWidget() }
class MidnightWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = MidnightWidget() }
class SunriseWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = SunriseWidget() }

suspend fun updateAllWidgets(ctx: Context) {
    for (w in listOf<GlanceAppWidget>(DynamicWidget(), MidnightWidget(), SunriseWidget())) {
        try { w.updateAll(ctx) } catch (e: Exception) { /* widget type not placed, or being removed */ }
    }
}

@Composable
private fun WidgetContent(context: Context, items: List<WidgetItem>, dateText: String, p: Palette) {
    val size = LocalSize.current
    val compact = size.width < 170.dp
    val topLevel = items.filter { it.kind != KIND_SUB }
    val total = topLevel.size
    val done = topLevel.count { it.done }
    val openApp = actionStartActivity(Intent(context, MainActivity::class.java))

    // Plain rows (no scrolling list) so every tap is handled by the widget itself; the rows that fit are shown.
    val headerH = if (compact) 56.dp else 84.dp
    val rowH = if (compact) 38.dp else 48.dp
    val maxRows = ((size.height - headerH).value / rowH.value).toInt().coerceAtLeast(1)
    val shown = if (items.size > maxRows) items.take((maxRows - 1).coerceAtLeast(1)) else items
    val hidden = items.size - shown.size

    Column(modifier = GlanceModifier.fillMaxSize().background(p.bg).cornerRadius(22.dp).padding(if (compact) 10.dp else 14.dp)) {
        Row(modifier = GlanceModifier.fillMaxWidth().clickable(openApp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text("Today", style = TextStyle(fontWeight = FontWeight.Bold, fontSize = if (compact) 16.sp else 20.sp, color = p.text))
                if (!compact) Text(dateText, style = TextStyle(fontSize = 12.sp, color = p.muted))
            }
            Text("$done/$total", style = TextStyle(fontWeight = FontWeight.Bold, fontSize = if (compact) 16.sp else 22.sp, color = p.accent))
        }
        Spacer(modifier = GlanceModifier.height(6.dp))
        LinearProgressIndicator(
            progress = if (total == 0) 0f else done.toFloat() / total,
            modifier = GlanceModifier.fillMaxWidth(), color = p.accent, backgroundColor = p.track
        )
        Spacer(modifier = GlanceModifier.height(4.dp))
        if (items.isEmpty()) {
            Text("Nothing scheduled today", style = TextStyle(fontSize = 13.sp, color = p.muted))
        } else {
            shown.forEach { item -> WidgetRow(context, item, p, compact) }
            if (hidden > 0) Text(
                "+$hidden more · open the app",
                modifier = GlanceModifier.fillMaxWidth().padding(top = 4.dp).clickable(openApp),
                style = TextStyle(fontSize = 12.sp, color = p.muted)
            )
        }
    }
}

@Composable
private fun WidgetRow(context: Context, item: WidgetItem, p: Palette, compact: Boolean) {
    val isSub = item.kind == KIND_SUB
    val action: Action = if (item.opensApp) actionStartActivity(Intent(context, MainActivity::class.java))
    else actionRunCallback<WidgetToggleAction>(actionParametersOf(KindKey to item.kind, IdKey to item.id, HabitKey to item.habitId))
    Row(
        modifier = GlanceModifier.fillMaxWidth()
            .padding(start = if (isSub) 14.dp else 0.dp, top = if (compact) 4.dp else 5.dp, bottom = if (compact) 4.dp else 5.dp)
            .clickable(action),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = item.title,
                maxLines = 1,
                style = TextStyle(
                    fontSize = if (compact || isSub) 13.sp else 15.sp,
                    fontWeight = if (isSub) FontWeight.Normal else FontWeight.Medium,
                    color = if (item.done) p.muted else p.text,
                    textDecoration = if (item.done) TextDecoration.LineThrough else TextDecoration.None
                )
            )
            if (!compact && item.subtitle.isNotEmpty()) Text(item.subtitle, maxLines = 1, style = TextStyle(fontSize = 11.sp, color = p.muted))
        }
        Spacer(modifier = GlanceModifier.width(8.dp))
        Image(
            provider = ImageProvider(if (item.done) R.drawable.ic_check_on else R.drawable.ic_check_off),
            contentDescription = if (item.done) "Completed. Tap to undo" else "Not done. Tap to complete",
            modifier = GlanceModifier.size(if (compact || isSub) 22.dp else 28.dp),
            colorFilter = ColorFilter.tint(if (item.done) p.accent else p.outline)
        )
    }
}

/** Handles a tap on a widget row: ticks a habit, a checklist item or a task, then redraws every widget. */
class WidgetToggleAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val kind = parameters[KindKey] ?: return
        val id = parameters[IdKey] ?: return
        val habitId = parameters[HabitKey] ?: 0L
        val c = (context.applicationContext as HabitLairApp).container
        withContext(Dispatchers.IO) {
            val today = Dates.today()
            when (kind) {
                KIND_TASK -> {
                    val t = c.db.tasks().get(id)
                    if (t != null) c.repo.setTaskDone(id, !t.done)
                }
                KIND_SUB -> c.repo.toggleSub(id, habitId, today)
                else -> {
                    val h = c.db.habits().get(id)
                    if (h != null) {
                        when (h.type) {
                            HabitType.NUMERIC -> c.repo.addProgress(id, today, h.step)
                            HabitType.YES_NO -> c.repo.toggleHabit(id, today)
                            else -> { /* timers open the app */ }
                        }
                    }
                }
            }
        }
        updateAllWidgets(context)
    }
}
