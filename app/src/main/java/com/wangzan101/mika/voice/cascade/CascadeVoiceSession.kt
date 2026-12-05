package com.wangzan101.mika.voice.cascade

import com.wangzan101.mika.calls.CallRealtimeSession
import com.wangzan101.mika.calls.VolcRealtimeEvent
import com.wangzan101.mika.calls.VolcRealtimeException
import com.wangzan101.mika.calls.persona.CallPlan
import com.wangzan101.mika.calls.persona.CallPlanner
import com.wangzan101.mika.calls.persona.PhoneScript
import com.wangzan101.mika.calls.persona.TurnDecision
import com.wangzan101.mika.core.frontdesk.DeskBrain
import com.wangzan101.mika.core.frontdesk.ReplyContext
import com.wangzan101.mika.core.model.usage.ConversationMeter
import com.wangzan101.mika.voice.Pcm16
import com.wangzan101.mika.voice.SpeechEvent
import com.wangzan101.mika.voice.SpeechFailure
import com.wangzan101.mika.voice.SpeechSession
import com.wangzan101.mika.voice.model.VoiceErrorCategory
import com.wangzan101.mika.voice.model.VoiceModelError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

/** What one utterance turned into. */
private sealed interface Heard {
    data class Text(val text: String) : Heard
    data class Failed(val error: Throwable?) : Heard
}

/**
 * A standard (listen → think → speak) call behind the same seam as a realtime voice model, so the phone bridge and
 * the in-app voice call drive it unchanged.
 *
 * - Listen: incoming 16 kHz PCM is cut into utterances by loudness ([UtteranceDetector]); each utterance is fed to
 *   its own speech-to-text session through a [FeedRecorder] and closed after [silenceMs] of quiet.
 * - Think: finished utterances, in order, go to the [brain]. Utterances that finish while the user is already talking
 *   again are held and joined with the next one, so one thought gets one reply.
 * - Speak: reply text is cut at sentence marks and commas, each piece is synthesized and sent as 24 kHz PCM, paced
 *   so at most [aheadMs] of audio is queued ahead of real time.
 *
 * When the other side talks over the assistant ([bargeIn]) the reply stops; without barge-in, input is ignored while
 * the assistant is audible.
 */
