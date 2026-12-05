package com.wangzan101.mika.voice.cascade

import android.content.Context
import android.util.Log
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.frontdesk.DeskBackground
import com.wangzan101.mika.core.frontdesk.LlmBrain
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.TtsCapabilities
import com.wangzan101.mika.core.model.TtsRequest
import com.wangzan101.mika.core.model.usage.ConversationMeter
import com.wangzan101.mika.frontdesk.deskModel
import com.wangzan101.mika.settings.VoiceSettings
import com.wangzan101.mika.voice.Pcm16
import com.wangzan101.mika.voice.model.CallEngine
import com.wangzan101.mika.voice.model.SttSelection
import com.wangzan101.mika.voice.model.SttSelectionController
import com.wangzan101.mika.voice.model.VoiceErrorCategory
import com.wangzan101.mika.voice.model.VoiceModelEnvironment
import com.wangzan101.mika.voice.model.VoiceModelError
import com.wangzan101.mika.voice.model.VoiceModelRef
import com.wangzan101.mika.voice.model.VoiceSelections
import com.wangzan101.mika.voice.model.adapters.SttHooks
import com.wangzan101.mika.voice.ondevice.OnDeviceCatalog

/** Which call is asking: the in-app voice call or an AI phone call (which may have its own models). */
enum class CallUse { InApp, Phone }

/** Why a standard call cannot start; each one has a settings page that fixes it. */
enum class StandardBlocker { NoListenModel, ListenNotConfigured, NoSpeakModel, SpeakNotConfigured, NoThinkModel }

/**
 * Builds standard (listen → think → speak) calls from the voice selections. Device speech recognition cannot hear
 * a call's audio, so listening always uses a service model.
 */
class CascadeEngine(private val context: Context, private val environment: VoiceModelEnvironment = VoiceModelEnvironment.get(context)) {
    private val selections: VoiceSelections get() = environment.catalog.state.value.selections

    fun engine(use: CallUse): CallEngine = when (use) {
        CallUse.InApp -> selections.resolvedEngine
        CallUse.Phone -> selections.resolvedCallEngine
    }

    /**
     * 通话听写用哪个模型。手机自带识别听不到通话的声音;本机语音包第一版也不用(出字太慢,
     * 比如 Whisper 5 秒语音要 4 秒左右),只有它们时得到 [StandardBlocker.NoListenModel]。
     */
    fun listenRef(use: CallUse): VoiceModelRef? {
        val shared = (selections.stt as? SttSelection.Model)?.ref
            ?.takeIf { it != SttSelectionController.SYSTEM_STT_REF && !OnDeviceCatalog.isOnDevice(it) }
        return when (use) {
            CallUse.InApp -> shared
            CallUse.Phone -> when (val own = selections.callStt) {
                null -> shared
                // AI 电话自己选的是语音包:照实说没有可用的,不悄悄改用语音输入那一个
                else -> own.takeUnless(OnDeviceCatalog::isOnDevice)
            }
        }
    }

    fun speakRef(use: CallUse): VoiceModelRef? = when (use) {
        CallUse.InApp -> selections.tts
        CallUse.Phone -> selections.callTts ?: selections.tts
    }

    /** The phone's own voice when calls have their own speak model, else the voice chosen for reading aloud. */
    private fun voice(use: CallUse): String? =
        selections.callTtsVoice.takeIf { use == CallUse.Phone && selections.callTts != null && it.isNotBlank() }
            ?: VoiceSettings.get(context).state.value.voice.takeIf { it.isNotBlank() && !(use == CallUse.Phone && selections.callTts != null) }

    /** 和前台用同一个思考模型(见 [deskModel])。 */
    private fun thinkModel(): ChatModel? = deskModel(context)

    /** The first thing missing, or null when a standard call can start. Reads no secrets. */
    fun blocker(use: CallUse): StandardBlocker? {
        val listen = listenRef(use) ?: return StandardBlocker.NoListenModel
        if (!configured(listen)) return StandardBlocker.ListenNotConfigured
        val speak = speakRef(use) ?: return StandardBlocker.NoSpeakModel
        if (!configured(speak)) return StandardBlocker.SpeakNotConfigured
        if (thinkModel() == null) return StandardBlocker.NoThinkModel
        return null
    }

    private fun configured(ref: VoiceModelRef): Boolean = runCatching {
        val snapshot = environment.catalog.state.value
        val service = snapshot.services.firstOrNull { it.id == ref.serviceId } ?: return false
        snapshot.models.any { it.serviceId == ref.serviceId && it.id == ref.modelId } &&
            environment.accountResolver.credentialsConfigured(service)
    }.getOrDefault(false)

