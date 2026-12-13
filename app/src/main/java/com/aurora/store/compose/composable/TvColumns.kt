/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.aurora.store.compose.composition.LocalUI
import com.aurora.store.compose.composition.UI

/** Two columns on a TV, so list rows fill both halves of a wide screen. */
@Composable
fun tvColumnCount(): Int = if (LocalUI.current == UI.TV) 2 else 1

/** [count] entries laid out [columns] to a row. The list state then counts rows. */
fun LazyListScope.columnItems(
    count: Int,
    columns: Int,
    key: ((Int) -> Any)? = null,
    content: @Composable LazyItemScope.(Int) -> Unit
) {
    items(
        count = (count + columns - 1) / columns,
        key = key?.let { keyOf -> { row: Int -> keyOf(row * columns) } }
    ) { row ->
        if (columns == 1) {
            content(row)
        } else {
            val scope = this
            Row {
                repeat(columns) { column ->
                    val index = row * columns + column
                    Box(Modifier.weight(1f)) { if (index < count) scope.content(index) }
                }
            }
        }
    }
}
