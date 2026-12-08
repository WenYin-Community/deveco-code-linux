package org.deveco.code.session.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import javax.swing.JPanel

internal fun showFullAccessConfirmation(
    host: ComposePanel,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
): JBPopup {
    var finished = false
    val size = Dimension(JBUI.scale(600), JBUI.scale(440))
    var popup: JBPopup? = null
    fun close(action: () -> Unit) {
        if (finished) return
        finished = true
        action()
        popup?.cancel()
    }

    val content = devEcoComposePanel {
        FullAccessConfirmation(
            onConfirm = { close(onConfirm) },
            onCancel = { close(onCancel) },
        )
    }.apply { isOpaque = false }
    val container = JPanel(BorderLayout()).apply {
        isOpaque = false
        preferredSize = size
        minimumSize = size
        maximumSize = size
        add(content, BorderLayout.CENTER)
    }
    val dialog = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(container, content)
        .setRequestFocus(true)
        .setFocusable(true)
        .setResizable(false)
        .setMovable(false)
        .setShowBorder(false)
        .setCancelOnClickOutside(false)
        .setCancelOnOtherWindowOpen(false)
        .setCancelKeyEnabled(true)
        .setCancelCallback {
            if (!finished) {
                finished = true
                onCancel()
            }
            true
        }
        .createPopup()
    popup = dialog
    dialog.setSize(size)
    dialog.show(
        RelativePoint(
            host,
            Point(
                ((host.width - size.width) / 2).coerceAtLeast(0),
                ((host.height - size.height) / 2).coerceAtLeast(0),
            ),
        ),
    )
    return dialog
}

@Composable
private fun FullAccessConfirmation(
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val warningColor = DevEcoTheme.warning
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(DevEcoTheme.popupBackground)
            .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.7f), shape)
            .padding(24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                key = PermissionAutoIconKey,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = warningColor,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                MyMessageBundle.message("composer.permission.confirm.title"),
                color = DevEcoTheme.foreground,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            MyMessageBundle.message("composer.permission.confirm.body"),
            color = DevEcoTheme.muted,
            fontSize = 13.sp,
            lineHeight = 21.sp,
        )
        Spacer(Modifier.height(16.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.42f))
                .border(
                    1.dp,
                    DevEcoTheme.popupBorder.copy(alpha = 0.45f),
                    RoundedCornerShape(10.dp),
                ),
        ) {
            PermissionScopeRow(
                iconKey = AllIconsKeys.Nodes.Folder,
                titleKey = "composer.permission.confirm.files.title",
                descriptionKey = "composer.permission.confirm.files.desc",
            )
            ScopeDivider()
            PermissionScopeRow(
                iconKey = AllIconsKeys.Nodes.Console,
                titleKey = "composer.permission.confirm.terminal.title",
                descriptionKey = "composer.permission.confirm.terminal.desc",
            )
            ScopeDivider()
            PermissionScopeRow(
                iconKey = AllIconsKeys.General.Web,
                titleKey = "composer.permission.confirm.internet.title",
                descriptionKey = "composer.permission.confirm.internet.desc",
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            MyMessageBundle.message("composer.permission.confirm.risk"),
            color = DevEcoTheme.muted,
            fontSize = 13.sp,
            lineHeight = 20.sp,
        )
        Spacer(Modifier.weight(1f))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogButton(
                label = MyMessageBundle.message("composer.permission.confirm.cancel"),
                onClick = onCancel,
            )
            Spacer(Modifier.width(10.dp))
            DialogButton(
                label = MyMessageBundle.message("composer.permission.confirm.ok"),
                onClick = onConfirm,
                tint = warningColor,
                iconKey = PermissionAutoIconKey,
            )
        }
    }
}

@Composable
private fun PermissionScopeRow(
    iconKey: org.jetbrains.jewel.ui.icon.IconKey,
    titleKey: String,
    descriptionKey: String,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = iconKey,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                MyMessageBundle.message(titleKey),
                color = DevEcoTheme.foreground,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                MyMessageBundle.message(descriptionKey),
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }
    }
}

@Composable
private fun ScopeDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .height(1.dp)
            .background(DevEcoTheme.popupBorder.copy(alpha = 0.35f)),
    )
}

@Composable
private fun DialogButton(
    label: String,
    onClick: () -> Unit,
    tint: Color = DevEcoTheme.foreground,
    iconKey: org.jetbrains.jewel.ui.icon.IconKey? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val isDanger = tint != DevEcoTheme.foreground
    Box(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(
                if (isDanger) {
                    tint.copy(alpha = if (hovered) 0.24f else 0.16f)
                } else {
                    DevEcoTheme.subtleOverlay.copy(alpha = if (hovered) 0.78f else 0.58f)
                },
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .handCursor()
            .padding(horizontal = 20.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (iconKey != null) {
                Icon(
                    key = iconKey,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = tint,
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(label, color = tint, fontSize = 13.sp)
        }
    }
}
