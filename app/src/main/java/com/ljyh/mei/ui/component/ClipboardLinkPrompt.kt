package com.ljyh.mei.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.ljyh.mei.R
import com.ljyh.mei.source.core.OwnedSourceLink
import com.ljyh.mei.source.api.SourceLinkTarget
import com.ljyh.mei.ui.component.utils.rememberAlertContent
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog

@Composable
fun ClipboardLinkPrompt(
    link: OwnedSourceLink?,
    onDismiss: () -> Unit,
    onOpen: (OwnedSourceLink) -> Unit,
) {
    val displayedLink = rememberAlertContent(link) ?: return
    val isInvitation = displayedLink.target is SourceLinkTarget.Feature
    GlasmioAlertDialog(
        visible = link != null,
        onDismissRequest = onDismiss,
        title = stringResource(if (isInvitation) R.string.clipboard_listen_title else R.string.clipboard_link_title),
        message = stringResource(if (isInvitation) R.string.clipboard_listen_message else R.string.clipboard_link_message),
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.clipboard_ignore),
                onClick = onDismiss,
                role = GlasmioAlertButtonRole.Cancel,
                enabled = link != null,
            ),
            GlasmioAlertButtonSpec(
                label = stringResource(if (isInvitation) R.string.clipboard_view_invitation else R.string.clipboard_open_link),
                onClick = { onOpen(displayedLink) },
                enabled = link != null,
            ),
        ),
    )
}