    /**
     * Opens a standard call. [instructions] are the call's own rules (phone policy, or the in-app voice rules);
     * [tools] are offered to the thinking model and surface as function calls. Throws [VoiceModelError] when
     * something is missing. [prior] seeds the thinking model's history with the conversation so far (only when the
     * brain has none yet); [background] is fetched before every model call (the front desk's task board and memory).
     */
    fun open(
        use: CallUse,
        instructions: String,
        tools: List<ToolSpec>,
        language: String?,
        prior: List<Turn> = emptyList(),
        background: DeskBackground? = null,
        meter: ConversationMeter? = null,
        /** Mika Dev:电话的思考模型(沿用「通话方式 › 想」的选择,按本通电话的思考档位建);null 用前台模型。 */
        thinkOverride: ChatModel? = null,
    ): CascadeVoiceSession {
        blocker(use)?.let { throw VoiceModelError.IncompleteConfig("Standard call is not ready: $it") }
        val listen = listenRef(use)!!
        // 电话要的是快:主模型设了深度思考(max)时一句回复要好几秒,电话里统一用 low
        val think = thinkOverride ?: (if (use == CallUse.Phone) deskModel(context, mainEffort = "low") else thinkModel())
            ?: throw VoiceModelError.IncompleteConfig("No chat model")
        // 选的就是朗读/语音输入那一个时带上它的备援链(见 backupsFor),AI 电话自己另选的不带
        val speakOne = speaker(use)
        // 备援链里的本机语音包通话也不用
        val listenBackups = environment.stt.backupsFor(listen).filterNot(OnDeviceCatalog::isOnDevice)
        // 口语说明只放一次:前台的口语提示词自己已经带着。
        val system = if (instructions.startsWith(LlmBrain.SPOKEN_STYLE)) instructions else LlmBrain.SPOKEN_STYLE + "\n\n" + instructions
        val brain = LlmBrain(think, system, tools, background = background, log = { Log.w(TAG, it) }, recordRequest = use == CallUse.InApp)
        brain.seed(prior)
        val s = selections
        return CascadeVoiceSession(
            brain = brain,
            listen = { feed -> environment.stt.start(context, listen, language, SttHooks(recorder = feed), listenBackups) },
            speak = speakOne,
            // 电话断句要快：对方说完 0.7 秒就算一句（设置里的静音时长是给 App 里语音通话的，更短时照用户的）
            silenceMs = (if (use == CallUse.Phone) minOf(s.silenceMs, PHONE_SILENCE_MS) else s.silenceMs)
                .coerceIn(VoiceSelections.MIN_SILENCE_MS, VoiceSelections.MAX_SILENCE_MS),
            // 运营商电话会把 Mika 自己的声音回传过来，桥接播放也比计划晚：不让回声打断 Mika，说完后再忽略一段回声尾巴；
            // 实测回声比 Mika 送出的声音晚不到 1 秒：完全不听的尾巴 1.5 秒，再 1.5 秒只认更响更长的声音。
            // 电话下行比手机麦克风小得多，开口门槛放低
            bargeIn = s.bargeIn && use != CallUse.Phone,
            echoTailMs = if (use == CallUse.Phone) PHONE_ECHO_TAIL_MS else 0L,
            strictTailMs = if (use == CallUse.Phone) PHONE_STRICT_TAIL_MS else 0L,
            maxUtteranceMs = if (use == CallUse.Phone) PHONE_MAX_UTTERANCE_MS else 30_000,
            minStartLevel = if (use == CallUse.Phone) PHONE_MIN_START_LEVEL else null,
            // 相对门限：说话中低于这句话音量的 15% 算静音（对方那头的背景声不再把一句话拖住）；
            // 底噪下限压到 2e-5，电话下行底噪（约 3e-5）才跟得上
            relativeKeep = if (use == CallUse.Phone) PHONE_RELATIVE_KEEP else 0f,
            minFloor = if (use == CallUse.Phone) PHONE_MIN_FLOOR else null,
            log = { tag, message -> Log.i(tag, message) },
            meter = meter,
        )
    }

    /** 用这条用途选的朗读模型合成一句,出 PCM。通话里和拨号前的预合成([prefetcher])共用。 */
    private fun speaker(use: CallUse): suspend (String) -> CascadeVoiceSession.PcmAudioOut {
        val tts = environment.tts.createSpeaker(context, speakRef(use)!!, TtsCapabilities())
        val voice = voice(use)
        val speed = VoiceSettings.get(context).state.value.speed.takeIf { it > 0f && it != 1f }
        return { text ->
            val response = tts.synthesize(TtsRequest(text, voice = voice, speed = speed, format = "wav"))
            val wav = Pcm16.parseWav(response.bytes)
                ?: throw VoiceModelError.Protocol(VoiceErrorCategory.UNSUPPORTED, "Speech is not WAV audio")
            CascadeVoiceSession.PcmAudioOut(Pcm16.toBytes(wav.samples), wav.sampleRate)
        }
    }

    /**
     * Mika Dev:拨号时就开始合成要说的句子(开场、来意、垫话),接通后交给通话([CascadeVoiceSession.adoptPrefetched])。
     * [ttsText] 是朗读前的改写,要和通话里一致。朗读没配好时为 null。
     */
    fun prefetcher(use: CallUse, scope: kotlinx.coroutines.CoroutineScope, ttsText: (String) -> String): SpeechPrefetch? =
        runCatching { if (speakRef(use) == null) null else SpeechPrefetch(speaker(use), ttsText, scope) }
            .onFailure { Log.w(TAG, "prefetch speaker failed: ${it.message}") }.getOrNull()

    private companion object {
        const val TAG = "MikaCascade"
        /** 电话线路回传 Mika 自己声音的尾巴：Mika 说完后这段时间内的声音不当成对方开口。 */
        const val PHONE_ECHO_TAIL_MS = 1_500L
        /** 回声尾巴之后再这么久，只认比回声更响、更长的声音。 */
        const val PHONE_STRICT_TAIL_MS = 1_500L
        /** 一句话最长 10 秒就强制结束，交给识别和模型。 */
        const val PHONE_MAX_UTTERANCE_MS = 10_000
        /** 运营商下行比手机麦克风小得多：按实测，电话里对方说话的电平常在 0.004–0.02。 */
        const val PHONE_MIN_START_LEVEL = 0.004f
        const val PHONE_SILENCE_MS = 700
        const val PHONE_RELATIVE_KEEP = 0.15f
        const val PHONE_MIN_FLOOR = 0.00002f
    }
}
