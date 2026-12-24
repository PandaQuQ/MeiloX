package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.ljyh.mei.R
import com.ljyh.mei.ui.component.sheet.MeiloXBottomSheet
import com.ljyh.mei.ui.component.sheet.rememberMeiloXSheetDismissal
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.model.LyricVariant
import com.ljyh.mei.ui.navigation.MeiloXPinnedListPage
import com.ljyh.mei.ui.screen.Screen
import com.ljyh.mei.utils.lyric.sourceOrder
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.scaffold.rememberGlasmioHeaderScrollEdge
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioGroupedTableFooter
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioReorderableGroup
import io.github.neoruaa.glasmio.ui.GlasmioSectionTitle
import io.github.neoruaa.glasmio.ui.GlasmioSheetToolbarButton
import io.github.neoruaa.glasmio.ui.GlasmioSheetTopToolbar
import io.github.neoruaa.glasmio.ui.LocalGlasmioSheetContentPadding

@Composable
internal fun LyricsMatchingSection(
    viewModel: LyricPrioritySettingsViewModel,
) {
    val navController = LocalNavController.current
    val settings by viewModel.settings.collectAsState()
    val sources by viewModel.sources.collectAsState()
    val names = sources.associate { it.providerId to it.displayName }
    val available = sources.filterNot { it.providerId in settings.sourceOverrides }
    val configured = settings.sourceOverrides.keys.sortedBy { names[it] ?: it }
    var showPicker by rememberSaveable { mutableStateOf(false) }
    fun edit(id: String) {
        Screen.LyricSourceRulesSettings.navigate(navController) { addPath(android.net.Uri.encode(id)) }
    }
    Column {
        GlasmioSectionTitle(stringResource(R.string.lyric_matching_title), Modifier.semantics { heading() })
        GlasmioGroupedList {
            configured.forEachIndexed { index, id ->
                GlasmioListRow(
                    title = names[id] ?: id,
                    systemName = "music.note",
                    showTopSeparator = index > 0,
                    showDisclosure = true,
                    onClick = { edit(id) },
                )
            }
            if (available.isNotEmpty() || configured.isEmpty()) {
                GlasmioListRow(
                    title = stringResource(R.string.lyric_matching_add_source_rule),
                    systemName = "plus.circle",
                    showTopSeparator = configured.isNotEmpty(),
                    enabled = available.isNotEmpty(),
                    onClick = { showPicker = true },
                )
            }
        }
        GlasmioGroupedTableFooter(stringResource(R.string.lyric_matching_auto_hint))
    }
    if (showPicker && available.isNotEmpty()) {
        SourceRulePickerSheet(available, { showPicker = false }) {
            showPicker = false
            edit(it)
        }
    }
}

@Composable
fun LyricSourceRulesSettings(providerId: String) {
    val viewModel: LyricPrioritySettingsViewModel = hiltViewModel()
    val navController = LocalNavController.current
    val settings by viewModel.settings.collectAsState()
    val sources by viewModel.sources.collectAsState()
    val name = sources.firstOrNull { it.providerId == providerId }?.displayName ?: providerId
    val saved = settings.orderFor(providerId)
    val order = saved ?: sourceOrder(providerId)
    var confirming by rememberSaveable(providerId) { mutableStateOf(false) }
    var restoring by rememberSaveable(providerId) { mutableStateOf(false) }
    LaunchedEffect(restoring, saved) {
        if (restoring && saved == null) navController.navigateUp()
    }
    MeiloXPinnedListPage(
        title = name,
        onNavigateBack = navController::navigateUp,
        bottomPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues().calculateBottomPadding(),
    ) {
        item {
            Column {
                GlasmioSectionTitle(stringResource(R.string.lyric_matching_order), Modifier.semantics { heading() })
                GlasmioReorderableGroup(
                    items = order,
                    onReorder = { viewModel.setSourceOrder(providerId, it) },
                    dragHandleContentDescription = stringResource(R.string.reorder_drag_handle),
                    moveUpLabel = stringResource(R.string.move_up),
                    moveDownLabel = stringResource(R.string.move_down),
                ) { variant ->
                    Text(lyricVariantLabel(variant, name), modifier = Modifier.weight(1f))
                }
                GlasmioGroupedTableFooter(stringResource(R.string.lyric_matching_order_hint))
            }
        }
        item {
            GlasmioGroupedList {
                GlasmioListRow(
                    title = stringResource(if (saved == null) R.string.lyric_matching_apply else R.string.lyric_matching_reset),
                    systemName = if (saved == null) "checkmark" else "arrow.counterclockwise",
                    showTopSeparator = false,
                    showDisclosure = false,
                    enabled = !restoring,
                    onClick = {
                        if (saved == null) viewModel.setSourceOrder(providerId, order) else confirming = true
                    },
                )
            }
        }
    }
    GlasmioAlertDialog(
        visible = confirming,
        onDismissRequest = { confirming = false },
        title = stringResource(R.string.lyric_matching_reset),
        message = stringResource(R.string.lyric_matching_reset_hint, name),
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.cancel),
                role = GlasmioAlertButtonRole.Cancel,
                onClick = { confirming = false },
            ),
            GlasmioAlertButtonSpec(
                label = stringResource(R.string.confirm),
                role = GlasmioAlertButtonRole.Destructive,
                onClick = {
                    confirming = false
                    restoring = true
                    viewModel.removeSourceRule(providerId)
                },
            ),
        ),
    )
}

@Composable
private fun SourceRulePickerSheet(
    sources: List<LyricSourceOption>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val dismissal = rememberMeiloXSheetDismissal(onDismiss)
    val listState = rememberLazyListState()
    val title = stringResource(R.string.lyric_matching_source_picker_title)
    MeiloXBottomSheet(
        onDismissRequest = dismissal::onDismissed,
        sheetState = dismissal.state,
        skipPartiallyExpanded = false,
        fitContent = false,
        title = title,
        topBarBlurProgress = rememberGlasmioHeaderScrollEdge(listState),
        topBar = {
            GlasmioSheetTopToolbar(
                title = title,
                actions = {
                    GlasmioSheetToolbarButton(
                        onClick = { dismissal.requestDismiss() },
                        enabled = !dismissal.isDismissing,
                    ) { SfIcon("xmark", stringResource(R.string.lyric_matching_close)) }
                },
            )
        },
    ) {
        val padding = LocalGlasmioSheetContentPadding.current
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(
                start = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                end = 16.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item {
                GlasmioGroupedList {
                    sources.forEachIndexed { index, source ->
                        GlasmioListRow(
                            title = source.displayName,
                            systemName = "music.note",
                            showTopSeparator = index > 0,
                            enabled = !dismissal.isDismissing,
                            onClick = { dismissal.requestDismiss { onSelect(source.providerId) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun lyricVariantLabel(
    variant: LyricVariant,
    ownSourceLabel: String,
): String = when (variant) {
    LyricVariant.AppleMusic -> stringResource(R.string.lyric_variant_ttml)
    LyricVariant.NeteaseYrc -> stringResource(R.string.lyric_variant_netease_word)
    LyricVariant.NeteaseLrc -> stringResource(R.string.lyric_variant_netease_line)
    LyricVariant.QqQrc -> stringResource(R.string.lyric_variant_qq_word)
    LyricVariant.QqLrc -> stringResource(R.string.lyric_variant_qq_line)
    LyricVariant.ProviderQrc -> stringResource(R.string.lyric_variant_own_word, ownSourceLabel)
    LyricVariant.ProviderLrc -> stringResource(R.string.lyric_variant_own_line, ownSourceLabel)
}
