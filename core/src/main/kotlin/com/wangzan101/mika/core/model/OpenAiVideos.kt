package com.wangzan101.mika.core.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/**
 * OpenAI 兼容的视频接口(`/videos`,Sora 同款),任何地址都认,给自建 / 中转网关用(Mika Dev 自加)。
 * 登记在 [VideoBackends.all] 里排在官方协议后面:火山方舟的官方地址仍走 [ArkSeedance]。
 */
object OpenAiVideos : VideoBackend {
    override val id = "openai-videos"
    override val modelHint = "sora-2"

    override fun serves(baseUrl: String): Boolean {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == "https" || url.scheme == "http"
    }

    // Mika Dev:按用户网关文档(2026-12-04):时长 5/8/10(基础模型),20-60 为多段拼接模型;仅 720p;比例 5 种;画风/运镜预设
    override fun capabilities(model: String): VideoCapabilities = VideoCapabilities(
        durations = 5..60,
        aspects = setOf("16:9", "9:16", "1:1", "4:3", "3:4"),
        resolutions = setOf("720p"),
        supportsFirstFrame = true,
        firstFrameKeepsAspect = false,
        supportsAudio = true,
        durationChoices = durationChoices(model),
        styles = STYLES,
        skills = SKILLS,
        supportsLastFrame = true,
        maxReferenceImages = 4,
    )

    /** 模型框可填多个 ID(逗号分隔):第一个是基础模型(5/8/10 秒),其余按 ID 里的秒数(如 xxx-20s)对应长视频。 */
    internal fun models(model: String): List<String> = model.split(',', '，', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    internal fun longSeconds(id: String): Int? =
        Regex("(\\d{2})\\s*(s|sec|秒)?").findAll(id).mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in setOf(20, 30, 40, 50, 60) }

    private fun durationChoices(model: String): List<Int> {
        val ids = models(model)
        val long = ids.drop(1).mapNotNull { longSeconds(it) }
        return (listOf(5, 8, 10) + long).distinct().sorted()
    }

    /** 这次时长该用哪个模型 ID。 */
    internal fun modelFor(model: String, seconds: Int): String {
        val ids = models(model)
        if (seconds <= 10 || ids.size <= 1) return ids.firstOrNull().orEmpty()
        return ids.drop(1).firstOrNull { longSeconds(it) == seconds } ?: ids.first()
    }

    val STYLES = listOf("cinematic_realistic", "2d_anime", "3d_xianxia", "american_comic", "cyberpunk_neon", "ecommerce_ugc")
    val SKILLS = listOf(
        "occlusion_wipe", "cut_on_action", "match_cut", "whip_pan", "dolly_zoom_oner", "over_shoulder_axis",
        "rack_focus_mood", "action_choreography", "micro_drama_hook", "xianxia_speed_ramp", "tvc_product_hero",
        "emotion_micro_acting", "spatial_blocking_continuity",
    )

    override fun create(endpoint: VideoEndpoint): VideoModel = OpenAiVideosModel(
        endpoint.baseUrl, endpoint.apiKey, endpoint.model, capabilities(endpoint.model), endpoint.http, endpoint.headers,
    )
}

/**
 * POST `/videos` 提交(无首帧发 JSON,有首帧发 multipart 带 `input_reference`);GET `/videos/{id}` 轮询,
 * 状态 queued / in_progress / completed / failed;完成后优先用返回里的链接(url / video_url),没有就 GET `/videos/{id}/content` 取字节。
 * 计费安全照 [ArkSeedanceModel]:提交不自动重发,断线抛 [VideoModelError.Unconfirmed];放弃时尽力 DELETE。
 */
