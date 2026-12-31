package com.manhwavoice.reader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Служба спецвозможностей: плавающая кнопка поверх браузера, снимки экрана,
 * распознавание, озвучка и прокрутка.
 */
class ReaderService : AccessibilityService() {

    private enum class State { IDLE, BUSY, SPEAKING }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loopJob: Job? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var wm: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var ocr: OcrEngine
    private var button: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var highlightView: View? = null
    private var highlightParams: WindowManager.LayoutParams? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = CompletableDeferred<Boolean>()
    private var ttsEngine: String? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val onStartCallbacks = ConcurrentHashMap<String, () -> Unit>()

    private var audioFocusRequest: AudioFocusRequest? = null
    private var noisyRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && loopJob?.isActive == true) {
                stopReading("Пауза: отключены наушники")
            }
        }
    }

    private val memory = TextMemory()
    private val screenEpoch = AtomicInteger(0)
    @Volatile private var lastFishErrorAt = 0L
    private var cachedDictRaw: String = ""
    private var cachedDictRules: List<PronunciationRule> = emptyList()
    private var foregroundPkg: String? = null
    private var readingPkg: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs.get(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        ocr = OcrEngine(this)
        initTts()
        showButton()
        createHighlightOverlay()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui") return
        if (event.className?.toString()?.contains("InputMethod") == true) return
        // Панели скриншота, шторка, всплывающие окна — не настоящие приложения, их пропускаем
        if (!isRealApp(pkg)) return
        foregroundPkg = pkg
        // Ушли из браузера (домой, в другое приложение) — ставим на паузу, чтобы не листать чужое
        val rp = readingPkg
        if (loopJob?.isActive == true && rp != null && pkg != rp) {
            stopReading("Пауза: вы вышли из браузера")
        }
    }

    private val realAppCache = HashMap<String, Boolean>()

    /** Обычное приложение со значком или главный экран (а не панель скриншота и т.п.). */
    private fun isRealApp(pkg: String): Boolean = realAppCache.getOrPut(pkg) {
        if (packageManager.getLaunchIntentForPackage(pkg) != null) return@getOrPut true
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.queryIntentActivities(home, 0).any { it.activityInfo?.packageName == pkg }
    }

    override fun onInterrupt() {
        stopReading(null)
    }

    override fun onDestroy() {
        instance = null
        stopReading(null)
        button?.let { runCatching { wm.removeView(it) } }
        button = null
        highlightView?.let { runCatching { wm.removeView(it) } }
        highlightView = null
        tts?.shutdown()
        scope.cancel()
        if (::ocr.isInitialized) ocr.release()
        super.onDestroy()
    }

    // ---------------- Аудиофокус и наушники ----------------

    private fun requestAudioFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    scope.launch {
                        if (loopJob?.isActive == true) stopReading("Пауза: воспроизводится другой звук")
                    }
                }
            }
            .build()
        audioFocusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
        if (!noisyRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(noisyReceiver, filter)
                }
                noisyRegistered = true
            }
        }
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        audioFocusRequest = null
        if (noisyRegistered) {
            runCatching { unregisterReceiver(noisyReceiver) }
            noisyRegistered = false
        }
    }

    private fun pronunciationRules(): List<PronunciationRule> {
        val raw = Prefs.pronDict(prefs)
        if (raw != cachedDictRaw) {
            cachedDictRaw = raw
            cachedDictRules = SpeechText.parseDictionary(raw)
        }
        return cachedDictRules
    }

    // ---------------- Синтез речи ----------------

    private fun initTts() {
        val enginePkg = Voices.enginePref(prefs)
        ttsEngine = enginePkg
        appliedVoiceKey = null
        val ready = CompletableDeferred<Boolean>()
        ttsReady = ready
        tts = Voices.create(this, enginePkg) { status ->
            val engine = tts
            if (status != TextToSpeech.SUCCESS || engine == null) {
                ready.complete(false)
                return@create
            }
            val r = engine.setLanguage(Voices.RU)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                ready.complete(false)
            } else {
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val cb = utteranceId?.let { onStartCallbacks.remove(it) }
                        if (cb != null) scope.launch { cb() }
                    }
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let {
                            onStartCallbacks.remove(it)
                            pending.remove(it)?.complete(true)
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let {
                            onStartCallbacks.remove(it)
                            pending.remove(it)?.complete(false)
                        }
                    }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        utteranceId?.let {
                            onStartCallbacks.remove(it)
                            pending.remove(it)?.complete(false)
                        }
                    }
                })
                ready.complete(true)
            }
        }
    }

    /** Если в настройках выбрали другой движок — перезапускаем синтез речи. */
    private fun ensureEngine() {
        if (Voices.enginePref(prefs) != ttsEngine) {
            tts?.shutdown()
            tts = null
            initTts()
        }
    }

    private var appliedVoiceKey: String? = null

    /** Применяет голос (основной или рассказчика), высоту и скорость с учётом стиля реплики. */
    private fun applyVoice(engine: TextToSpeech, style: SpeechStyle = SpeechStyle.NORMAL) {
        val key = "${prefs.getString(Prefs.KEY_VOICE, null)}|${prefs.getString(Prefs.KEY_NARRATOR_VOICE, null)}|${Prefs.pitch(prefs)}|${Prefs.rate(prefs)}|${Prefs.emotions(prefs)}|$style"
        if (key != appliedVoiceKey) {
            Voices.apply(engine, prefs, style)
            appliedVoiceKey = key
        }
    }

    /** Ставит фразу в очередь синтеза речи. Возвращает «обещание» её окончания. */
    private fun submit(text: String, style: SpeechStyle = SpeechStyle.NORMAL, onStart: (() -> Unit)? = null): CompletableDeferred<Boolean>? {
        val engine = tts ?: return null
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Boolean>()
        pending[id] = done
        if (onStart != null) onStartCallbacks[id] = onStart
        applyVoice(engine, style)
        if (engine.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), id) != TextToSpeech.SUCCESS) {
            pending.remove(id)
            onStartCallbacks.remove(id)
            return null
        }
        return done
    }

    private suspend fun awaitSpeech(done: CompletableDeferred<Boolean>?): Boolean {
        if (done == null) return false
        return try {
            done.await()
        } catch (c: CancellationException) {
            tts?.stop()
            throw c
        }
    }

    /** Произносит фразу и ждёт, пока она договорится. */
    private suspend fun speak(text: String, style: SpeechStyle = SpeechStyle.NORMAL, onStart: (() -> Unit)? = null): Boolean =
        awaitSpeech(submit(text, style, onStart))

    // ---------------- Очередь речи ----------------

    /**
     * Что произнести (отдельно подготовлено для Fish Audio и системного голоса),
     * какие исходные тексты запомнить в [TextMemory], стиль, ритмическая пауза и рамка подсветки.
     */
    private class Utterance(
        val fishSay: String,
        val systemSay: String,
        val remember: List<String>,
        val style: SpeechStyle = SpeechStyle.NORMAL,
        val pauseBeforeMs: Long = 0L,
        val screenRect: Rect? = null,
        val epoch: Int = 0
    )

    /**
     * Общая очередь речи для всех экранов. Реплики звучат по порядку с живыми паузами,
     * а цикл чтения тем временем может уже листать и распознавать следующий экран.
     */
    private inner class Speaker(scope: CoroutineScope) {
        private val fish = FishTts.enabled(prefs)
        /** Сколько реплик может ждать в очереди сверх звучащей */
        private val ahead = if (fish) FISH_PREFETCH else 1
        private val ch = Channel<Utterance>(Channel.UNLIMITED)
        private var enqueued = 0
        private val done = MutableStateFlow(0)
        /** Поставлены в очередь, но ещё не договорены — при паузе их надо «забыть» */
        val unfinished = ArrayList<Utterance>()

        init {
            scope.launch { if (fish) runFish() else runSystem() }
        }

        val busy: Boolean get() = done.value < enqueued

        suspend fun say(u: Utterance) {
            // Не забегать далеко вперёд: следующая реплика ставится, когда звучит предыдущая
            done.first { enqueued - it <= ahead }
            for (r in u.remember) if (r.isNotBlank()) memory.add(r)
            unfinished += u
            enqueued++
            ch.send(u)
        }

        /** Дождаться, когда звучит последняя реплика (все предыдущие договорены). */
        suspend fun awaitLastPlaying() {
            val target = enqueued - 1
            done.first { it >= target }
        }

        /** Дождаться, когда всё договорено. */
        suspend fun awaitIdle() {
            val target = enqueued
            done.first { it >= target }
        }

        fun close() {
            ch.close()
        }

        private fun finished(u: Utterance) {
            unfinished.remove(u)
            done.value = done.value + 1
            if (done.value >= enqueued) {
                hideHighlight()
                setState(State.BUSY)
            }
        }

        private fun highlightFor(u: Utterance) {
            if (u.screenRect != null && u.epoch == screenEpoch.get()) {
                showHighlight(u.screenRect, u.style)
            } else {
                hideHighlight()
            }
        }

        /**
         * Системный голос: если пауза не нужна и стиль тот же — ставим следующую реплику заранее
         * без разрыва; при паузе между пузырями или смене стиля/голоса — ждём окончания предыдущей,
         * выдерживаем микропаузу и безопасно переключаем интонацию/голос.
         */
        private suspend fun runSystem() {
            val playing = ArrayDeque<Pair<Utterance, CompletableDeferred<Boolean>?>>()
            var closed = false
            var deferredNext: Utterance? = null
            while (true) {
                if (playing.isEmpty()) {
                    val u = deferredNext?.also { deferredNext = null }
                        ?: if (closed) break else ch.receiveCatching().getOrNull() ?: break
                    if (u.pauseBeforeMs > 0L) delay(u.pauseBeforeMs)
                    setState(State.SPEAKING)
                    val d = submit(u.systemSay, u.style) { highlightFor(u) }
                    playing.addLast(u to d)
                    continue
                }
                val (head, headDone) = playing.first()
                if (headDone == null) {
                    playing.removeFirst()
                    finished(head)
                    continue
                }
                select<Unit> {
                    headDone.onAwait {
                        playing.removeFirst()
                        finished(head)
                        Unit
                    }
                    if (!closed && playing.size < 2 && deferredNext == null) {
                        ch.onReceiveCatching { r ->
                            val u = r.getOrNull()
                            if (u == null) {
                                closed = true
                            } else if (u.pauseBeforeMs > 0L || u.style != head.style) {
                                // Ждём конца текущей фразы, чтобы выдержать паузу и не сбить голос
                                deferredNext = u
                            } else {
                                playing.addLast(u to submit(u.systemSay, u.style) { highlightFor(u) })
                            }
                            Unit
                        }
                    }
                }
            }
        }

        /**
         * Fish Audio: до FISH_PREFETCH реплик готовятся заранее; на бесплатных моделях в сеть
         * уходит строго 1 запрос за раз (иначе Fish Audio отдаёт 429 concurrency_exceeded),
         * на платных — до 2 параллельно.
         */
        private suspend fun runFish() = coroutineScope {
            val netLimit = Semaphore(if (FishTts.isFreeModel(prefs)) 1 else 2)
            val play = Channel<Pair<Utterance, Deferred<File?>>>(Channel.UNLIMITED)
            launch {
                for (u in ch) {
                    play.send(u to async(Dispatchers.IO) {
                        netLimit.withPermit { fishSynth(u.fishSay, u.style) }
                    })
                }
                play.close()
            }
            for ((u, job) in play) {
                val file = job.await()
                if (u.pauseBeforeMs > 0L) delay(u.pauseBeforeMs)
                setState(State.SPEAKING)
                highlightFor(u)
                if (file != null) {
                    val (_, clientSpeed) = FishTts.splitSpeed(Prefs.rate(prefs), FishTts.isFreeModel(prefs))
                    FishTts.play(file, clientSpeed, u.style)
                } else if (Prefs.fishFallbackSystem(prefs)) {
                    speak(u.systemSay, u.style) { highlightFor(u) }
                }
                finished(u)
            }
        }
    }

    private suspend fun fishSynth(text: String, style: SpeechStyle = SpeechStyle.NORMAL): File? = try {
        val file = FishTts.synthesizeSuspend(this, prefs, text, style = style)
        FishTts.consumeFallbackNote()?.let { note -> scope.launch { toast(note) } }
        file
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        Log.w(TAG, "Fish Audio failed: ${e.message}")
        val now = SystemClock.uptimeMillis()
        if (now - lastFishErrorAt > 15_000) {
            lastFishErrorAt = now
            val msg = if (e is FishTts.FishError) e.message else "нет связи с Fish Audio"
            val suffix = if (Prefs.fishFallbackSystem(prefs)) ". Читаю голосом телефона." else ""
            scope.launch { toast("Fish Audio: $msg$suffix") }
        }
        null
    }

    // ---------------- Распознавание экрана ----------------

    /**
     * count — сколько новых реплик (-1 — пустой экран), lastTop — где последняя (доля высоты),
     * found — сколько текста вообще нашлось, cutTop — где начинается текст, обрезанный снизу
     * (прочитается после прокрутки; доля высоты), regionTop/regionBottom — видимая часть страницы.
     */
    private class ScreenResult(
        val count: Int,
        val lastTop: Float?,
        val found: Int = 0,
        val cutTop: Float? = null,
        val regionTop: Float = 0f,
        val regionBottom: Float = 1f
    )

    /**
     * Распознаёт экран и ставит реплики в очередь речи — строго в порядке чтения. Надписи
     * распознают две быстрые модели параллельно (сомнительное перечитывает точная), а реплика
     * звучит, как только распознаны она и все надписи перед ней. Уже прочитанные на прошлых
     * экранах надписи узнаются по памяти без распознавания.
     */
    private suspend fun readScreen(
        speaker: Speaker,
        shot: Bitmap,
        excl: Rect?,
        statusBar: Int,
        skipTopCut: Boolean,
        skipBottomCut: Boolean,
        newScreen: Boolean = true
    ): ScreenResult {
        val screenW = shot.width.toFloat()
        val screenH = shot.height.toFloat()
        val epoch = screenEpoch.get()
        val ins = insets
        val topPx = ((ins?.top ?: 0f) * screenH).toInt()
        val bottomPx = ((ins?.bottom ?: 0f) * screenH).toInt()
        val rtl = Prefs.rtl(prefs)
        val prep = try {
            withContext(Dispatchers.Default) {
                ocr.prepare(shot, excl, statusBar, topPx, bottomPx, skipTopCut, skipBottomCut, rtl)
            }
        } finally {
            shot.recycle()
        }
        if (newScreen) memory.nextScreen()
        val regionTop = prep.regionTop / prep.h.toFloat()
        val regionBottom = prep.regionBottom / prep.h.toFloat()
        if (prep.blank) return ScreenResult(-1, null, regionTop = regionTop, regionBottom = regionBottom)
        val items = prep.items
        val sx = screenW / prep.w.toFloat()
        val sy = screenH / prep.h.toFloat()
        val enableYo = Prefs.restoreYo(prefs)
        val enableTags = Prefs.emotions(prefs)
        val allowMerge = Prefs.mergeBubbles(prefs)
        val basePauseMs = Prefs.pauseBetween(prefs)
        val rules = pronunciationRules()
        var count = 0
        var found = 0
        var lastTop: Float? = null
        val local = TextMemory()

        // Буфер на 1 реплику для склейки разорванных пузырей («Я думал,» + «что ты жив!»).
        // Завершённые фразы (. ! ?) отправляются в очередь сразу, без задержки.
        var bufferedPhrase: Phrase? = null
        val bufferedRemembers = ArrayList<String>()
        var lastEmitted: Phrase? = null

        suspend fun flushBuffered() {
            val ph = bufferedPhrase ?: return
            val rems = bufferedRemembers.toList()
            bufferedPhrase = null
            bufferedRemembers.clear()
            val fishText = SpeechText.prepareForTts(ph.text, ph.style, forFish = true, enableYo = enableYo, enableTags = enableTags, yo = ocr.yoDict, userRules = rules)
            val sysText = SpeechText.prepareForTts(ph.text, ph.style, forFish = false, enableYo = enableYo, enableTags = false, yo = ocr.yoDict, userRules = rules)
            if (sysText.isBlank()) return
            val pauseMs = SpeechText.pauseBetweenMs(lastEmitted, ph, prep.h, basePauseMs)
            val rect = Rect(
                (ph.box.left * sx).roundToInt(),
                (ph.box.top * sy).roundToInt(),
                (ph.box.right * sx).roundToInt(),
                (ph.box.bottom * sy).roundToInt()
            )
            speaker.say(Utterance(fishText.ifBlank { sysText }, sysText, rems, ph.style, pauseMs, rect, epoch))
            lastEmitted = ph
            count++
            val top = ph.box.top / prep.h.toFloat()
            lastTop = lastTop?.let { max(it, top) } ?: top
        }

        fun looksComplete(text: String): Boolean {
            val t = text.trim()
            return t.isNotEmpty() && t.last() in setOf('.', '!', '?') && !t.endsWith("...")
        }

        suspend fun offer(p: Phrase) {
            found++
            if (local.seen(p.text)) return
            // Новая реплика целиком, или продолжение той, что раньше была обрезана краем
            val say = memory.unread(p.text) ?: return
            local.add(p.text)
            val cur = p.copy(text = say)
            val prev = bufferedPhrase
            if (allowMerge && prev != null && SpeechText.canMerge(prev, cur, prep.h)) {
                bufferedPhrase = SpeechText.mergePhrases(prev, cur)
                bufferedRemembers += p.text
                if (looksComplete(bufferedPhrase!!.text)) flushBuffered()
                return
            }
            flushBuffered()
            bufferedPhrase = cur
            bufferedRemembers += p.text
            if (!allowMerge || looksComplete(cur.text)) flushBuffered()
        }
        // Быстрое прочтение — по порядку чтения в два потока. Точное (медленное) — по очереди:
        // сначала надписи, похожие на реплики, потом сомнительные (часто это рисунок).
        // Сомнительная надпись, которой нужно точное прочтение, не задерживает остальные:
        // она озвучивается в конце, если окажется текстом.
        val results = Array(items.size) { CompletableDeferred<Phrase?>() }
        val needsBest = Array(items.size) { CompletableDeferred<Boolean>() }
        class Pending(val i: Int, val read: ScreenText.ItemRead, val sig: ItemCache.Sig)
        val queue = java.util.PriorityQueue<Pending>(compareBy<Pending>({ if (items[it.i].likely) 0 else 1 }, { it.i }))
        val wake = Channel<Unit>(Channel.UNLIMITED)
        val firstLeft = AtomicInteger(items.size)
        val likelyFirstLeft = AtomicInteger(items.count { it.likely })
        fun firstDone(i: Int) {
            if (items[i].likely) likelyFirstLeft.decrementAndGet()
            firstLeft.decrementAndGet()
            wake.trySend(Unit)
        }
        coroutineScope {
            val next = AtomicInteger(0)
            for (k in ocr.fastDispatchers.indices) {
                launch(ocr.fastDispatchers[k]) {
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= items.size) break
                        val item = items[i]
                        try {
                            val sig = ocr.cache.signature(prep, item)
                            val hit = ocr.cache.find(item, sig)
                            if (hit != null) {
                                results[i].complete(hit.phrase)
                                needsBest[i].complete(false)
                                continue
                            }
                            val r = ocr.firstPass(prep, item, k)
                            if (r.needsSecondPass) {
                                synchronized(queue) { queue.add(Pending(i, r, sig)) }
                                needsBest[i].complete(true)
                            } else {
                                val ph = ScreenText.finalPhrase(r, r.checked.phrase, prep.medianLetterH)
                                ocr.cache.put(sig, ph)
                                results[i].complete(ph)
                                needsBest[i].complete(false)
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            Log.e(TAG, "item OCR failed", e)
                            results[i].complete(null)
                            needsBest[i].complete(false)
                        } finally {
                            firstDone(i)
                        }
                    }
                }
            }
            launch(ocr.bestDispatcher) {
                while (true) {
                    val job = synchronized(queue) {
                        val top = queue.peek()
                        // сомнительную — только когда все похожие на реплики уже прочитаны быстро
                        if (top != null && (items[top.i].likely || likelyFirstLeft.get() == 0)) queue.poll() else null
                    }
                    if (job == null) {
                        if (firstLeft.get() == 0 && synchronized(queue) { queue.isEmpty() }) break
                        wake.receive()
                        continue
                    }
                    val ph = try {
                        ScreenText.finalPhrase(job.read, ocr.secondPass(job.read), prep.medianLetterH)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        Log.e(TAG, "second pass failed", e)
                        null
                    }
                    ocr.cache.put(job.sig, ph)
                    results[job.i].complete(ph)
                }
            }
            // Реплики — по порядку чтения; сомнительную надпись откладываем в конец,
            // только если точная модель ещё не успела её дочитать к моменту её очереди
            val later = ArrayList<Int>()
            for (i in items.indices) {
                if (!items[i].likely && needsBest[i].await() && !results[i].isCompleted) {
                    later += i
                    continue
                }
                val ph = results[i].await() ?: continue
                offer(ph)
            }
            for (i in later) {
                val ph = results[i].await() ?: continue
                offer(ph)
            }
            flushBuffered()
        }
        val cut = prep.cutTop?.let { it / prep.h.toFloat() }
        return ScreenResult(count, lastTop, found, cut, regionTop, regionBottom)
    }

    // ---------------- Главный цикл ----------------

    private var activeSpeaker: Speaker? = null

    /** Неподвижные панели сайта сверху и снизу (узнаются после прокрутки; помнятся для приложения). */
    private var insets: Overlays.Insets? = null
    private var prevSmall: Overlays.Small? = null

    private fun toggle() {
        if (loopJob?.isActive == true) stopReading(null) else startReading()
    }

    private fun startReading() {
        readingPkg = foregroundPkg
        insets = Prefs.insets(prefs, readingPkg)
        prevSmall = null
        // Удаляем только старые временные файлы; LRU-кэш fish_cache/ сохраняем
        cacheDir.listFiles()?.filter { it.name.startsWith("fish_") && it.isFile }?.forEach { it.delete() }
        requestAudioFocus()
        loopJob = scope.launch {
            try {
                runLoop()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.e(TAG, "loop failed", e)
                toast("Ошибка: ${e.message}")
            } finally {
                hideHighlight()
                abandonAudioFocus()
                setState(State.IDLE)
            }
        }
    }

    private fun stopReading(message: String?) {
        // Реплики, которые не успели прозвучать, — забыть, чтобы после паузы прочитать их снова
        activeSpeaker?.unfinished?.toList()?.forEach { u -> u.remember.forEach { memory.remove(it) } }
        activeSpeaker = null
        loopJob?.cancel()
        loopJob = null
        tts?.stop()
        onStartCallbacks.clear()
        hideHighlight()
        abandonAudioFocus()
        setState(State.IDLE)
        message?.let { toast(it) }
    }

    /** После прокрутки: какие панели сайта не сдвинулись вместе со страницей. */
    private fun updateInsets(small: Overlays.Small, screenH: Int, statusBar: Int, scrolled: Boolean) {
        val prev = prevSmall
        prevSmall = small
        if (!scrolled || prev == null) return
        val found = Overlays.detect(prev, small, statusBar / screenH.toFloat() + 0.005f) ?: return
        val old = insets
        if (old == null || abs(old.top - found.top) > 0.004f || abs(old.bottom - found.bottom) > 0.004f) {
            insets = found
            Prefs.saveInsets(prefs, readingPkg, found)
        }
    }

    private suspend fun runLoop() = coroutineScope {
        setState(State.BUSY)
        if (!ocr.ensureReady()) {
            toast("Не удалось загрузить модель распознавания текста")
            return@coroutineScope
        }
        if (!FishTts.enabled(prefs)) {
            ensureEngine()
            if (!ttsReady.await()) {
                toast("Нет русского голоса. Откройте приложение → раздел «Голос»")
                return@coroutineScope
            }
        } else if (Prefs.fishFallbackSystem(prefs)) {
            ensureEngine()
        }
        val speaker = Speaker(this)
        activeSpeaker = speaker
        val statusBar = statusBarHeight()
        var prevFp: IntArray? = null
        var noMove = 0
        var uniformRun = 0
        var firstScreen = true
        var scrolled = false
        try {
            while (isActive) {
                if (!speaker.busy) setState(State.BUSY)
                val (shot, excl) = takeCleanShot()
                if (shot == null) {
                    delay(300)
                    continue
                }
                val fp = Fingerprint.of(shot, excl)
                val uniform = Fingerprint.isUniform(fp)
                uniformRun = if (uniform) uniformRun + 1 else 0

                val stuck = prevFp != null && !uniform && Fingerprint.same(prevFp, fp)
                if (!stuck) updateInsets(smallOf(shot), shot.height, statusBar, scrolled)
                scrolled = false
                if (stuck || uniformRun >= 15) {
                    noMove++
                    if (noMove == 1 && stuck) {
                        // Возможно, страница ещё подгружается — пробуем ещё раз
                        shot.recycle()
                        speaker.awaitIdle()
                        delay(1000)
                        scroll(null)
                        delay(SETTLE_MS)
                        continue
                    }
                    // Дальше листать некуда — дочитываем низ экрана и останавливаемся
                    readScreen(speaker, shot, excl, statusBar, skipTopCut = !firstScreen, skipBottomCut = false, newScreen = false)
                    speaker.say(Utterance("Конец главы.", "Конец главы.", emptyList(), SpeechStyle.NARRATOR, pauseBeforeMs = 300L))
                    speaker.awaitIdle()
                    break
                }
                noMove = 0
                prevFp = fp

                val res = readScreen(speaker, shot, excl, statusBar, skipTopCut = true, skipBottomCut = true)
                firstScreen = false

                // На сколько листать: не больше настройки и видимой части страницы; если внизу
                // есть обрезанная надпись — так, чтобы после прокрутки она оказалась целиком на экране
                val region = res.regionBottom - res.regionTop
                var frac = min(Prefs.scrollFraction(prefs), region - 0.06f)
                res.cutTop?.let { frac = min(frac, it - res.regionTop - 0.02f) }
                frac = frac.coerceAtLeast(0.2f)
                val lastTop = res.lastTop
                when {
                    // Последняя реплика экрана зазвучала, и её надпись после прокрутки останется
                    // на экране — листаем и распознаём следующий экран, пока она звучит
                    res.count > 0 && Prefs.earlyScroll(prefs) && lastTop != null &&
                        lastTop - frac - res.regionTop >= EARLY_MARGIN -> speaker.awaitLastPlaying()
                    res.count > 0 -> {
                        speaker.awaitIdle()
                        delay(Prefs.pauseAfterSpeech(prefs))
                    }
                    else -> {
                        // Не уводить с экрана надпись, которая ещё читается
                        if (speaker.busy) speaker.awaitIdle()
                        delay(
                            when {
                                res.count < 0 -> BLANK_PAUSE_MS                        // пустой промежуток
                                res.found > 0 -> Prefs.pauseAfterSpeech(prefs)         // только уже прочитанное
                                else -> Prefs.pauseNoText(prefs)                       // кадр без текста
                            }
                        )
                    }
                }
                scroll(frac, res.regionTop, res.regionBottom)
                screenEpoch.incrementAndGet()
                hideHighlight()
                scrolled = true
                delay(SETTLE_MS)
            }
        } finally {
            speaker.close()
            if (activeSpeaker === speaker) activeSpeaker = null
        }
    }

    /** Уменьшенная копия снимка для поиска неподвижных панелей. */
    private fun smallOf(shot: Bitmap): Overlays.Small {
        val sw = max(1, shot.width / 4)
        val sh = max(1, shot.height / 4)
        val s = Bitmap.createScaledBitmap(shot, sw, sh, true)
        val px = IntArray(sw * sh)
        s.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (s != shot) s.recycle()
        return Overlays.small(px, sw, sh)
    }

    // ---------------- Снимок экрана ----------------

    /**
     * Снимок без нашей кнопки и рамки подсветки: они прячутся на долю секунды,
     * чтобы не закрывать текст под собой. Если кнопка всё же попала на снимок — возвращается её место.
     */
    private suspend fun takeCleanShot(): Pair<Bitmap?, Rect?> {
        val b = button
        val hl = highlightView
        val rect = buttonRect()
        var hiddenBtn = false
        var hiddenHl = false
        if (b != null && b.visibility == View.VISIBLE) {
            b.visibility = View.INVISIBLE
            hiddenBtn = true
        }
        if (hl != null && hl.visibility == View.VISIBLE) {
            hl.visibility = View.INVISIBLE
            hiddenHl = true
        }
        if (hiddenBtn || hiddenHl) delay(HIDE_MS)
        val shot = try {
            takeShot()
        } finally {
            if (hiddenBtn) b?.visibility = View.VISIBLE
            if (hiddenHl && hl?.visibility == View.INVISIBLE) hl.visibility = View.VISIBLE
        }
        if (shot == null) return null to null
        return shot to (if (rect != null && buttonVisibleIn(shot, rect)) rect else null)
    }

    /** На снимке видна кнопка (её фиолетово-розовый цвет в середине)? */
    private fun buttonVisibleIn(shot: Bitmap, r: Rect): Boolean {
        val cx = r.centerX()
        val cy = r.centerY()
        if (cx !in 0 until shot.width || cy !in 0 until shot.height) return false
        var hits = 0
        var all = 0
        val d = r.width() / 5
        for (dy in -1..1) for (dx in -1..1) {
            val x = (cx + dx * d).coerceIn(0, shot.width - 1)
            val y = (cy + dy * d).coerceIn(0, shot.height - 1)
            val p = shot.getPixel(x, y)
            val red = Color.red(p); val green = Color.green(p); val blue = Color.blue(p)
            if (red > 100 && blue > 90 && green < 80 && red - green > 60) hits++
            all++
        }
        return hits * 2 > all
    }

    private suspend fun takeShot(): Bitmap? = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val hb = result.hardwareBuffer
                var bmp: Bitmap? = null
                try {
                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                    if (hw != null) {
                        bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "screenshot convert failed", e)
                } finally {
                    hb.close()
                }
                if (cont.isActive) cont.resume(bmp) else bmp?.recycle()
            }

            override fun onFailure(errorCode: Int) {
                Log.w(TAG, "screenshot failed: $errorCode")
                if (cont.isActive) cont.resume(null)
            }
        })
    }

    // ---------------- Прокрутка ----------------

    /**
     * Листает на [frac] высоты экрана. Палец ведётся внутри видимой части страницы
     * ([top]…[bottom] — доли высоты), чтобы не попасть на панели сайта.
     */
    private suspend fun scroll(frac: Float? = null, top: Float = 0f, bottom: Float = 1f) {
        val bounds = wm.currentWindowMetrics.bounds
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val dist = h * (frac ?: Prefs.scrollFraction(prefs))
        var startY = h * 0.5f + dist / 2f
        startY = min(startY, h * bottom - h * 0.03f)
        val endY = max(h * 0.02f, startY - dist)
        var x = w * 0.5f
        val excl = buttonRect()
        if (excl != null && x >= excl.left - 30 && x <= excl.right + 30) {
            x = if (excl.centerX() > w / 2) w * 0.25f else w * 0.75f
        }
        // 1) ведём палец вверх...
        val move = GestureDescription.StrokeDescription(
            Path().apply { moveTo(x, startY); lineTo(x, endY) }, 0, 300, true
        )
        val ok = dispatch(GestureDescription.Builder().addStroke(move).build())
        // 2) ...и на мгновение задерживаем его на месте перед отпусканием, чтобы страница
        //    не «улетела» по инерции и прокрутка была предсказуемой
        if (ok) {
            val hold = move.continueStroke(Path().apply { moveTo(x, endY) }, 0, 90, false)
            dispatch(GestureDescription.Builder().addStroke(hold).build())
        }
    }

    private suspend fun dispatch(g: GestureDescription): Boolean = suspendCancellableCoroutine { cont ->
        val accepted = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!accepted && cont.isActive) cont.resume(false)
    }

    // ---------------- Плавающая кнопка ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun showButton() {
        val dp = resources.displayMetrics.density
        val size = (58 * dp).toInt()
        val screenH = wm.currentWindowMetrics.bounds.height()
        val tv = TextView(this).apply {
            text = ICON_PLAY
            textSize = 21f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1f, 0x66000000)
            // Градиент в цветах приложения: фиолетовый → розовый
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF27C3AED.toInt(), 0xF2DB2777.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke((2 * dp).toInt(), 0x66FFFFFF)
            }
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(Prefs.KEY_BTN_X, (12 * dp).toInt())
            y = prefs.getInt(Prefs.KEY_BTN_Y, screenH / 3)
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var downTime = 0L
        var moved = false
        tv.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    downTime = SystemClock.uptimeMillis()
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit().putInt(Prefs.KEY_BTN_X, lp.x).putInt(Prefs.KEY_BTN_Y, lp.y).apply()
                    } else if (SystemClock.uptimeMillis() - downTime > 700) {
                        // Долгое нажатие — забыть прочитанное, текущий экран прочитается заново
                        memory.clear()
                        ocr.cache.clear()
                        toast("Память очищена — экран прочитается заново")
                    } else {
                        toggle()
                    }
                }
            }
            true
        }
        wm.addView(tv, lp)
        button = tv
        params = lp
    }

    // ---------------- Подсветка текущего озвучиваемого пузыря ----------------

    private fun createHighlightOverlay() {
        val v = View(this).apply { visibility = View.GONE }
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        runCatching {
            wm.addView(v, lp)
            highlightView = v
            highlightParams = lp
        }
    }

    private fun showHighlight(rect: Rect, style: SpeechStyle) {
        if (!Prefs.highlightBubble(prefs)) {
            hideHighlight()
            return
        }
        val v = highlightView ?: return
        val lp = highlightParams ?: return
        val dp = resources.displayMetrics.density
        val pad = (6 * dp).toInt()
        val bounds = wm.currentWindowMetrics.bounds
        val left = (rect.left - pad).coerceIn(0, max(0, bounds.width() - 10))
        val top = (rect.top - pad).coerceIn(0, max(0, bounds.height() - 10))
        val right = (rect.right + pad).coerceIn(left + 10, bounds.width())
        val bottom = (rect.bottom + pad).coerceIn(top + 10, bounds.height())

        val accent = when (style) {
            SpeechStyle.SHOUT -> 0xFFF43F5E.toInt()
            SpeechStyle.NARRATOR -> 0xFFFBBF24.toInt()
            SpeechStyle.THOUGHT -> 0xFFA78BFA.toInt()
            SpeechStyle.WHISPER -> 0xFFC4B5FD.toInt()
            SpeechStyle.SYSTEM -> 0xFF38BDF8.toInt()
            SpeechStyle.NORMAL -> 0xFF8B5CF6.toInt()
        }
        val fill = (accent and 0x00FFFFFF) or 0x1A000000
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14 * dp
            setColor(fill)
            setStroke((2.5f * dp).roundToInt().coerceAtLeast(2), accent)
        }
        lp.x = left
        lp.y = top
        lp.width = right - left
        lp.height = bottom - top
        v.visibility = View.VISIBLE
        runCatching { wm.updateViewLayout(v, lp) }
    }

    private fun hideHighlight() {
        val v = highlightView ?: return
        if (v.visibility != View.GONE) v.visibility = View.GONE
    }

    private fun buttonRect(): Rect? {
        val b = button ?: return null
        if (b.width == 0) return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return Rect(loc[0] - 10, loc[1] - 10, loc[0] + b.width + 10, loc[1] + b.height + 10)
    }

    private var shownState: State? = null
    private var stateAnim: ValueAnimator? = null

    /** Значок и анимация кнопки: ▶ ожидание, ⋯ мигает — распознаёт, ❚❚ пульсирует — читает. */
    private fun setState(s: State) {
        val b = button ?: return
        if (s == shownState) return
        shownState = s
        b.text = when (s) {
            State.IDLE -> ICON_PLAY
            State.BUSY -> ICON_BUSY
            State.SPEAKING -> ICON_PAUSE
        }
        stateAnim?.cancel()
        stateAnim = null
        b.scaleX = 1f
        b.scaleY = 1f
        b.alpha = 1f
        stateAnim = when (s) {
            State.SPEAKING -> ObjectAnimator.ofPropertyValuesHolder(
                b,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 0.88f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 0.88f)
            ).apply { duration = 700 }
            State.BUSY -> ObjectAnimator.ofFloat(b, View.ALPHA, 1f, 0.55f).apply { duration = 500 }
            State.IDLE -> null
        }?.apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val TAG = "ManhwaReader"
        private const val SETTLE_MS = 220L
        private const val EARLY_MARGIN = 0.06f
        /** Сколько ждать, пока кнопка спрячется перед снимком */
        private const val HIDE_MS = 50L
        private const val BLANK_PAUSE_MS = 150L
        private const val FISH_PREFETCH = 3
        private const val ICON_PLAY = "▶"
        private const val ICON_PAUSE = "❚❚"
        private const val ICON_BUSY = "⋯"

        @Volatile
        var instance: ReaderService? = null
            private set
    }
}
