package com.ljyh.mei.ui.screen.setting

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity

import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.ljyh.mei.R
import com.ljyh.mei.constants.RecognizeClipboardLinksKey
import com.ljyh.mei.ui.screen.Screen
import com.ljyh.mei.ui.navigation.MeiloXPinnedListPage
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.utils.rememberPreference
import com.ljyh.mei.utils.setClipboard
import com.ljyh.mei.data.network.NeteaseSessionType
import com.ljyh.mei.source.shared.SharedOnlineSession
import com.ljyh.mei.ui.screen.account.SourceSessionEntryPoint
import com.ljyh.mei.ui.screen.account.rememberNeteaseSessionType
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun GeneralSettings() {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val insets = LocalPlayerAwareWindowInsets.current.asPaddingValues()
    val (recognizeClipboard, setRecognizeClipboard) = rememberPreference(RecognizeClipboardLinksKey, false)
    val profileViewModel: com.ljyh.mei.ui.screen.source.SourceProfileViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel(LocalActivity.current as ComponentActivity)
    val profile by profileViewModel.state.collectAsState()
    val sessionType = rememberNeteaseSessionType(profile.providerId)
    val loginActions = profile.features["login"].orEmpty()
    val logoutTitle = when (sessionType) {
        NeteaseSessionType.Mobile -> stringResource(R.string.netease_logout)
        NeteaseSessionType.Web -> stringResource(R.string.netease_logout_web)
        NeteaseSessionType.None, null ->
            if ("sessionState" in loginActions) null else stringResource(R.string.account_sign_out)
    }
    val accountRef = profile.account?.ref
    val providerId = profile.providerId
    val canLogout = logoutTitle != null && accountRef != null && "logout" in loginActions
    val onlineRepository = remember(context.applicationContext) {
        EntryPointAccessors.fromApplication(context.applicationContext, SourceSessionEntryPoint::class.java).onlineRepository()
    }
    var logoutSession by remember(providerId, accountRef) { mutableStateOf<SharedOnlineSession?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(logoutSession) {
        val session = logoutSession ?: return@LaunchedEffect
        try {
            session.features().awaitInvalidation()
        } finally {
            if (logoutSession === session) logoutSession = null
        }
    }

    MeiloXPinnedListPage(
        title = stringResource(R.string.general_settings),
        onNavigateBack = navController::navigateUp,
        bottomPadding = insets.calculateBottomPadding(),
    ) {
        item {
            SettingsGroup(stringResource(R.string.settings_application)) {
                GlasmioListRow(
                    title = stringResource(R.string.source_management),
                    systemName = "music.note.list",
                    onClick = { Screen.SourceManagement.navigate(navController) },
                )
                GlasmioListRow(
                    title = stringResource(R.string.mcp_title),
                    systemName = "server.rack",
                    onClick = { Screen.LocalMcpSettings.navigate(navController) },
                )
            }
        }
        item {
            SettingsGroup(stringResource(R.string.general_music_links)) {
                GlasmioListRow(
                    title = stringResource(R.string.general_open_links_by_default),
                    systemName = "link",
                    onClick = { openLinkSettings(context) },
                )
                GeneralToggle(R.string.general_recognize_clipboard, R.string.general_recognize_clipboard_description, "document.on.clipboard", recognizeClipboard, setRecognizeClipboard)
            }
        }
        item {
            SettingsGroup(stringResource(R.string.settings_account)) {
                if ("exportSession" in profile.features["login"].orEmpty()) GlasmioListRow(
                    title = stringResource(R.string.general_export_music_u),
                    systemName = "document.on.clipboard",
                    enabled = profile.account != null,
                    onClick = { scope.launch {
                        try {
                            val (label, secret) = profileViewModel.exportSession(profile.providerId)
                            setClipboard(context, secret, label)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { android.widget.Toast.makeText(context, "获取登录会话失败", android.widget.Toast.LENGTH_SHORT).show() }
                    } },
                )
                if (canLogout) {
                    GlasmioListRow(
                        title = logoutTitle.orEmpty(),
                        systemName = "rectangle.portrait.and.arrow.forward",
                        onClick = {
                            scope.launch {
                                val session = onlineRepository.screen("source-logout", providerId)
                                try {
                                    session.features().ensureCurrent()
                                    val current = profileViewModel.state.value
                                    if (current.providerId == providerId && current.account?.ref == accountRef) {
                                        logoutSession = session
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    Toast.makeText(context, R.string.load_failed, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                }
            }
        }
    }
    val pendingLogout = logoutSession
    NeteaseLogoutConfirmation(
        visible = pendingLogout != null && canLogout,
        title = logoutTitle.orEmpty(),
        onDismiss = { if (logoutSession === pendingLogout) logoutSession = null },
        onConfirm = confirm@{
            if (pendingLogout == null || logoutSession !== pendingLogout) return@confirm
            logoutSession = null
            val current = profileViewModel.state.value
            if (current.providerId != providerId || current.account?.ref != accountRef) return@confirm
            scope.launch {
                try {
                    pendingLogout.logout()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.account_sign_out_failed, Toast.LENGTH_SHORT).show()
                }
            }
        },
    )
}

private fun openLinkSettings(context: Context) {
    val app = Uri.fromParts("package", context.packageName, null)
    for (action in listOf(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS)) {
        if (runCatching { context.startActivity(Intent(action, app)) }.isSuccess) return
    }
    Toast.makeText(context, R.string.general_link_settings_unavailable, Toast.LENGTH_SHORT).show()
}

@Composable
internal fun NeteaseLogoutConfirmation(title: String, onDismiss: () -> Unit, onConfirm: () -> Unit, visible: Boolean = true) {
    GlasmioAlertDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = title,
        message = stringResource(R.string.netease_logout_confirm_message),
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.cancel),
                role = GlasmioAlertButtonRole.Cancel,
                onClick = onDismiss,
            ),
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.netease_logout_confirm),
                role = GlasmioAlertButtonRole.Destructive,
                onClick = onConfirm,
            ),
        ),
    )
}

@Composable
private fun GeneralToggle(
    titleRes: Int,
    descriptionRes: Int,
    systemName: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) = SettingsToggleRow(
    title = stringResource(titleRes),
    symbol = systemName,
    description = stringResource(descriptionRes),
    checked = checked,
    onCheckedChange = onCheckedChange,
)
