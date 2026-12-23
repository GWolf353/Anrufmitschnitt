/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 *
 *  Added on 2026-12-23 in a fork.
 */

package com.kitsumed.shizucallrecorder.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsumed.shizucallrecorder.R
import kotlin.math.roundToInt

/**
 * A list row with a slider for whole numbers, plus two buttons that change the value by exactly one.
 *
 * @param label           The text shown as the headline of the row.
 * @param value           The saved value.
 * @param range           The lowest and highest value offered.
 * @param valueText       Turns a value into the text shown next to the label, for example with a unit.
 * @param onValueSelected Called with the new value once the finger is lifted, or after a tap on one of the buttons.
 * @param modifier        Optional [Modifier] forwarded to the root layout.
 * @param description     Optional text shown below the label.
 */
@Composable
fun SliderListItem(
    label: String,
    value: Int,
    range: IntRange,
    valueText: @Composable (Int) -> String,
    onValueSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null
) {
    // Follows the finger while dragging. Only saved at the end, so not every step is written to the preferences.
    var current by remember(value) { mutableIntStateOf(value) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = valueText(current),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onValueSelected(current - 1) },
                enabled = current > range.first
            ) {
                Icon(Icons.Default.Remove, contentDescription = stringResource(R.string.settings_slider_decrease))
            }
            Slider(
                value = current.toFloat(),
                onValueChange = { current = it.roundToInt() },
                onValueChangeFinished = { onValueSelected(current) },
                valueRange = range.first.toFloat()..range.last.toFloat(),
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = { onValueSelected(current + 1) },
                enabled = current < range.last
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.settings_slider_increase))
            }
        }
    }
}