class CascadeVoiceSession internal constructor(
    private val brain: DeskBrain,
    private val listen: (FeedRecorder) -> SpeechSession,
    private val speak: suspend (String) -> PcmAudioOut,
    silenceMs: Int,
    private val bargeIn: Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = System::currentTimeMillis,
    private val aheadMs: Long = 5_000,
    private val chunkMs: Int = 100,
    private val maxFailures: Int = 3,
    meter: ConversationMeter? = null,
    /** Phone calls: the bridge plays behind [audibleUntil] and the line echoes it back; keep ignoring input this long after. */
    private val echoTailMs: Long = 0L,
    maxUtteranceMs: Int = 30_000,
    /** Absolute loudness needed to open a turn; null keeps the detector's default (tuned for a handset mic). */
    minStartLevel: Float? = null,
    /** Mika Dev:电话断句用的相对门限和底噪下限,见 [UtteranceDetector];0 / null 为作者原样。 */
    relativeKeep: Float = 0f,
    minFloor: Float? = null,
    /** Mika Dev:回声尾巴过后再多这么久只认更响、更长的声音(防回声误判成对方开口),不再完全不听。 */
    private val strictTailMs: Long = 0L,
    /**
     * 诊断日志(标签、内容)。默认不记:单元测试在 JVM 上跑,android.util.Log 没有实现,一调就抛异常;
     * 真机由 [CascadeEngine] 接到 logcat。
     */
    private val log: (tag: String, message: String) -> Unit = { _, _ -> },
) : CallRealtimeSession {
    /** Synthesized speech: 16-bit mono PCM at [sampleRate]. */
    class PcmAudioOut(val pcm: ByteArray, val sampleRate: Int)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher + (meter ?: EmptyCoroutineContext))
    private val out = Channel<VolcRealtimeEvent>(Channel.UNLIMITED)
    override val events: Flow<VolcRealtimeEvent> = out.receiveAsFlow()
    override val inputSampleRate: Int get() = INPUT_RATE
    override val outputSampleRate: Int get() = OUTPUT_RATE
    override val inputChunkBytes: Int get() = INPUT_RATE / 50 * 2

    private val lock = Any()
    private val detector = if (minStartLevel != null)
        UtteranceDetector(silenceMs, INPUT_RATE, maxUtteranceMs = maxUtteranceMs, minStart = minStartLevel, minKeep = minStartLevel * 0.7f,
            relativeKeep = relativeKeep, minFloor = minFloor ?: UtteranceDetector.DEFAULT_MIN_FLOOR)
    else UtteranceDetector(silenceMs, INPUT_RATE, maxUtteranceMs = maxUtteranceMs)
    private var levelLogAt = 0L
    private var levelMax = 0f
    private val prefetched = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<PcmAudioOut>>()

    /**
     * Starts synthesizing [text] now so the opening line is ready the moment the audio bridge opens.
     * Mika Dev:预合成的音频整通电话都留着(同一句再说不用再合成);合成失败的那句下次重来。
     */
    fun prefetchSpeech(text: String) {
        if (closed || text.isBlank()) return
        pieces(text).forEach { piece ->
            val old = prefetched[piece]
            if (old == null || (old.isCompleted && old.getCompletionExceptionOrNull() != null)) {
                prefetched[piece] = scope.async { speak(ttsText(piece)) }
            }
        }
    }

    /** Mika Dev:拨号时已经开始合成的句子([SpeechPrefetch]),接通后并进来;这里已有的不覆盖。 */
    fun adoptPrefetched(prefetch: SpeechPrefetch) {
        prefetch.cache.forEach { (piece, audio) -> prefetched.putIfAbsent(piece, audio) }
    }

    /** [text] 的每一段都已合成好(等它们合成完);有一段没有或失败为 false。 */
    private suspend fun prefetchedReady(text: String): Boolean = pieces(text).all { piece ->
        val d = prefetched[piece] ?: return@all false
        runCatching { d.await() }.isSuccess
    }

    // ---- Mika Dev:人设与预合成计划器 ----
    /** 本通电话按人设说话:朗读前口语化([PhoneScript.speakable])、显示去掉语气标签、自称秘书。 */
    @Volatile private var persona = false
    /** 外拨有任务时的计划器:对方说完一句先让它(Jev)选预合成的话,选不中再交给 [brain] 现想。 */
    @Volatile private var planner: CallPlanner? = null
    @Volatile private var lastHeard = ""
    private var nextBranches: Job? = null

    /**
     * 接上人设和计划器。计划器一建好就有代码拼的开场、来意、垫话和通用句([CallPlanner.quick]),这里先确保都在合成;
     * 模型写的完整计划([plan])好了以后再把新分支、常驻问答预合成,模型写的来意合成好了、对方还没听到来意时换上它。
     * 在开场白之前调。
     */
    fun attachPersona(planner: CallPlanner?, plan: Deferred<CallPlan?>?, persona: Boolean) {
        this.persona = persona || planner != null
        this.planner = planner
        planner?.quick?.texts()?.forEach(::prefetchSpeech)
        if (plan != null) scope.launch {
            val p = runCatching { plan.await() }.getOrNull() ?: return@launch
            p.texts().forEach(::prefetchSpeech)
            log("MikaPersona", "prefetched ${p.texts().size} planned lines")
            val better = p.altPurpose
            if (planner != null && better.isNotBlank() && better != p.purpose) {
                prefetchSpeech(better)
                if (prefetchedReady(better)) planner.adoptPurpose(better)
            }
        }
    }

    /** 送去朗读的文字:人设通话按嘴上说的写法改(号码分组、6:30→六点半);语气标签保留。 */
    private fun ttsText(piece: String): String = if (persona) PhoneScript.speakable(piece) else piece

    /** 显示用:去掉 Fish 语气标签。 */
    private fun shown(piece: String): String = if (persona) PhoneScript.untag(piece).trim() else piece

    /** 对方说完一句:先问计划器,能直接播预合成的就播,不然垫一句再让模型现想。 */
    private suspend fun planned(p: CallPlanner, text: String, ctx: ReplyContext) {
        p.heard(text)
        val decision = try {
            p.turn(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("MikaPersona", "planner turn failed: ${e.message}")
            // 垫一句(已预合成)再现想,不让对方干等
            TurnDecision.Live(p.fillerFor(text), "low", "planner failed")
        }
        log("MikaPersona", "turn: ${decision::class.simpleName} ${(decision as? TurnDecision.Say)?.id.orEmpty()}")
        when (decision) {
            is TurnDecision.Quiet -> brain.heard(text)
            is TurnDecision.Say -> {
                brain.heard(text)
                val ack = decision.ack?.takeIf { it.isNotBlank() }
                if (ack != null) ctx.say(ack + "\n")
                ctx.say(decision.say)
                val said = listOfNotNull(ack, decision.say).joinToString("")
                brain.remember(said)
                p.said(said)
                if (decision.end) log("MikaPersona", "planned line ends the call: ${decision.id}")
            }
            is TurnDecision.Live -> {
                if (decision.filler.isNotBlank()) ctx.say(decision.filler + "\n")
                val buf = StringBuilder()
                brain.reply(text, object : ReplyContext {
                    override suspend fun say(delta: String) { buf.append(delta); ctx.say(delta) }
                    override suspend fun callTool(name: String, arguments: JsonObject): JsonObject? = ctx.callTool(name, arguments)
                })
                p.said(listOf(decision.filler, buf.toString()).filter { it.isNotBlank() }.joinToString(""))
            }
        }
        // 后台预测下一轮对方会说什么,新分支先合成好
        synchronized(lock) {
            nextBranches?.cancel()
            nextBranches = scope.launch {
                runCatching { p.next() }.getOrNull()?.forEach { prefetchSpeech(it.say) }
            }
        }
    }
    @Volatile private var closed = false
    @Volatile private var muted = false

    // Listening state, guarded by [lock].
    private var recorder: FeedRecorder? = null
    private var speech: SpeechSession? = null
    private var turnSerial = 0
    private val turns = Channel<Pair<Int, CompletableDeferred<Heard>>>(Channel.UNLIMITED)
    private var held = ""
    /** 开了头、还没想完的用户话数:有这样的话在,说明用户在说或刚说完还没回。 */
    private var unheard = 0

    // Speaking state.
    @Volatile private var reply: Job? = null
    /**
     * 开场白(和道别)这段回复:对方一接起来常先说一句「喂」,开场白还没出声时不被它打断;
     * Mika 想好的回复也不打断它,排在它后面说:声音已经全部送出、还没播完时也一样。
     * 只有开场白已经在播、对方插话时才停。guarded by lock
     */
    private var greeting: Job? = null
    // Keep cancelled replies until they finish, even if a replacement is itself interrupted while waiting.
    private val replyJobs = mutableSetOf<Job>() // guarded by lock
    // 等着说的后台消息及各自的收尾回调:手上的回复说完、用户也没在说时才轮到;排着的用户插话也不丢。guarded by lock
    private val notices = ArrayDeque<Pair<String, (Boolean) -> Unit>>()
    @Volatile private var audibleUntil = 0L
    private val failures = AtomicInteger(0)
    private val callIds = AtomicInteger(0)
    /** Call ids stay unique across reconnects (the in-app call never accepts a replayed id). */
    private val sessionTag = java.util.UUID.randomUUID().toString().take(8)
    private val pendingTools = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val orphanedTools = ConcurrentHashMap<String, String>()

    init {
        scope.launch { thinkLoop() }
    }

    override fun sendPcm16(bytes: ByteArray, byteCount: Int): Boolean {
        if (closed) return false
        val samples = Pcm16.toSamples(bytes, byteCount)
        synchronized(lock) {
            if (muted) return true
            val audible = isAudible()
            val now = clock()
            levelMax = maxOf(levelMax, Pcm16.level(samples))
            if (now - levelLogAt >= 1_000L) {
                log("MikaCascade", "in level max=${levelMax} floor=${detector.floor} audible=$audible inSpeech=${detector.inSpeech}")
                levelLogAt = now
                levelMax = 0f
            }
            if (audible && !bargeIn) {
                if (detector.inSpeech) endUtterance(cancel = true)
                return true
            }
            // 回声尾巴过后的一小段:还可能有迟到的回声,只认更响、更长的声音(barge-in 的门限)
            val strict = audible || (strictTailMs > 0L && audibleUntil > 0L && audibleUntil + echoTailMs + strictTailMs > now)
            var at = 0
            while (at < samples.size) {
                val end = minOf(samples.size, at + FRAME)
                val frame = samples.copyOfRange(at, end)
                at = end
                when (detector.push(frame, strict = strict)) {
                    UtteranceDetector.Signal.Start -> startUtterance(detector.takePreroll())
                    UtteranceDetector.Signal.Speech -> recorder?.feed(frame)
                    UtteranceDetector.Signal.End -> endUtterance(cancel = false)
                    UtteranceDetector.Signal.None -> Unit
                }
            }
        }
        return true
    }

    override fun sendGreeting(text: String): Boolean {
        if (closed || text.isBlank()) return false
        synchronized(lock) {
            planner?.said(text)
            startReply {
                brain.remember(text)
                it.say(text)
            }
            greeting = reply
        }
        return true
    }

    override fun setMuted(muted: Boolean): Boolean {
        if (closed) return false
        synchronized(lock) {
            this.muted = muted
            if (muted && detector.inSpeech) endUtterance(cancel = true)
            if (muted) detector.reset()
        }
        return true
    }

    override fun sendToolResult(callId: String, result: JsonObject): Boolean {
        if (closed) return false
        pendingTools.remove(callId)?.let { return it.complete(result) }
        val name = orphanedTools.remove(callId) ?: return false
        // The reply that asked has been talked over; answer the result as a turn of its own.
        startReply { brain.lateResult(name, result, it) }
        return true
    }

    override fun sendNotice(text: String, ended: (spoken: Boolean) -> Unit): Boolean {
        if (closed || text.isBlank()) return false
        synchronized(lock) {
            notices.addLast(text to ended)
            nextNotice()
        }
        return true
    }

    /** 标准通话的汇报本来就是记进模型历史、由模型自己回的一轮(见 [DeskBrain.notice]),不是照念:提示走同一条路。 */
    override fun sendCue(text: String, ended: (spoken: Boolean) -> Unit): Boolean = sendNotice(text, ended)

    override fun sendUserText(text: String): Boolean {
        if (closed || text.isBlank()) return false
        startReply { brain.reply(text, it) }
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        val unspoken = synchronized(lock) {
            speech?.cancel()
            recorder?.cancel()
            speech = null
            recorder = null
            notices.toList().also { notices.clear() }
        }
        scope.cancel()
        // 没轮到说的消息也要有交代:算没说出去,调用方改走别的路
        unspoken.forEach { (_, ended) -> ended(false) }
        pendingTools.values.forEach { it.cancel() }
        out.trySend(VolcRealtimeEvent.Closed)
        out.close()
    }

    // ---- listen ----

    private var utteranceAt = 0L
    private fun startUtterance(preroll: ShortArray) {
        utteranceAt = clock()
        log("MikaCascade", "utterance start floor=${detector.floor}")
        interrupt(byUser = true)
        emit(VolcRealtimeEvent.UserSpeaking)
        val feed = FeedRecorder()
        val heard = CompletableDeferred<Heard>()
        val session = try {
            listen(feed)
        } catch (e: Exception) {
            heard.complete(Heard.Failed(e))
            null
        }
        recorder = feed
        speech = session
        feed.feed(preroll)
        unheard++
        turns.trySend(++turnSerial to heard)
        if (session != null) scope.launch {
            try {
                session.events.collect { event ->
                    when (event) {
                        is SpeechEvent.Final -> heard.complete(Heard.Text(event.text.trim()))
                        is SpeechEvent.Failed -> heard.complete(Heard.Failed(failureOf(event.why)))
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                heard.complete(Heard.Failed(e))
            }
            heard.complete(Heard.Text(""))
        }
    }

    private fun failureOf(why: SpeechFailure): Throwable? = when (why) {
        is SpeechFailure.Provider -> why.error
        is SpeechFailure.Unavailable -> VoiceModelError.IncompleteConfig("Speech recognition cannot listen to a call")
        else -> null
    }

    private fun endUtterance(cancel: Boolean) {
        val session = speech
        speech = null
        recorder = null
        if (cancel) {
            detector.reset()
            session?.cancel()
        } else {
            log("MikaCascade", "utterance end after ${clock() - utteranceAt}ms floor=${detector.floor}")
            session?.release()
            emit(VolcRealtimeEvent.UserSpeechEnded)
        }
    }

    // ---- think ----

    private suspend fun thinkLoop() {
        for ((serial, heard) in turns) {
            val result = heard.await()
            val current = synchronized(lock) { serial == turnSerial && !detector.inSpeech }
            val stop = try {
                think(result, current)
            } finally {
                // 这句想完了(回复已经起头,或没听清):用户这会儿不在说话的话,轮到排着的消息
                synchronized(lock) {
                    unheard--
                    nextNotice()
                }
            }
            if (stop) return
        }
    }

    /** Answers one finished utterance; true when a failure ends the call. */
    private fun think(result: Heard, current: Boolean): Boolean {
        when (result) {
            is Heard.Failed -> {
                emit(VolcRealtimeEvent.UserTranscriptionFailed)
                return fatal(result.error)
            }
            is Heard.Text -> {
                log("MikaCascade", "heard ${clock() - utteranceAt}ms after start, current=$current, text=${result.text.take(40)}")
                failures.set(0)
                val text = listOf(held, result.text).filter { it.isNotBlank() }.joinToString(" ")
                when {
                    text.isBlank() -> emit(VolcRealtimeEvent.UserTranscriptionEmpty)
                    !current -> held = text
                    else -> {
                        held = ""
                        emit(VolcRealtimeEvent.UserTranscript(text, isFinal = true, isCompleteFinal = true, isCurrentTurn = true))
                        lastHeard = text
                        val p = planner
                        if (p != null) startReply { planned(p, text, it) } else startReply { brain.reply(text, it) }
                    }
                }
                return false
            }
        }
    }

    /** Records one failure; true (and the call is failed) when it cannot recover. */
    private fun fatal(error: Throwable?): Boolean {
        val category = error?.let { VoiceModelError.from(it).category }
        val kind = when {
            category == VoiceErrorCategory.AUTH_FAILED || category == VoiceErrorCategory.MISSING_CREDENTIALS ||
                category == VoiceErrorCategory.INCOMPLETE_CONFIG || category == VoiceErrorCategory.UNSUPPORTED ->
                VolcRealtimeException.Kind.AUTH
            failures.incrementAndGet() >= maxFailures -> when (category) {
                VoiceErrorCategory.RATE_LIMITED -> VolcRealtimeException.Kind.RATE_LIMITED
                VoiceErrorCategory.TIMEOUT -> VolcRealtimeException.Kind.TIMEOUT
                else -> VolcRealtimeException.Kind.NETWORK
            }
            else -> return false
        }
        emit(VolcRealtimeEvent.Failed(VolcRealtimeException(kind)))
        return true
    }

    // ---- speak ----

    private fun isAudible(): Boolean = audibleUntil > 0L && audibleUntil + echoTailMs > clock()

    /**
     * Stops the current reply; the bridge is told so it drops audio already queued.
     * 开场白例外(见 [greeting]):[byUser] 为对方开口,开场白已经在播才停;Mika 自己的新回复不停开场白,
     * 开场白没播完之前都不停。Called under [lock].
     */
    private fun interrupt(byUser: Boolean) {
        val opening = greeting?.takeIf { it.isActive }
        if (opening != null && (!byUser || !isAudible())) {
            // 留着开场白,只撤掉排在它后面、还没出声的回复
            reply?.takeIf { it !== opening }?.cancel()
            reply = opening
            return
        }
        // 开场白这段回复已经结束,送出去的声音还没播完:新回复接在后面说,不清掉还没播的开场白
        if (!byUser && reply != null && reply === greeting && isAudible()) return
        greeting = null
        // 开场白后面排着回复时 reply 指向那条回复,开场白得一起停
        opening?.cancel()
        val job = reply ?: return
        reply = null
        job.cancel()
        if (isAudible()) emit(VolcRealtimeEvent.AssistantInterrupted)
        audibleUntil = 0
    }

    /**
     * 没在回复、用户也没在说(没有说到一半或刚说完还没回的话)时说下一条后台消息;
     * 不然就等(回复结束、用户这句想完时会再来叫)。Called under [lock].
     */
    private fun nextNotice() {
        if (closed || reply?.isActive == true || detector.inSpeech || unheard > 0) return
        val (text, ended) = notices.removeFirstOrNull() ?: return
        startReply(interruptCurrent = false, ended = ended) { brain.notice(text, it) }
    }

    /** [ended] 在这段回复收尾时回一次:完整说完为 true,被打断、出错或通话断了为 false。 */
    private fun startReply(
        interruptCurrent: Boolean = true,
        ended: ((Boolean) -> Unit)? = null,
        block: suspend (ReplyContext) -> Unit,
    ) {
        synchronized(lock) {
            // The new reply waits for the old one to unwind (it closes its tool calls in the brain's history).
            if (interruptCurrent) interrupt(byUser = false)
            val previous = replyJobs.toList()
            var spoken = false
            val next = scope.launch {
                previous.forEach { it.join() }
                try {
                    speakReply(block)
                    // 要交代说没说完的,等已经排出去的声音真的播完;这段里被插话打断照样算没说完
                    if (ended != null) while (isAudible()) delay(chunkMs.toLong())
                    spoken = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fatal(e)
                }
            }
            replyJobs += next
            next.invokeOnCompletion { cause ->
                synchronized(lock) {
                    replyJobs.remove(next)
                    nextNotice()
                }
                ended?.invoke(spoken && cause == null)
            }
            reply = next
        }
    }

    private suspend fun speakReply(block: suspend (ReplyContext) -> Unit) = coroutineScope {
        val pieces = Channel<String>(Channel.UNLIMITED)
        val splitter = SentenceSplitter()
        val player = launch { play(pieces) }
        val replyT0 = clock()
        var firstText = true
        val ctx = object : ReplyContext {
            override suspend fun say(delta: String) {
                if (firstText && delta.isNotBlank()) {
                    firstText = false
                    log("MikaCascade", "llm first text +${clock() - replyT0}ms")
                }
                splitter.push(delta).forEach { pieces.send(it) }
            }

            override suspend fun callTool(name: String, arguments: JsonObject): JsonObject? {
                val id = "cascade_${sessionTag}_${callIds.incrementAndGet()}"
                val result = CompletableDeferred<JsonObject>()
                pendingTools[id] = result
                emit(VolcRealtimeEvent.FunctionCall(id, name, arguments))
                return try {
                    result.await()
                } catch (e: CancellationException) {
                    if (pendingTools.remove(id) != null) orphanedTools[id] = name
                    throw e
                }
            }
        }
        try {
            block(ctx)
            splitter.flush()?.let { pieces.send(it) }
        } finally {
            pieces.close()
        }
        player.join()
    }

    private suspend fun play(pieces: Channel<String>) {
        var started = false
        for (raw in pieces) {
            // Mika Dev:人设通话统一自称「X的秘书」(被问是不是机器人时说 AI 秘书,见 PhoneScript.secretary)
            val piece = if (persona) PhoneScript.secretary(raw, lastHeard) else raw
            val ttsT0 = clock()
            val audio = try {
                (cachedSpeech(piece) ?: speak(ttsText(piece))).also {
                    log("MikaCascade", "tts ${piece.length} chars ${clock() - ttsT0}ms: ${piece.take(20)}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (fatal(e)) return
                continue
            }
            failures.set(0)
            val pcm = toOutput(audio)
            if (pcm.isEmpty()) continue
            if (!started) {
                log("MikaCascade", "reply audio starts ${clock() - utteranceAt}ms after last utterance start")
                started = true
                emit(VolcRealtimeEvent.AssistantAudioStarted)
            }
            shown(piece).takeIf { it.isNotBlank() }?.let { emit(VolcRealtimeEvent.AssistantTranscript(it)) }
            val chunk = OUTPUT_RATE * 2 * chunkMs / 1000
            var at = 0
            while (at < pcm.size) {
                while (audibleUntil - clock() > aheadMs) delay(chunkMs.toLong())
                val end = minOf(pcm.size, at + chunk)
                val bytes = pcm.copyOfRange(at, end)
                at = end
                val now = clock()
                audibleUntil = maxOf(audibleUntil, now) + bytes.size * 1000L / (OUTPUT_RATE * 2)
                emit(VolcRealtimeEvent.Audio(bytes))
            }
        }
        if (started) {
            emit(VolcRealtimeEvent.AssistantTextEnded)
            emit(VolcRealtimeEvent.AssistantAudioEnded)
        }
    }

    /** 预合成好的这句(整通电话都可复用);没有或合成失败为 null。 */
    private suspend fun cachedSpeech(piece: String): PcmAudioOut? {
        val d = prefetched[piece] ?: return null
        return try {
            d.await()
        } catch (e: CancellationException) {
            if (d.isCancelled) { prefetched.remove(piece, d); null } else throw e
        } catch (e: Exception) {
            prefetched.remove(piece, d)
            null
        }
    }

    private fun toOutput(audio: PcmAudioOut): ByteArray {
        if (audio.sampleRate == OUTPUT_RATE) return audio.pcm
        val samples = Pcm16.toSamples(audio.pcm)
        return Pcm16.toBytes(Pcm16.resample(samples, audio.sampleRate, OUTPUT_RATE))
    }

    private fun emit(event: VolcRealtimeEvent) {
        if (!closed) out.trySend(event)
    }

    companion object {
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000
        private const val FRAME = INPUT_RATE / 50

        /** 一段话按朗读切成的句子,预合成缓存按它存取。 */
        internal fun pieces(text: String): List<String> {
            val splitter = SentenceSplitter()
            return splitter.push(text) + listOfNotNull(splitter.flush())
        }
    }
}
