package com.manhwavoice.reader

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

object Prefs {
    fun get(c: Context): SharedPreferences = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Скорость речи, 50..200 (%) */
    fun rate(p: SharedPreferences) = p.getInt(KEY_RATE, 100) / 100f
    /** Шаг прокрутки в % высоты экрана, 40..75 */
    fun scrollFraction(p: SharedPreferences) = p.getInt(KEY_SCROLL, 60) / 100f
    /** Пауза после прочитанного экрана, мс */
    fun pauseAfterSpeech(p: SharedPreferences) = p.getInt(KEY_PAUSE_TEXT, DEFAULT_PAUSE_TEXT).toLong()
    /** Пауза на экране без текста, мс */
    fun pauseNoText(p: SharedPreferences) = p.getInt(KEY_PAUSE_EMPTY, DEFAULT_PAUSE_EMPTY).toLong()

    /** Листать и распознавать следующий экран, пока звучит последняя реплика */
    fun earlyScroll(p: SharedPreferences) = p.getBoolean(KEY_EARLY_SCROLL, true)
    const val KEY_EARLY_SCROLL = "early_scroll"

    /** Порядок реплик справа налево (манга), иначе слева направо (манхва, вебтун) */
    fun rtl(p: SharedPreferences) = p.getBoolean(KEY_RTL, false)
    const val KEY_RTL = "read_rtl"

    /** Неподвижные панели сайта (шапка, кнопки внизу) — запоминаются для каждого приложения */
    fun insets(p: SharedPreferences, pkg: String?): Overlays.Insets? {
        val v = p.getString(KEY_INSETS + (pkg ?: ""), null) ?: return null
        val parts = v.split(',')
        if (parts.size != 2) return null
        val t = parts[0].toFloatOrNull() ?: return null
        val b = parts[1].toFloatOrNull() ?: return null
        return Overlays.Insets(t, b)
    }

    fun saveInsets(p: SharedPreferences, pkg: String?, i: Overlays.Insets) {
        p.edit().putString(KEY_INSETS + (pkg ?: ""), "${i.top},${i.bottom}").apply()
    }

    private const val KEY_INSETS = "insets_"

    /** Пауза между соседними репликами одного экрана, мс */
    fun pauseBetween(p: SharedPreferences) = p.getInt(KEY_PAUSE_BETWEEN, DEFAULT_PAUSE_BETWEEN).toLong()
    /** Восстанавливать букву «ё» перед озвучкой */
    fun restoreYo(p: SharedPreferences) = p.getBoolean(KEY_YO, true)
    /** Живые эмоции: теги в Fish Audio и динамическая интонация в системном голосе */
    fun emotions(p: SharedPreferences) = p.getBoolean(KEY_EMOTIONS, true)
    /** При ошибке Fish Audio (нет сети) читать системным голосом телефона (по умолчанию выкл., чтобы не влезал робот) */
    fun fishFallbackSystem(p: SharedPreferences) = p.getBoolean(KEY_FISH_FALLBACK_SYSTEM, false)
    /** Склеивать разорванные на два пузыря предложения в одну реплику */
    fun mergeBubbles(p: SharedPreferences) = p.getBoolean(KEY_MERGE_BUBBLES, true)
    /** Подсвечивать текущий озвучиваемый пузырь поверх страницы */
    fun highlightBubble(p: SharedPreferences) = p.getBoolean(KEY_HIGHLIGHT, true)
    /** Пользовательский словарь произношений («Сон Джин-Ву = Сон Джинву») */
    fun pronDict(p: SharedPreferences) = p.getString(KEY_PRON_DICT, "").orEmpty()

    const val DEFAULT_PAUSE_TEXT = 200
    const val DEFAULT_PAUSE_EMPTY = 600
    const val DEFAULT_PAUSE_BETWEEN = 220

    /** Высота голоса, 50..200 (%) */
    fun pitch(p: SharedPreferences) = p.getInt(KEY_PITCH, 100) / 100f

    const val KEY_RATE = "rate"
    const val KEY_PITCH = "pitch"
    const val KEY_ENGINE = "tts_engine"
    const val KEY_VOICE = "tts_voice"
    const val KEY_NARRATOR_VOICE = "tts_narrator_voice"
    const val KEY_FISH_KEY = "fish_key"
    const val KEY_FISH_VOICE = "fish_voice"
    const val KEY_FISH_FREE = "fish_free"
    const val KEY_FISH_MODEL = "fish_model"
    const val KEY_FISH_VOICE_TITLE = "fish_voice_title"
    const val KEY_FISH_VOICE_COVER = "fish_voice_cover"
    const val KEY_FISH_NARRATOR_VOICE = "fish_narrator_voice"
    const val KEY_FISH_NARRATOR_TITLE = "fish_narrator_title"
    const val KEY_FISH_NARRATOR_COVER = "fish_narrator_cover"
    const val KEY_FISH_RECENTS = "fish_recents"
    const val KEY_SCROLL = "scroll"
    const val KEY_PAUSE_TEXT = "pause_text"
    const val KEY_PAUSE_EMPTY = "pause_empty"
    const val KEY_PAUSE_BETWEEN = "pause_between"
    const val KEY_YO = "restore_yo"
    const val KEY_EMOTIONS = "voice_emotions"
    const val KEY_FISH_FALLBACK_SYSTEM = "fish_fallback_system"
    const val KEY_MERGE_BUBBLES = "merge_bubbles"
    const val KEY_HIGHLIGHT = "highlight_bubble"
    const val KEY_PRON_DICT = "pron_dict"
    const val KEY_BTN_X = "btn_x"
    const val KEY_BTN_Y = "btn_y"
}

