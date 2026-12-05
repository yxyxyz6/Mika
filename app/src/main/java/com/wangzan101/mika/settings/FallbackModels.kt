package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ImageModel
import com.wangzan101.mika.core.model.ImageRequest
import com.wangzan101.mika.core.model.ImageResponse
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.VideoCapabilities
import com.wangzan101.mika.core.model.VideoJobStage
import com.wangzan101.mika.core.model.VideoModel
import com.wangzan101.mika.core.model.VideoModelError
import com.wangzan101.mika.core.model.VideoOutput
import com.wangzan101.mika.core.model.VideoRequest
import kotlinx.coroutines.CancellationException

/**
 * Mika Dev:图片模型按顺序用:主服务商失败(连不上、额度、报错、不支持这次请求)就自动换下一家。
 * 内容被拒不换(换家也多半被拒)。
 */
class FallbackImageModel(private val models: List<ImageModel>) : ImageModel {
    init { require(models.isNotEmpty()) }
    override val name: String get() = models.first().name
    override val capabilities get() = models.first().capabilities

    override suspend fun generate(request: ImageRequest): ImageResponse {
        models.forEachIndexed { i, m ->
            try {
                return m.generate(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError.ContentRefused) {
                throw e
            } catch (e: Exception) {
                if (i == models.lastIndex) throw e
            }
        }
        error("unreachable")
    }
}

/**
 * Mika Dev:视频模型按顺序用。只在服务商还没收下任务时换下一家(提交被拒、连不上、额度用完、模型不可用);
 * 已提交、或不确定有没有建任务时不换,免得同一个视频付两次钱。换到的那家参数不支持时,时长/比例/清晰度取它最接近的值。
 */
class FallbackVideoModel(private val models: List<VideoModel>) : VideoModel {
    init { require(models.isNotEmpty()) }
    override val name: String get() = models.first().name
    override val capabilities: VideoCapabilities get() = models.first().capabilities

    override suspend fun generate(request: VideoRequest, onProgress: suspend (VideoJobStage) -> Unit): VideoOutput {
        models.forEachIndexed { i, m ->
            var submitted = false
            try {
                return m.generate(if (i == 0) request else fit(request, m.capabilities)) { stage ->
                    if (stage == VideoJobStage.Submitted) submitted = true
                    onProgress(stage)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (submitted || e is VideoModelError.Unconfirmed || e is ModelError.ContentRefused || i == models.lastIndex) throw e
            }
        }
        error("unreachable")
    }

    private fun fit(r: VideoRequest, caps: VideoCapabilities): VideoRequest {
        val d = if (caps.durationChoices.isNotEmpty()) caps.durationChoices.minByOrNull { kotlin.math.abs(it - r.durationSec) } ?: r.durationSec
        else r.durationSec.coerceIn(caps.durations.first, caps.durations.last)
        val a = r.aspect.takeIf { it in caps.aspects } ?: caps.aspects.first()
        val res = r.resolution.takeIf { it in caps.resolutions } ?: caps.resolutions.first()
        return r.copy(
            durationSec = d, aspect = a, resolution = res,
            style = r.style?.takeIf { it in caps.styles }, skill = r.skill?.takeIf { caps.skills.isNotEmpty() },
            lastFrame = r.lastFrame?.takeIf { caps.supportsLastFrame },
            references = r.references.take(caps.maxReferenceImages),
        )
    }
}
