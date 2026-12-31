package com.manhwavoice.reader

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.PresetReverb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Озвучка через Fish Audio (нейросетевые голоса, нужен интернет и API-ключ).
 * Поддерживает выбор модели (S3 Pro / Drama 3 / S2.1 Pro), второй голос рассказчика,
 * дисковый LRU-кэш, мягкий retry, 128 кбит/с MP3, клиентское ускорение >1.25×
 * и аудио-эффекты (эхо для мыслей, фильтр Системы, громкость крика/шёпота).
 */
object FishTts {

    const val ENGINE_ID = "fish"
    const val MODEL_S3_FREE = "s3-pro-free"
    const val MODEL_S3_PAID = "s3-pro"
    const val MODEL_DRAMA = "drama-3"
    const val MODEL_FREE = "s2.1-pro-free"
    const val MODEL_PAID = "s2.1-pro"
    private const val API = "https://api.fish.audio/v1/tts"
    private const val API_MAX_SPEED = 1.25f
    private const val CACHE_DIR_NAME = "fish_cache"
    private const val CACHE_MAX_FILES = 240
    private const val CACHE_MAX_BYTES = 40L * 1024 * 1024
    private const val S3_FREE_COOLDOWN_MS = 5L * 60 * 1000

    @Volatile private var s3FreeCooldownUntil = 0L
    private val pendingFallbackNote = AtomicReference<String?>(null)

    enum class Model(val id: String, val label: String, val subtitle: String, val free: Boolean) {
        S21_FREE(MODEL_FREE, "S2.1 · Беспл.", "Бесплатная, быстрая и стабильная", true),
        S3_FREE(MODEL_S3_FREE, "S3 Pro · Беспл.", "Бесплатная S3 (бывают очереди; при зависании — автопереход на S2.1)", true),
        S3_PAID(MODEL_S3_PAID, "S3 Pro", "Флагманская, минимальная задержка", false),
        DRAMA(MODEL_DRAMA, "Drama 3 🎭", "Актёрская игра и яркие эмоции", false),
        S21_PAID(MODEL_PAID, "S2.1 Pro", "Предыдущая платная", false);

        companion object {
            fun byId(id: String?): Model = values().firstOrNull { it.id == id } ?: S21_FREE
        }
    }

    /** Сбрасывает временный автооткат с s3-pro-free (например, когда пользователь сам переключил модель). */
    fun resetFallback() {
        s3FreeCooldownUntil = 0L
        pendingFallbackNote.set(null)
    }

    /** Возвращает и очищает уведомление об автопереходе s3-pro-free → s2.1-pro-free. */
    fun consumeFallbackNote(): String? = pendingFallbackNote.getAndSet(null)

    class FishError(message: String, val statusCode: Int = 0, val retryAfterMs: Long = 0L) : Exception(message)

    fun enabled(p: SharedPreferences) = p.getString(Prefs.KEY_ENGINE, null) == ENGINE_ID

    /** Из ссылки вида https://fish.audio/m/802e3bc2... достаёт ID голоса. */
    fun normalizeVoiceId(raw: String): String {
        val s = raw.trim()
        return Regex("[0-9a-fA-F]{32}").find(s)?.value?.lowercase() ?: s
    }

    fun model(p: SharedPreferences): String {
        val saved = p.getString(Prefs.KEY_FISH_MODEL, null)
        if (!saved.isNullOrBlank()) return saved
        return if (p.getBoolean(Prefs.KEY_FISH_FREE, true)) MODEL_FREE else MODEL_S3_PAID
    }

    /** ID голоса для стиля: рассказчик и мысли могут звучать вторым голосом, если он выбран. */
    fun voiceFor(p: SharedPreferences, style: SpeechStyle): String {
        val wantNarrator = SpeechText.roleOf(style) == VoiceRole.NARRATOR
        val narrator = if (wantNarrator) normalizeVoiceId(p.getString(Prefs.KEY_FISH_NARRATOR_VOICE, "").orEmpty()) else ""
        return narrator.ifEmpty { normalizeVoiceId(p.getString(Prefs.KEY_FISH_VOICE, "").orEmpty()) }
    }

