package io.github.cockpit.ui.screens

import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.cockpit.R
import io.github.cockpit.session.ChinaHolidaySync
import io.github.cockpit.session.CockpitRepo
import io.github.cockpit.session.QuietHoursPolicy
import io.github.cockpit.session.QuietHoursPolicy.QuietHoursRule
import io.github.cockpit.session.QuietHoursPolicy.RepeatMode
import io.github.cockpit.settings.SettingsRevision
import io.github.cockpit.settings.SettingsStore
import io.github.cockpit.ui.components.GlassDialog
import io.github.cockpit.ui.components.GlassPanel
import io.github.cockpit.ui.components.GlassSwitch
import io.github.cockpit.ui.theme.AmberWarning
import io.github.cockpit.ui.theme.CoralError
import io.github.cockpit.ui.theme.ElectricCyan
import io.github.cockpit.ui.theme.MintGreen
import io.github.cockpit.ui.theme.StrokeGlass
import io.github.cockpit.ui.theme.SurfaceInset
import io.github.cockpit.ui.theme.TextPrimary
import io.github.cockpit.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.ZonedDateTime

@Composable
internal fun QuietHoursSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision = SettingsRevision.value
    var tick by remember { mutableIntStateOf(0) }
    val rules = remember(revision) { SettingsStore.quietHoursRules }
    val now = remember(revision, tick) { ZonedDateTime.now() }
    val state = remember(rules, now) { CockpitRepo.quietHoursState(now) }
    val availableYears = remember(revision) { ChinaHolidaySync.availableYears() }

    LaunchedEffect(state.nextTransitionEpochMillis) {
        val nextMs = state.nextTransitionEpochMillis ?: return@LaunchedEffect
        val waitMs = maxOf(1_000L, nextMs - System.currentTimeMillis() + 300L)
        delay(waitMs)
        tick += 1
    }

    var editingRule by remember { mutableStateOf<QuietHoursRule?>(null) }
    var editingIsNew by remember { mutableStateOf(false) }
    var refreshingCalendar by remember { mutableStateOf(false) }
    var refreshHint by remember { mutableStateOf<String?>(null) }
    var refreshSucceeded by remember { mutableStateOf<Boolean?>(null) }
    val listSeparator = stringResource(R.string.phone_list_separator)

    GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.phone_quiet_hours_title),
                color = TextPrimary,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = stringResource(R.string.phone_quiet_hours_desc),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )

            if (state.active && state.activeUntilLocal != null) {
                val untilText = QuietHoursPolicy.formatUntil(
                    state.activeUntilLocal,
                    now,
                    stringResource(R.string.phone_quiet_hours_tomorrow),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(AmberWarning.copy(alpha = 0.14f))
                        .border(1.dp, AmberWarning.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.phone_quiet_hours_active_badge, untilText),
                        color = AmberWarning,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }

            if (rules.isEmpty()) {
                Text(
                    text = stringResource(R.string.phone_quiet_hours_empty),
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            } else {
                rules.forEachIndexed { index, rule ->
                    if (index > 0) HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                    QuietHoursRuleRow(
                        rule = rule,
                        onClick = {
                            editingRule = rule
                            editingIsNew = false
                        },
                        onToggle = { enabled ->
                            val updated = rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it }
                            CockpitRepo.updateQuietHoursRules(context, updated)
                        },
                    )
                }
            }

            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = {
                        editingRule = QuietHoursPolicy.defaultDraftRule()
                        editingIsNew = true
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "+ " + stringResource(R.string.phone_quiet_hours_add),
                        color = ElectricCyan,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
                TextButton(
                    enabled = !refreshingCalendar,
                    onClick = {
                        refreshingCalendar = true
                        refreshHint = null
                        refreshSucceeded = null
                        scope.launch {
                            val res = ChinaHolidaySync.refreshNow(context)
                            refreshingCalendar = false
                            refreshSucceeded = res.success
                            val sep = context.getString(R.string.phone_list_separator)
                            refreshHint = if (res.success) {
                                context.getString(
                                    R.string.phone_quiet_hours_holiday_synced,
                                    res.syncedYears.joinToString(sep),
                                )
                            } else {
                                context.getString(
                                    R.string.phone_quiet_hours_holiday_offline,
                                    res.availableYears.joinToString(sep),
                                )
                            }
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (refreshingCalendar) R.string.phone_quiet_hours_holiday_refreshing
                            else R.string.phone_quiet_hours_holiday_refresh,
                        ),
                        color = TextSecondary,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            Text(
                text = refreshHint ?: stringResource(
                    R.string.phone_quiet_hours_holiday_coverage,
                    availableYears.joinToString(listSeparator),
                ),
                color = when (refreshSucceeded) {
                    true -> MintGreen
                    false -> AmberWarning
                    null -> TextSecondary
                },
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }

    val draft = editingRule
    if (draft != null) {
        QuietHoursRuleDialog(
            initial = draft,
            isNew = editingIsNew,
            onDismiss = { editingRule = null },
            onDelete = if (editingIsNew) null else {
                {
                    val updated = rules.filterNot { it.id == draft.id }
                    CockpitRepo.updateQuietHoursRules(context, updated)
                    editingRule = null
                }
            },
            onSave = { saved ->
                val updated = if (editingIsNew) {
                    rules + saved
                } else {
                    rules.map { if (it.id == saved.id) saved else it }
                }
                CockpitRepo.updateQuietHoursRules(context, updated)
                editingRule = null
            },
        )
    }
}

@Composable
private fun QuietHoursRuleRow(
    rule: QuietHoursRule,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val startStr = QuietHoursPolicy.formatMinute(rule.startMinute)
    val endStr = QuietHoursPolicy.formatMinute(rule.endMinute)
    val rangeText = if (rule.isOvernight) {
        "$startStr – ${stringResource(R.string.phone_quiet_hours_next_day_short, endStr)}"
    } else {
        "$startStr – $endStr"
    }
    val modeSummary = repeatModeSummary(rule)
    val subtitle = if (rule.label.isNotBlank()) "${rule.label} · $modeSummary" else modeSummary

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = rangeText,
                color = if (rule.enabled) TextPrimary else TextSecondary,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = subtitle,
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        GlassSwitch(
            checked = rule.enabled,
            onCheckedChange = onToggle,
        )
    }
}

@Composable
private fun repeatModeSummary(rule: QuietHoursRule): String = when (rule.repeatMode) {
    RepeatMode.CN_WORKDAY -> stringResource(R.string.phone_quiet_hours_mode_cn_workday)
    RepeatMode.WEEKDAYS -> stringResource(R.string.phone_quiet_hours_mode_weekdays)
    RepeatMode.EVERY_DAY -> stringResource(R.string.phone_quiet_hours_mode_every_day)
    RepeatMode.CUSTOM_DAYS -> {
        val dayLabels = listOf(
            DayOfWeek.MONDAY to stringResource(R.string.phone_quiet_hours_day_mon),
            DayOfWeek.TUESDAY to stringResource(R.string.phone_quiet_hours_day_tue),
            DayOfWeek.WEDNESDAY to stringResource(R.string.phone_quiet_hours_day_wed),
            DayOfWeek.THURSDAY to stringResource(R.string.phone_quiet_hours_day_thu),
            DayOfWeek.FRIDAY to stringResource(R.string.phone_quiet_hours_day_fri),
            DayOfWeek.SATURDAY to stringResource(R.string.phone_quiet_hours_day_sat),
            DayOfWeek.SUNDAY to stringResource(R.string.phone_quiet_hours_day_sun),
        )
        val picked = dayLabels.filter { (d, _) ->
            (rule.customDaysMask and QuietHoursPolicy.dayBit(d)) != 0
        }.map { (_, short) -> stringResource(R.string.phone_quiet_hours_day_prefix, short) }
        picked.joinToString(stringResource(R.string.phone_list_separator))
    }
}

@Composable
private fun QuietHoursRuleDialog(
    initial: QuietHoursRule,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (QuietHoursRule) -> Unit,
) {
    val context = LocalContext.current
    var startMinute by remember(initial.id) { mutableIntStateOf(initial.startMinute) }
    var endMinute by remember(initial.id) { mutableIntStateOf(initial.endMinute) }
    var repeatMode by remember(initial.id) { mutableStateOf(initial.repeatMode) }
    var customDaysMask by remember(initial.id) { mutableIntStateOf(initial.customDaysMask) }
    var label by remember(initial.id) { mutableStateOf(initial.label) }

    val sameTime = startMinute == endMinute
    val customEmpty = repeatMode == RepeatMode.CUSTOM_DAYS &&
        (customDaysMask and QuietHoursPolicy.ALL_DAYS_MASK) == 0
    val canSave = !sameTime && !customEmpty

    GlassDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (isNew) R.string.phone_quiet_hours_add_title else R.string.phone_quiet_hours_edit_title,
                ),
                color = TextPrimary,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TimeBox(
                        title = stringResource(R.string.phone_quiet_hours_start_time),
                        minute = startMinute,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, m -> startMinute = h * 60 + m },
                                startMinute / 60,
                                startMinute % 60,
                                true,
                            ).show()
                        },
                    )
                    TimeBox(
                        title = stringResource(R.string.phone_quiet_hours_end_time),
                        minute = endMinute,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, m -> endMinute = h * 60 + m },
                                endMinute / 60,
                                endMinute % 60,
                                true,
                            ).show()
                        },
                    )
                }

                if (sameTime) {
                    Text(
                        text = stringResource(R.string.phone_quiet_hours_same_time_error),
                        color = CoralError,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (startMinute > endMinute) {
                    Text(
                        text = stringResource(
                            R.string.phone_quiet_hours_overnight_hint,
                            QuietHoursPolicy.formatMinute(startMinute),
                            QuietHoursPolicy.formatMinute(endMinute),
                        ),
                        color = ElectricCyan,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Text(
                    text = stringResource(R.string.phone_quiet_hours_repeat_label),
                    color = TextSecondary,
                    style = MaterialTheme.typography.labelMedium,
                )

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    RepeatOptionRow(
                        selected = repeatMode == RepeatMode.CN_WORKDAY,
                        title = stringResource(R.string.phone_quiet_hours_mode_cn_workday),
                        subtitle = stringResource(R.string.phone_quiet_hours_mode_cn_workday_hint),
                        onClick = { repeatMode = RepeatMode.CN_WORKDAY },
                    )
                    RepeatOptionRow(
                        selected = repeatMode == RepeatMode.WEEKDAYS,
                        title = stringResource(R.string.phone_quiet_hours_mode_weekdays),
                        subtitle = null,
                        onClick = { repeatMode = RepeatMode.WEEKDAYS },
                    )
                    RepeatOptionRow(
                        selected = repeatMode == RepeatMode.EVERY_DAY,
                        title = stringResource(R.string.phone_quiet_hours_mode_every_day),
                        subtitle = null,
                        onClick = { repeatMode = RepeatMode.EVERY_DAY },
                    )
                    RepeatOptionRow(
                        selected = repeatMode == RepeatMode.CUSTOM_DAYS,
                        title = stringResource(R.string.phone_quiet_hours_mode_custom),
                        subtitle = null,
                        onClick = { repeatMode = RepeatMode.CUSTOM_DAYS },
                    )
                }

                if (repeatMode == RepeatMode.CUSTOM_DAYS) {
                    val days = listOf(
                        DayOfWeek.MONDAY to stringResource(R.string.phone_quiet_hours_day_mon),
                        DayOfWeek.TUESDAY to stringResource(R.string.phone_quiet_hours_day_tue),
                        DayOfWeek.WEDNESDAY to stringResource(R.string.phone_quiet_hours_day_wed),
                        DayOfWeek.THURSDAY to stringResource(R.string.phone_quiet_hours_day_thu),
                        DayOfWeek.FRIDAY to stringResource(R.string.phone_quiet_hours_day_fri),
                        DayOfWeek.SATURDAY to stringResource(R.string.phone_quiet_hours_day_sat),
                        DayOfWeek.SUNDAY to stringResource(R.string.phone_quiet_hours_day_sun),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        for ((dow, text) in days) {
                            val bit = QuietHoursPolicy.dayBit(dow)
                            val checked = (customDaysMask and bit) != 0
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(if (checked) ElectricCyan.copy(alpha = 0.22f) else SurfaceInset)
                                    .border(
                                        1.dp,
                                        if (checked) ElectricCyan else StrokeGlass,
                                        CircleShape,
                                    )
                                    .clickable {
                                        customDaysMask = if (checked) {
                                            customDaysMask and bit.inv()
                                        } else {
                                            customDaysMask or bit
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = text,
                                    color = if (checked) ElectricCyan else TextSecondary,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                    if (customEmpty) {
                        Text(
                            text = stringResource(R.string.phone_quiet_hours_custom_days_error),
                            color = CoralError,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(24) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.phone_quiet_hours_note_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    onSave(
                        initial.copy(
                            startMinute = startMinute,
                            endMinute = endMinute,
                            repeatMode = repeatMode,
                            customDaysMask = customDaysMask and QuietHoursPolicy.ALL_DAYS_MASK,
                            label = label.trim(),
                        ),
                    )
                },
            ) {
                Text(
                    text = stringResource(R.string.phone_quiet_hours_save),
                    color = if (canSave) ElectricCyan else TextSecondary,
                )
            }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.phone_quiet_hours_delete), color = CoralError)
                    }
                    Spacer(Modifier.width(4.dp))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.phone_cancel), color = TextSecondary)
                }
            }
        },
    )
}

@Composable
private fun TimeBox(
    title: String,
    minute: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceInset)
            .border(1.dp, StrokeGlass, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, color = TextSecondary, style = MaterialTheme.typography.labelSmall)
        Text(
            text = QuietHoursPolicy.formatMinute(minute),
            color = TextPrimary,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
        )
    }
}

@Composable
private fun RepeatOptionRow(
    selected: Boolean,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
            if (subtitle != null) {
                Text(subtitle, color = TextSecondary, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