class OpenAiVideosModel(
    baseUrl: String,
    private val apiKey: String,
    private val model: String,
    override val capabilities: VideoCapabilities,
    private val http: OkHttpClient,
    private val headers: Map<String, String> = emptyMap(),
    private val pollMs: Long = 5_000,
    private val timeoutMs: Long = 30 * 60_000,
) : VideoModel {
    override val name: String get() = model
    private val root = baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonType = "application/json".toMediaType()
    private val submitHttp = http.newBuilder().retryOnConnectionFailure(false).build()

    override suspend fun generate(request: VideoRequest, onProgress: suspend (VideoJobStage) -> Unit): VideoOutput {
        if (request.prompt.isBlank()) throw VideoModelError.Unsupported("prompt is empty")
        val jobId = submit(request)
        val done = try {
            onProgress(VideoJobStage.Submitted)
            withTimeoutOrNull(timeoutMs) { poll(jobId, onProgress) }
        } catch (e: CancellationException) {
            abandon(jobId); throw e
        } catch (e: Exception) {
            if (e !is VideoModelError.Failed && e !is VideoModelError.Timeout) abandon(jobId)
            throw e
        }
        if (done == null) {
            abandon(jobId)
            throw VideoModelError.Timeout("video job did not finish within ${timeoutMs / 60_000} minutes")
        }
        val durationMs = request.durationSec.toLong() * 1000L
        val link = done.url?.let { absolute(it) }
        val rootUrl = root.toHttpUrlOrNull()
        if (link != null && link.host != rootUrl?.host) return VideoOutput(url = link.toString(), jobId = jobId, durationMs = durationMs)
        // 同一网关的链接(含 /v1/media/xxx.mp4 这种相对地址)可能要鉴权:带 Key 自己下
        return VideoOutput(bytes = download(link?.toString() ?: "$root/videos/$jobId/content"), jobId = jobId, durationMs = durationMs)
    }

    private fun size(request: VideoRequest): String {
        val short = when (request.resolution) { "480p" -> 480; "1080p" -> 1080; else -> 720 }
        val long = short * 16 / 9
        return when (request.aspect) {
            "9:16" -> "${short}x$long"
            "1:1" -> "${short}x$short"
            else -> "${long}x$short"
        }
    }

    private suspend fun submit(request: VideoRequest): String {
        // 先按「比例式」网关发(size=16:9、duration 数字,部分中转网关这样收);服务商以 400/422 拒收参数(任务没建)时,再按 OpenAI 的 宽x高 发一次
        val first = post(request, ratioStyle = true)
        val r = if (first.status == 400 || first.status == 422) post(request, ratioStyle = false) else first
        if (r.status !in 200..299) throw ModelHttp.openAiError(r.status, r.retryAfter, r.body, model)
        val o = parse(r.body)
        return str(o, "id") ?: str(o, "task_id") ?: (o["data"] as? JsonObject)?.let { str(it, "id") ?: str(it, "task_id") }
            ?: throw VideoModelError.BadResponse("no video id")
    }

    private fun dataUrl(bytes: ByteArray, mime: String): String =
        "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(bytes)

    private suspend fun post(request: VideoRequest, ratioStyle: Boolean): RawResponse {
        // Mika Dev 第15版:按网关新格式发 JSON:seconds 字符串 + aspect_ratio(不再把 size 写成 16:9,那样比例会错);
        // 首帧/尾帧/参考图用 data URL;被 400/422 拒时退回 OpenAI 原生:seconds + size=宽x高
        val useModel = OpenAiVideos.modelFor(model, request.durationSec)
        val body = buildJsonObject {
            if (useModel.isNotBlank()) put("model", useModel)
            put("prompt", request.prompt)
            put("seconds", request.durationSec.toString())
            if (ratioStyle) {
                put("aspect_ratio", request.aspect)
                request.style?.let { put("style_preset", it) }
                request.customStyle?.let { put("custom_style", it) }
                request.skill?.let { put("skill_preset", it) }
                request.customSkill?.let { put("custom_skill", it) }
            } else put("size", size(request))
            request.firstFrame?.let { put("image", dataUrl(it, (request.firstFrameMime ?: "image/jpeg").lowercase())) }
            request.lastFrame?.let { put("last_frame", dataUrl(it, (request.lastFrameMime ?: "image/jpeg").lowercase())) }
            if (request.references.isNotEmpty()) put("reference_images", kotlinx.serialization.json.JsonArray(
                request.references.map { (b, m) -> JsonPrimitive(dataUrl(b, m.lowercase())) }))
        }.toString().toRequestBody(jsonType)
        val req = Request.Builder().url("$root/videos").withHeaders(headers)
            .headerOrReject("Authorization", "Bearer $apiKey").post(body).build()
        return try {
            HttpSupport.execute(submitHttp, req)
        } catch (e: ModelError.Network) {
            val c = e.cause
            if (c is UnknownHostException || c is ConnectException || c is NoRouteToHostException) throw e
            throw VideoModelError.Unconfirmed(e)
        }
    }

    private class Done(val url: String?)

    private suspend fun poll(jobId: String, onProgress: suspend (VideoJobStage) -> Unit): Done {
        var last = VideoJobStage.Submitted
        var errors = 0
        while (true) {
            delay(pollMs)
            val r = try {
                HttpSupport.execute(http, video(jobId).get().build())
            } catch (e: ModelError) {
                if (e.transient() && ++errors <= MAX_POLL_ERRORS) continue
                throw e
            }
            if (r.status !in 200..299) {
                val err = ModelHttp.openAiError(r.status, r.retryAfter, r.body, model)
                if (err.transient() && ++errors <= MAX_POLL_ERRORS) continue
                throw err
            }
            errors = 0
            val o = parse(r.body)
            when (str(o, "status")?.lowercase()) {
                "completed", "succeeded", "success" -> return Done(str(o, "url") ?: str(o, "video_url")
                    ?: listOf("result", "content", "data", "output").firstNotNullOfOrNull { k ->
                        (o[k] as? JsonObject)?.let { str(it, "url") ?: str(it, "video_url") }
                    })
                "failed", "error" -> {
                    val err = o["error"] as? JsonObject
                    throw VideoModelError.Failed((err?.let { str(it, "message") } ?: "video task failed").take(300))
                }
                "cancelled", "canceled" -> throw VideoModelError.Failed("video task was cancelled")
                "expired" -> throw VideoModelError.Timeout("video task expired")
                "queued", "pending", "submitted" -> if (last != VideoJobStage.Queued && last != VideoJobStage.Running) {
                    last = VideoJobStage.Queued; onProgress(last)
                }
                else -> if (last != VideoJobStage.Running) { last = VideoJobStage.Running; onProgress(last) }
            }
        }
    }

    private fun absolute(link: String): okhttp3.HttpUrl? {
        val base = root.toHttpUrlOrNull() ?: return link.toHttpUrlOrNull()
        return link.toHttpUrlOrNull() ?: base.resolve(link)
    }

    private suspend fun download(url: String): ByteArray {
        val req = Request.Builder().url(url).withHeaders(headers)
            .headerOrReject("Authorization", "Bearer $apiKey").get().build()
        return try {
            withContext(Dispatchers.IO) {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw ModelError.Server(resp.code, resp.body?.string()?.take(200))
                    val body = resp.body ?: throw VideoModelError.BadResponse("empty video content")
                    val out = ByteArrayOutputStream()
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_VIDEO_BYTES) throw VideoModelError.BadResponse("video larger than ${MAX_VIDEO_BYTES / 1_000_000} MB")
                            out.write(buf, 0, n)
                        }
                    }
                    out.toByteArray()
                }
            }
        } catch (e: IOException) {
            throw HttpSupport.networkError(http, req, e)
        }
    }

    private suspend fun abandon(jobId: String) {
        withContext(NonCancellable) {
            withTimeoutOrNull(5_000L) { runCatching { HttpSupport.execute(http, video(jobId).delete().build()) } }
        }
    }

    private fun video(jobId: String): Request.Builder = Request.Builder().url("$root/videos/$jobId")
        .withHeaders(headers).headerOrReject("Authorization", "Bearer $apiKey")

    private fun parse(body: String): JsonObject =
        runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse { throw VideoModelError.BadResponse("bad video response") }

    private fun str(o: JsonObject, key: String): String? = (o[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun ModelError.transient(): Boolean =
        this is ModelError.Network || this is ModelError.RateLimited || (this is ModelError.Server && status >= 500)

    companion object {
        private const val MAX_POLL_ERRORS = 5
        private const val MAX_VIDEO_BYTES = 300_000_000L
    }
}