    fun isFreeModel(modelId: String) = modelId.endsWith("-free")

    fun isFreeModel(p: SharedPreferences) = isFreeModel(model(p))

    /**
     * Скорость делится на две части:
     *  - на бесплатных моделях (`s3-pro-free`, `s2.1-pro-free`) Fish Audio запрещает кастомный
     *    `prosody.speed != 1.0` (отдаёт HTTP 400 unsupported_parameter), поэтому в API всегда
     *    идёт стандартная 1.0× (без поля prosody), а нужную скорость задаём на клиенте плеером;
     *  - на платных моделях отдаём в API до 1.25× для чистой дикции, остаток — плеером.
     */
    fun splitSpeed(targetRate: Float, isFreeModel: Boolean = false): Pair<Float, Float> {
        val r = targetRate.coerceIn(0.5f, 2.0f)
        if (isFreeModel) return 1.0f to r
        val api = r.coerceAtMost(API_MAX_SPEED)
        val client = (r / api).coerceIn(0.5f, 2.0f)
        return api to client
    }

    /** Собирает JSON-тело запроса к POST /v1/tts (проверяется тестами). */
    internal fun buildRequestBody(text: String, modelId: String, voice: String, apiRate: Float): JSONObject =
        JSONObject().apply {
            put("text", text)
            put("format", "mp3")
            put("mp3_bitrate", 128)   // 128 кбит/с: чистые русские шипящие, ~20 КБ разницы на фразу
            put("latency", "balanced")
            put("normalize", true)
            put("language", "ru")
            if (voice.isNotEmpty()) put("reference_id", voice)
            // Бесплатные модели Fish Audio не поддерживают кастомный prosody (отдают 400)
            if (!isFreeModel(modelId) && abs(apiRate - 1.0f) > 0.01f) {
                put("prosody", JSONObject().put("speed", apiRate.toDouble()))
            }
        }

