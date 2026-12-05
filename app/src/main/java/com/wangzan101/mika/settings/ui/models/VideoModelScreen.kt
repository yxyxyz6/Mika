package com.wangzan101.mika.settings.ui.models

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.VideoChoice
import com.wangzan101.mika.settings.VideoProviders
import com.wangzan101.mika.settings.VideoSelection
import com.wangzan101.mika.settings.VideoSettings
import com.wangzan101.mika.settings.VideoSettingsState
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.ActionSheet
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.PickRow
import com.wangzan101.mika.ui.components.SheetAction
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.RadioRow
import com.wangzan101.mika.ui.theme.MikaTheme

/**
 * 设置 › 模型 › 视频模型:选服务商、模型、默认时长/画幅/清晰度、每任务最多几个;打开后才提供 video_generate。
 * 只列能生成视频的服务商([VideoProviders.compatible]);可选的时长、画幅、清晰度来自所填模型的能力。
 * 存着的选择对不上现在的服务商时说明原因,任务里也不会用它。
 * 和语音转写、声音模型一样不在 [com.wangzan101.mika.core.model.ModelRole] 里。
 */
@Composable
fun VideoModelScreen(store: ProviderStore, onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { VideoSettings.get(context) }
    val state by settings.state.collectAsState()
    val providers by store.providers.collectAsState()
    val c = MikaTheme.colors
    var model by remember { mutableStateOf(state.choice?.model.orEmpty()) }
    var duration by remember { mutableStateOf(state.durationSec.toString()) }
    var maxPerTask by remember { mutableStateOf(state.maxPerTask.toString()) }
    val compatible = VideoProviders.compatible(providers)
    val selection = VideoProviders.resolve(state.choice, providers)
    val target = when (selection) {
        is VideoSelection.Ready -> selection.target
        is VideoSelection.NoModel -> selection.target
        else -> null
    }

    Page(tr(R.string.role_video), onBack) {
        Text(tr(R.string.video_hint), Modifier.padding(top = 4.dp, bottom = 12.dp), fontSize = 14.5.sp, lineHeight = 22.sp, color = c.ink2)
        GroupCard {
            ListRow(
                null, tr(R.string.video_enable), tr(R.string.video_enable_note), first = true,
                trailing = { MikaSwitch(state.enabled, settings::setEnabled) },
            )
        }

        if (selection is VideoSelection.Stale) FooterNote(tr(R.string.video_choice_stale))
        when {
            providers.isEmpty() -> FooterNote(tr(R.string.video_no_providers))
            compatible.isEmpty() -> FooterNote(tr(R.string.video_no_compatible, VideoProviders.presetLabels().joinToString(" / ")))
            else -> MediaModelSection(
                store, compatible.map { it.provider },
                primary = state.choice?.let { MediaPick(it.providerId, it.model) },
                backups = state.backups.map { MediaPick(it.providerId, it.model) },
                kindLabel = "视频模型",
                prefer = { id -> listOf("video", "sora", "veo", "kling", "seedance", "wan", "hailuo", "vidu").any { k -> id.contains(k, true) } },
                onSetPrimary = { p, m ->
                    compatible.firstOrNull { it.provider.id == p.id }?.let { vp -> model = m; settings.setChoice(VideoChoice(p.id, m, vp.backend.id)) }
                },
                onSetBackup = { slot, p, m ->
                    compatible.firstOrNull { it.provider.id == p.id }?.let { vp ->
                        val c2 = VideoChoice(p.id, m, vp.backend.id)
                        if (slot >= state.backups.size) settings.addBackup(c2) else settings.updateBackup(slot, c2)
                    }
                },
                onRemoveBackup = settings::removeBackup,
                onMoveBackup = settings::moveBackup,
            )
        }

        val caps = (selection as? VideoSelection.Ready)?.capabilities
        if (target != null && caps != null) {
            var sheet by remember { mutableStateOf<String?>(null) }
            val aspect = state.aspect.takeIf { it in caps.aspects } ?: caps.aspects.first()
            val resolution = state.resolution.takeIf { it in caps.resolutions } ?: caps.resolutions.first()
            val dur = if (caps.durationChoices.isNotEmpty()) (state.durationSec.takeIf { it in caps.durationChoices } ?: caps.durationChoices.first())
            else state.durationSec.coerceIn(caps.durations.first, caps.durations.last)
            GroupLabel("默认参数", Modifier.padding(top = 12.dp))
            GroupCard(note = "生成前 Mika 仍会问你,直接说「默认」就用这些。") {
                PickRow("时长", "$dur 秒", { sheet = "duration" }, first = true)
                PickRow("比例", aspect, { sheet = "aspect" })
                if (caps.resolutions.size > 1) PickRow("清晰度", resolution, { sheet = "resolution" })
                if (caps.styles.isNotEmpty()) PickRow("画风", state.style?.let { STYLE_NAMES[it] ?: it } ?: "不指定", { sheet = "style" })
                PickRow("每次最多", "${state.maxPerTask} 个", { sheet = "max" })
            }
            val durations = caps.durationChoices.ifEmpty { (caps.durations.first..caps.durations.last).toList() }
            when (sheet) {
                "duration" -> ActionSheet("默认时长", durations.map { s -> SheetAction("$s 秒") { settings.setDurationSec(s); duration = s.toString() } }) { sheet = null }
                "aspect" -> ActionSheet("默认比例", caps.aspects.map { a -> SheetAction(ASPECT_NAMES[a]?.let { "$a  $it" } ?: a) { settings.setAspect(a) } }) { sheet = null }
                "resolution" -> ActionSheet("清晰度", caps.resolutions.map { r -> SheetAction(r) { settings.setResolution(r) } }) { sheet = null }
                "style" -> ActionSheet(
                    "默认画风",
                    listOf(SheetAction("不指定") { settings.setStyle(null) }) + caps.styles.map { s -> SheetAction(STYLE_NAMES[s] ?: s) { settings.setStyle(s) } },
                ) { sheet = null }
                "max" -> ActionSheet("每个任务最多生成", (1..VideoSettingsState.MAX_PER_TASK_LIMIT).map { n -> SheetAction("$n 个") { settings.setMaxPerTask(n); maxPerTask = n.toString() } }) { sheet = null }
            }
        }

        FooterNote(tr(R.string.video_footer))
    }
}

private val ASPECT_NAMES = mapOf(
    "16:9" to "横屏", "9:16" to "竖屏", "1:1" to "方形", "4:3" to "横屏 4:3", "3:4" to "竖屏 3:4",
)

private val STYLE_NAMES = mapOf(
    "cinematic_realistic" to "真人实拍电影感",
    "2d_anime" to "2D 日漫",
    "3d_xianxia" to "3D 国风仙侠",
    "american_comic" to "美漫",
    "cyberpunk_neon" to "赛博朋克霓虹",
    "ecommerce_ugc" to "电商种草实拍",
)
