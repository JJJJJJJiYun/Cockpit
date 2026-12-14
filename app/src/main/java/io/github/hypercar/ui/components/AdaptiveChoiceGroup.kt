package io.github.hypercar.ui.components

import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.theme.LocalAppPalette
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign

@Composable
internal fun <T> AdaptiveChoiceGroup(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    enabled: (T) -> Boolean = { true },
    labelStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    // Size the row for the tallest label, including its padding and selection icon.
    val palette = LocalAppPalette.current
    SingleChoiceSegmentedButtonRow(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min)
            .liquidSurface(
                100.dp,
                if (palette.dark) Color(0x661B2435) else Color(0x88EBF1FA),
                if (palette.dark) Color(0x36FFFFFF) else Color(0xCCFFFFFF),
            ),
    ) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = selected == value,
                onClick = { onSelect(value) },
                enabled = enabled(value),
                modifier = Modifier.fillMaxHeight(),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = palette.accent.copy(alpha = if (palette.dark) 0.24f else 0.14f),
                    activeContentColor = palette.accent,
                    activeBorderColor = palette.accent.copy(alpha = 0.48f),
                    inactiveContainerColor = Color.Transparent,
                    inactiveContentColor = palette.secondaryText,
                    inactiveBorderColor = palette.outline.copy(alpha = 0.65f),
                ),
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                label = { Text(label, style = labelStyle, textAlign = TextAlign.Center) },
            )
        }
    }
}
