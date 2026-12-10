package org.deveco.code.util

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerMoveFilter
import androidx.compose.ui.semantics.Role
import org.deveco.code.util.foundation.foundationClickable

@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.hoverable(onHoverChange: (Boolean) -> Unit): Modifier = pointerMoveFilter(
    onEnter = {
        onHoverChange(true)
        false
    },
    onExit = {
        onHoverChange(false)
        false
    },
)

fun Modifier.handCursor(enabled: Boolean = true): Modifier = pointerHoverIcon(
    if (enabled) PointerIcon.Hand else PointerIcon.Default,
    overrideDescendants = true,
)

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.clickable(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    role: Role? = null,
    interactionSource: MutableInteractionSource? = null,
    indication: Indication? = null,
    onClick: () -> Unit,
): Modifier = foundationClickable(
    enabled = enabled,
    onClickLabel = onClickLabel,
    role = role,
    interactionSource = interactionSource,
    indication = indication,
    onClick = onClick,
).handCursor(enabled)
