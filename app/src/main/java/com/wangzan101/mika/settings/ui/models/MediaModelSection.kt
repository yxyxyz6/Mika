package com.wangzan101.mika.settings.ui.models

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.listModels
import com.wangzan101.mika.settings.rememberModels
import com.wangzan101.mika.ui.components.ActionSheet
import com.wangzan101.mika.ui.components.FallbackChainCard
import com.wangzan101.mika.ui.components.FallbackChainItem
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.RadioRow
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.SheetAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 图片/视频的一项选择:哪家服务商的哪个模型。 */
data class MediaPick(val providerId: String, val model: String)

/**
 * Mika Dev:图片、视频模型的选择区,和对话模型的备援链同一套样子。
 * 一行「默认模型」+ 一张备用链卡片;点任一行从底部弹出所有服务商的模型(可搜索),
 * 选一个就同时定下服务商和模型,换服务商不用再单独选模型。列表进页面时自动拉,拉不到才手动输入。
 */
@Composable
internal fun MediaModelSection(
    store: ProviderStore,
    providers: List<Provider>,
    primary: MediaPick?,
    backups: List<MediaPick>,
    kindLabel: String,
    prefer: (String) -> Boolean,
    onSetPrimary: (Provider, String) -> Unit,
    onSetBackup: (slot: Int, Provider, String) -> Unit,
    onRemoveBackup: (Int) -> Unit,
    onMoveBackup: (Int, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val listings = remember { mutableStateMapOf<String, List<ListedModel>>() }
    val loading = remember { mutableStateMapOf<String, Boolean>() }
    var picking by remember { mutableStateOf<Int?>(null) } // -1 = 默认模型,其余为备用槽位
    var manualSlot by remember { mutableStateOf<Int?>(null) }

    fun refresh(p: Provider) {
        if (loading[p.id] == true) return
        loading[p.id] = true
        scope.launch {
            val r = try { store.listModels(p) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (r is ModelListResult.Ok) {
                listings[p.id] = r.models
                runCatching { withContext(Dispatchers.IO) { store.rememberModels(p.id, r.models) } }
            }
            loading[p.id] = false
        }
    }

    LaunchedEffect(providers.map { it.id }) {
        providers.forEach { p ->
            val cached = p.models
            if (cached != null && cached.isNotEmpty()) listings[p.id] = cached else refresh(p)
        }
    }

    fun nameOf(id: String) = providers.firstOrNull { it.id == id }?.let { ModelsCopy.providerName(it) } ?: "已删除的服务商"
    fun apply(slot: Int, p: Provider, model: String) {
        if (model.isBlank()) return
        if (slot < 0) onSetPrimary(p, model) else onSetBackup(slot, p, model)
    }

    GroupCard {
        ListRow(
            null, "默认$kindLabel",
            subtitle = primary?.takeIf { it.model.isNotBlank() }?.let { "${it.model} · ${nameOf(it.providerId)}" } ?: "点此选择",
            first = true, onClick = { picking = -1 },
            trailing = { RowChevron() },
        )
    }
    if (primary != null && primary.model.isNotBlank()) {
        FallbackChainCard(
            title = "备用$kindLabel",
            primary = FallbackChainItem(primary.model, nameOf(primary.providerId)),
            fallbacks = backups.map { FallbackChainItem(it.model.ifBlank { "未选" }, nameOf(it.providerId), missing = providers.none { p -> p.id == it.providerId }) },
            max = 5,
            tagPrefix = "media-fallback-$kindLabel",
            icon = ModelsCopy.FALLBACK_ICON,
            removeBody = { m -> "移除备用模型 $m?" },
            footer = "默认的失败时按顺序自动换下一个。",
            onPick = { slot -> picking = slot },
            onRemove = onRemoveBackup,
            onMove = onMoveBackup,
        )
    }

    picking?.let { slot ->
        val anyLoading = loading.values.any { it }
        val actions = buildList {
            providers.forEach { p ->
                val ms = listings[p.id].orEmpty().map { it.id }.filter { it.isNotBlank() }
                (ms.filter(prefer) + ms.filterNot(prefer)).forEach { id ->
                    add(SheetAction("$id · ${ModelsCopy.providerName(p)}") { apply(slot, p, id) })
                }
            }
            if (anyLoading) add(SheetAction("正在拉取模型列表…", searchable = false) {})
            add(SheetAction("刷新模型列表", searchable = false) { providers.forEach(::refresh) })
            add(SheetAction("手动输入模型名", searchable = false) { manualSlot = slot })
        }
        ActionSheet(
            if (slot < 0) "选择默认$kindLabel" else "选择备用$kindLabel ${slot + 1}",
            actions, searchHint = "搜索模型", onDismiss = { picking = null },
        )
    }

    manualSlot?.let { slot ->
        var pid by remember(slot) { mutableStateOf(primary?.providerId ?: providers.firstOrNull()?.id) }
        var text by remember(slot) { mutableStateOf("") }
        MikaDialog(
            onDismissRequest = { manualSlot = null },
            title = { Text("手动输入模型名") },
            text = {
                Column {
                    providers.forEachIndexed { i, p ->
                        RadioRow(ModelsCopy.providerName(p), pid == p.id, { pid = p.id }, first = i == 0)
                    }
                    InputRow("模型", text, { text = it }, "多个用逗号分隔", first = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    providers.firstOrNull { it.id == pid }?.let { apply(slot, it, text.trim()) }
                    manualSlot = null
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { manualSlot = null }) { Text("取消") } },
        )
    }
}