/** Маленький «отпечаток» экрана, чтобы понять, сдвинулась ли страница после прокрутки. */
object Fingerprint {
    private const val GW = 36
    private const val GH = 64

    fun of(src: Bitmap, exclude: Rect?): IntArray {
        val small = Bitmap.createScaledBitmap(src, GW, GH, true)
        val px = IntArray(GW * GH)
        small.getPixels(px, 0, GW, 0, 0, GW, GH)
        if (small != src) small.recycle()
        val sx = src.width / GW.toFloat()
        val sy = src.height / GH.toFloat()
        val cell = Rect()
        return IntArray(px.size) { i ->
            val cx = i % GW
            val cy = i / GW
            cell.set((cx * sx).toInt(), (cy * sy).toInt(), ((cx + 1) * sx).toInt(), ((cy + 1) * sy).toInt())
            if (exclude != null && Rect.intersects(exclude, cell)) 0
            else {
                val p = px[i]
                (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
            }
        }
    }

    /** Экраны практически одинаковые. */
    fun same(a: IntArray, b: IntArray): Boolean {
        var s = 0L
        for (i in a.indices) s += abs(a[i] - b[i])
        return s.toDouble() / a.size < 3.0
    }

    /** Экран почти однотонный (белый или чёрный промежуток между кадрами). */
    fun isUniform(a: IntArray): Boolean {
        val mean = a.average()
        var v = 0.0
        for (x in a) v += (x - mean) * (x - mean)
        return sqrt(v / a.size) < 6.0
    }
}

/** Выбор движка и голоса синтеза речи. */
object Voices {
    val RU: Locale = Locale.forLanguageTag("ru-RU")

    /** Системный движок синтеза речи (Fish Audio — не системный, для него берём движок по умолчанию). */
    fun enginePref(p: SharedPreferences): String? =
        p.getString(Prefs.KEY_ENGINE, null)?.takeIf { it.isNotEmpty() && it != FishTts.ENGINE_ID }

    fun create(context: Context, enginePkg: String?, listener: TextToSpeech.OnInitListener): TextToSpeech =
        if (enginePkg == null) TextToSpeech(context, listener) else TextToSpeech(context, listener, enginePkg)

    /** Русские голоса, установленные в движке: сначала те, что работают без интернета. */
    fun russianVoices(tts: TextToSpeech): List<Voice> =
        runCatching { tts.voices }.getOrNull().orEmpty()
            .filter { v ->
                v.locale.language == "ru" &&
                    v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
            }
            .sortedWith(compareBy<Voice>({ it.isNetworkConnectionRequired }, { it.name }))

    fun describe(v: Voice, index: Int): String {
        val net = if (v.isNetworkConnectionRequired) "нужен интернет" else "без интернета"
        return "Голос ${index + 1} · $net\n${v.name}"
    }

    /** Применяет голос (основной или рассказчика), высоту и скорость с учётом стиля реплики. */
    fun apply(tts: TextToSpeech, p: SharedPreferences, style: SpeechStyle = SpeechStyle.NORMAL) {
        val wantNarrator = SpeechText.roleOf(style) == VoiceRole.NARRATOR
        val narratorName = if (wantNarrator) p.getString(Prefs.KEY_NARRATOR_VOICE, null)?.takeIf { it.isNotBlank() } else null
        val name = narratorName ?: p.getString(Prefs.KEY_VOICE, null)
        if (name != null && tts.voice?.name != name) {
            russianVoices(tts).firstOrNull { it.name == name }?.let { tts.setVoice(it) }
        } else if (name == null && tts.voice?.locale?.language != "ru") {
            tts.setLanguage(RU)
        }
        val (rateMul, pitchMul) = if (Prefs.emotions(p)) SpeechText.systemProsody(style) else (1f to 1f)
        // Если для рассказчика выбран отдельный голос — не сдвигаем ему высоту, чтобы звучал естественно
        val effPitchMul = if (narratorName != null) 1f else pitchMul
        tts.setPitch((Prefs.pitch(p) * effPitchMul).coerceIn(0.5f, 2.0f))
        tts.setSpeechRate((Prefs.rate(p) * rateMul).coerceIn(0.5f, 2.0f))
    }
}