    /**
     * Синтезирует фразу в mp3-файл (с дисковым LRU-кэшем, короткими таймаутами на бесплатных
     * моделях и автопереходом s3-pro-free → s2.1-pro-free при зависании/ошибке).
     * Возвращает кэшированный файл — удалять его после проигрывания НЕ нужно.
     * Блокирующий вызов — не из главного потока.
     */
    fun synthesize(
        context: Context,
        p: SharedPreferences,
        text: String,
        voiceOverride: String? = null,
        style: SpeechStyle = SpeechStyle.NORMAL,
        allowFallback: Boolean = true,
        connRef: AtomicReference<HttpURLConnection?>? = null,
        bypassCache: Boolean = false
    ): File {
        val key = p.getString(Prefs.KEY_FISH_KEY, "").orEmpty().trim()
        if (key.isEmpty()) throw FishError("не указан API-ключ Fish Audio (раздел «Голос»)")
        val voice = if (voiceOverride != null) normalizeVoiceId(voiceOverride) else voiceFor(p, style)
        val requestedModel = model(p)
        val modelId = if (allowFallback && requestedModel == MODEL_S3_FREE && System.currentTimeMillis() < s3FreeCooldownUntil) {
            MODEL_FREE
        } else {
            requestedModel
        }
        val (apiRate, _) = splitSpeed(Prefs.rate(p), isFreeModel(modelId))

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val cacheKey = sha256("$modelId|$voice|${String.format(Locale.US, "%.2f", apiRate)}|$text")
        val cached = File(cacheDir, "$cacheKey.mp3")
        if (!bypassCache && cached.exists() && cached.length() >= 100) {
            cached.setLastModified(System.currentTimeMillis())
            return cached
        }

        val tmp = File(cacheDir, "$cacheKey.${System.nanoTime()}.tmp")
        try {
            val usedModel = requestWithRetry(key, modelId, voice, apiRate, text, tmp, allowFallback, connRef)
            if (tmp.length() < 100) {
                tmp.delete()
                throw FishError("Fish Audio вернул пустой звук")
            }
            val finalKey = if (usedModel == modelId) cacheKey
            else sha256("$usedModel|$voice|${String.format(Locale.US, "%.2f", apiRate)}|$text")
            val finalFile = File(cacheDir, "$finalKey.mp3")
            finalFile.delete()
            if (!tmp.renameTo(finalFile)) {
                tmp.copyTo(finalFile, overwrite = true)
                tmp.delete()
            }
            finalFile.setLastModified(System.currentTimeMillis())
            trimCache(cacheDir)
            return finalFile
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /** Отменяемая обёртка над [synthesize]: при отмене корутины сразу закрывает сокет. */
    suspend fun synthesizeSuspend(
        context: Context,
        p: SharedPreferences,
        text: String,
        voiceOverride: String? = null,
        style: SpeechStyle = SpeechStyle.NORMAL,
        allowFallback: Boolean = true,
        bypassCache: Boolean = false
    ): File {
        val connRef = AtomicReference<HttpURLConnection?>(null)
        return suspendCancellableCoroutine { cont ->
            val thread = Thread {
                val r = runCatching { synthesize(context, p, text, voiceOverride, style, allowFallback, connRef, bypassCache) }
                if (cont.isActive) {
                    r.onSuccess { cont.resume(it) }
                        .onFailure { cont.resumeWith(Result.failure(it)) }
                }
            }.apply { name = "fish-tts"; isDaemon = true }
            cont.invokeOnCancellation {
                runCatching { connRef.getAndSet(null)?.disconnect() }
                thread.interrupt()
            }
            thread.start()
        }
    }

    private fun requestWithRetry(
        key: String,
        modelId: String,
        voice: String,
        apiRate: Float,
        text: String,
        outFile: File,
        allowFallback: Boolean,
        connRef: AtomicReference<HttpURLConnection?>?
    ): String {
        var activeModel = modelId
        var lastError: Exception? = null
        var fellBack = false
        val maxAttempts = if (allowFallback) 3 else 1
        for (attempt in 0 until maxAttempts) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            try {
                doRequest(key, activeModel, voice, apiRate, text, outFile, connRef)
                return activeModel
            } catch (e: FishError) {
                lastError = e
                // На s3-pro-free часто бывают очереди/таймауты или ограничения — сразу уходим на быструю s2.1-pro-free
                if (allowFallback && !fellBack && activeModel == MODEL_S3_FREE && e.statusCode != 401) {
                    s3FreeCooldownUntil = System.currentTimeMillis() + S3_FREE_COOLDOWN_MS
                    pendingFallbackNote.set("S3 Pro Беспл.: ${e.message}. Временно переключил на S2.1 Беспл.")
                    activeModel = MODEL_FREE
                    fellBack = true
                    continue
                }
                if (attempt + 1 < maxAttempts && (e.statusCode == 429 || e.statusCode == 503 || e.statusCode >= 500)) {
                    val waitMs = if (e.retryAfterMs > 0L) e.retryAfterMs.coerceIn(300L, 3000L)
                    else 700L * (attempt + 1)
                    Thread.sleep(waitMs)
                    continue
                }
                throw e
            } catch (e: IOException) {
                lastError = e
                val reason = if (e is SocketTimeoutException) "слишком долгий ответ (таймаут)" else "обрыв связи"
                if (allowFallback && !fellBack && activeModel == MODEL_S3_FREE) {
                    s3FreeCooldownUntil = System.currentTimeMillis() + S3_FREE_COOLDOWN_MS
                    pendingFallbackNote.set("S3 Pro Беспл.: $reason. Временно переключил на S2.1 Беспл.")
                    activeModel = MODEL_FREE
                    fellBack = true
                    continue
                }
                if (attempt + 1 < maxAttempts) {
                    Thread.sleep(500L * (attempt + 1))
                    continue
                }
                throw if (e is SocketTimeoutException) FishError("сервер не ответил вовремя ($reason)") else e
            }
        }
        throw lastError ?: FishError("нет связи с Fish Audio")
    }

    private fun parseErrorDetails(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return runCatching {
            val j = JSONObject(raw)
            j.optString("message").takeIf { it.isNotBlank() }
                ?: j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: j.optString("detail").takeIf { it.isNotBlank() }
                ?: raw.trim()
        }.getOrElse { raw.trim() }.take(150)
    }

    private fun doRequest(
        key: String,
        modelId: String,
        voice: String,
        apiRate: Float,
        text: String,
        outFile: File,
        connRef: AtomicReference<HttpURLConnection?>?
    ) {
        val body = buildRequestBody(text, modelId, voice, apiRate)
        val free = isFreeModel(modelId)

        val conn = URL(API).openConnection() as HttpURLConnection
        connRef?.set(conn)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            // Для бесплатной s3-pro-free короткий таймаут: если очередь висит >8 с — сразу переключаемся на s2.1
            conn.connectTimeout = if (free) 7000 else 10000
            conn.readTimeout = if (modelId == MODEL_S3_FREE) 8000 else if (free) 15000 else 25000
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("model", modelId)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != 200) {
                val rawErr = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                val details = parseErrorDetails(rawErr)
                val errCode = conn.getHeaderField("x-fish-error-code").orEmpty()
                val retrySec = conn.getHeaderField("Retry-After")?.trim()?.toDoubleOrNull()
                val retryMs = if (retrySec != null && retrySec > 0) (retrySec * 1000).toLong() else 0L
                val suffix = listOf(errCode, details).filter { it.isNotBlank() }.joinToString(": ")
                throw FishError(
                    when (code) {
                        401 -> "неверный API-ключ Fish Audio"
                        402 -> "на счёте Fish Audio нет денег — выберите бесплатную модель или пополните баланс"
                        404 -> "голос или модель не найдены" + (if (suffix.isNotBlank()) " ($suffix)" else "")
                        429 -> "слишком много запросов к Fish Audio, попробуйте позже"
                        503 -> "сервер Fish Audio перегружен, попробуйте позже"
                        else -> "Fish Audio ответил $code" + (if (suffix.isNotBlank()) " — $suffix" else "")
                    },
                    code,
                    retryMs
                )
            }
            conn.inputStream.use { input -> outFile.outputStream().use { input.copyTo(it) } }
        } finally {
            connRef?.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    /** Удаляет устаревшие файлы из кэша Fish Audio, если он разросся. */
    @Synchronized
    private fun trimCache(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp3") } ?: return
        var totalBytes = files.sumOf { it.length() }
        if (files.size <= CACHE_MAX_FILES && totalBytes <= CACHE_MAX_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        var count = sorted.size
        for (f in sorted) {
            if (count <= (CACHE_MAX_FILES * 0.8).toInt() && totalBytes <= (CACHE_MAX_BYTES * 0.8).toLong()) break
            totalBytes -= f.length()
            f.delete()
            count--
        }
    }

    fun clearCache(context: Context) {
        File(context.cacheDir, CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
        context.cacheDir.listFiles()?.filter { it.name.startsWith("fish_") }?.forEach { it.delete() }
    }

    private fun sha256(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString().take(32)
    }

    private class FxBundle(
        val reverb: PresetReverb? = null,
        val eq: Equalizer? = null,
        val loud: LoudnessEnhancer? = null
    ) {
        fun release() {
            runCatching { reverb?.release() }
            runCatching { eq?.release() }
            runCatching { loud?.release() }
        }
    }

    private fun attachEffects(mp: MediaPlayer, style: SpeechStyle, enableFx: Boolean): FxBundle {
        if (!enableFx) return FxBundle()
        val session = mp.audioSessionId
        return when (style) {
            SpeechStyle.THOUGHT -> {
                // Лёгкое эхо «мысли в голове»
                val rev = runCatching {
                    PresetReverb(0, session).apply {
                        preset = PresetReverb.PRESET_SMALLROOM
                        enabled = true
                        mp.attachAuxEffect(id)
                        mp.setAuxEffectSendLevel(0.45f)
                    }
                }.getOrNull()
                mp.setVolume(0.92f, 0.92f)
                FxBundle(reverb = rev)
            }
            SpeechStyle.SYSTEM -> {
                // Лёгкий полосовой «системный» фильтр: прибираем низы и самый верх, выделяем середину
                val eq = runCatching {
                    Equalizer(0, session).apply {
                        val range = bandLevelRange
                        val lo = range[0].toInt()
                        val hi = range[1].toInt()
                        for (b in 0 until numberOfBands.toInt()) {
                            val freqHz = getCenterFreq(b.toShort()) / 1000
                            val target = when {
                                freqHz < 300 -> (lo * 0.65f).toInt()
                                freqHz in 900..3200 -> (hi * 0.35f).toInt()
                                freqHz > 6000 -> (lo * 0.35f).toInt()
                                else -> 0
                            }
                            setBandLevel(b.toShort(), target.coerceIn(lo, hi).toShort())
                        }
                        enabled = true
                    }
                }.getOrNull()
                FxBundle(eq = eq)
            }
            SpeechStyle.SHOUT -> {
                val loud = runCatching {
                    LoudnessEnhancer(session).apply {
                        setTargetGain(250) // +2.5 дБ
                        enabled = true
                    }
                }.getOrNull()
                FxBundle(loud = loud)
            }
            SpeechStyle.WHISPER -> {
                mp.setVolume(0.76f, 0.76f)
                FxBundle()
            }
            else -> FxBundle()
        }
    }

    private fun preparePlayer(file: File, style: SpeechStyle, enableFx: Boolean): Pair<MediaPlayer, FxBundle> {
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(file.absolutePath)
            prepare()
        }
        val fx = attachEffects(mp, style, enableFx)
        return mp to fx
    }

    private fun startWithSpeed(mp: MediaPlayer, clientSpeed: Float) {
        // Сначала start(), затем playbackParams: установка speed до listeners на ряде Android-устройств
        // неявно запускает воспроизведение раньше времени
        mp.start()
        if (abs(clientSpeed - 1f) > 0.02f) {
            runCatching { mp.playbackParams = mp.playbackParams.setSpeed(clientSpeed) }
        }
    }

    /**
     * Проигрывает файл и ждёт окончания. Подготовка кодека — в Dispatchers.IO,
     * чтобы не тормозить главный поток. При отмене (пауза) сразу замолкает.
     */
    suspend fun play(
        file: File,
        clientSpeed: Float = 1f,
        style: SpeechStyle = SpeechStyle.NORMAL,
        enableFx: Boolean = true
    ): Boolean {
        val prepared = withContext(Dispatchers.IO) {
            runCatching { preparePlayer(file, style, enableFx) }.getOrNull()
        } ?: return false
        val (mp, fx) = prepared
        return suspendCancellableCoroutine { cont ->
            fun cleanup() {
                fx.release()
                runCatching { mp.release() }
            }
            mp.setOnCompletionListener {
                cleanup()
                if (cont.isActive) cont.resume(true)
            }
            mp.setOnErrorListener { _, _, _ ->
                cleanup()
                if (cont.isActive) cont.resume(false)
                true
            }
            cont.invokeOnCancellation {
                runCatching { mp.stop() }
                cleanup()
            }
            try {
                startWithSpeed(mp, clientSpeed)
            } catch (e: Exception) {
                cleanup()
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    /** Проигрывание без корутин — для кнопки «Прослушать» на экране настроек. */
    fun playOnce(file: File, clientSpeed: Float = 1f, onDone: () -> Unit = {}): MediaPlayer? = try {
        val (mp, fx) = preparePlayer(file, SpeechStyle.NORMAL, enableFx = false)
        mp.apply {
            setOnCompletionListener { fx.release(); runCatching { it.release() }; onDone() }
            setOnErrorListener { m, _, _ -> fx.release(); runCatching { m.release() }; onDone(); true }
            startWithSpeed(this, clientSpeed)
        }
    } catch (e: Exception) {
        onDone()
        null
    }
}
