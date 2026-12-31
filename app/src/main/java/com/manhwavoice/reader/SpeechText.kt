package com.manhwavoice.reader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Запись пользовательского словаря произношений: «Сон Джин-Ву = Сон Джинву». */
data class PronunciationRule(val from: String, val to: String) {
    val regex: Regex = Regex("(?iu)(?<![\\p{L}\\d])${Regex.escape(from)}(?![\\p{L}\\d])")
}

/** Логическая роль для выбора голоса (диалог vs рассказчик/мысли vs система). */
enum class VoiceRole { MAIN, NARRATOR, SYSTEM }

/**
 * Подготовка комиксного текста к озвучке: ёфикация, нормализация заиканий/растяжек/междометий
 * и RPG-терминов, пользовательский словарь произношений, теги эмоций Fish Audio,
 * склейка разорванных пузырей и ритмические паузы между репликами.
 * Чистый Kotlin без Android — проверяется unit-тестами.
 */
object SpeechText {

    /** Разбирает многострочный пользовательский словарь произношений. */
    fun parseDictionary(raw: String): List<PronunciationRule> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<PronunciationRule>()
        for (line in raw.lineSequence()) {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith('#') || s.startsWith("//")) continue
            val sep = when {
                "->" in s -> "->"
                "→" in s -> "→"
                "=" in s -> "="
                else -> continue
            }
            val i = s.indexOf(sep)
            val from = s.substring(0, i).trim()
            val to = s.substring(i + sep.length).trim()
            if (from.length >= 2 && to.isNotEmpty()) out += PronunciationRule(from, to)
        }
        // Более длинные ключи применяем первыми («Сон Джин-Ву» раньше «Сон»)
        return out.sortedByDescending { it.from.length }
    }

    /** Какой голос (основной или рассказчика) соответствует стилю реплики. */
    fun roleOf(style: SpeechStyle): VoiceRole = when (style) {
        SpeechStyle.NARRATOR, SpeechStyle.THOUGHT -> VoiceRole.NARRATOR
        SpeechStyle.SYSTEM -> VoiceRole.SYSTEM
        else -> VoiceRole.MAIN
    }

    /** Множители (rate, pitch) для системного Android TTS, чтобы интонация менялась под стиль. */
    fun systemProsody(style: SpeechStyle): Pair<Float, Float> = when (style) {
        SpeechStyle.NORMAL -> 1.00f to 1.00f
        SpeechStyle.SHOUT -> 1.06f to 1.08f
        SpeechStyle.WHISPER -> 0.90f to 0.94f
        SpeechStyle.NARRATOR -> 0.95f to 0.92f
        SpeechStyle.THOUGHT -> 0.93f to 0.90f
        SpeechStyle.SYSTEM -> 1.02f to 0.88f
    }

    private val VOWELS = setOf('а', 'е', 'ё', 'и', 'о', 'у', 'ы', 'э', 'ю', 'я')

    // Заикание на одной букве: «Ч-что?!», «Н-нет...», «Т-ты», «П-постой»
    private val SINGLE_STUTTER = Regex("(?iu)(?<![а-яё])([а-яё])-(?=\\1[а-яё]{1,})")
    // Слоговое заикание: «По-подожди», «Не-невозможно»
    private val SYLLABLE_STUTTER = Regex("(?iu)(?<![а-яё])([а-яё]{2})-(?=\\1[а-яё]{2,})")

    // Повторяющиеся буквы (3+ подряд): «Неееееет!», «Аааааа!», «Стоййй!»
    private val REPEATED_LETTERS = Regex("(?iu)([а-яё])\\1{2,}")

    // Смех («хахахаха», «хехехе», «хихихи»)
    private val LAUGH_HA = Regex("(?iu)(?<![а-яё])(ха){3,}(?![а-яё])")
    private val LAUGH_HE = Regex("(?iu)(?<![а-яё])(хе){3,}(?![а-яё])")
    private val LAUGH_HI = Regex("(?iu)(?<![а-яё])(хи){3,}(?![а-яё])")

    // Комиксные междометия, которые синтезаторы часто читают по буквам
    private val INTERJECTIONS: List<Pair<Regex, String>> = listOf(
        Regex("(?iu)(?<![а-яё])тцк?(?![а-яё])") to "тс",
        Regex("(?iu)(?<![а-яё])пф+(?![а-яё])") to "пфф",
        Regex("(?iu)(?<![а-яё])мгм(?![а-яё])") to "угу",
        Regex("(?iu)(?<![а-яё])хм{2,}(?![а-яё])") to "хмм",
        Regex("(?iu)(?<![а-яё])гм+(?![а-яё])") to "хм",
        Regex("(?iu)(?<![а-яё])гр{2,}(?![а-яё])") to "грр",
        Regex("(?iu)(?<![а-яё])бр{2,}(?![а-яё])") to "брр",
        Regex("(?iu)(?<![а-яё])тс{2,}(?![а-яё])") to "тсс",
        Regex("(?iu)(?<![а-яё])кх+(?![а-яё])") to "кха"
    )

    // RPG / системные термины манхвы
    private val LVL_RE = Regex("(?i)(?<![\\p{L}\\d])lv(?:l)?\\.?\\s*(\\d{1,4})(?![\\p{L}\\d])")
    private val RANK_RE = Regex("(?iu)(?<![\\p{L}\\d])(sss|ss|[sabcdef])[-–—]?(ранг\\p{L}*|класс\\p{L}*)(?![\\p{L}\\d])")
    private val PLUS_NUM = Regex("(?<![\\p{L}\\d])\\+(\\d)")
    private val FRAC_NUM = Regex("(?<![\\p{L}\\d])(\\d{1,5})/(\\d{1,5})(?![\\p{L}\\d])")
    private val RPG_WORDS: List<Pair<Regex, String>> = listOf(
        Regex("(?i)(?<![\\p{L}\\d])hp(?![\\p{L}\\d])") to "хэ-пэ",
        Regex("(?i)(?<![\\p{L}\\d])mp(?![\\p{L}\\d])") to "эм-пэ",
        Regex("(?i)(?<![\\p{L}\\d])sp(?![\\p{L}\\d])") to "эс-пэ",
        Regex("(?i)(?<![\\p{L}\\d])exp(?![\\p{L}\\d])") to "опыт",
        Regex("(?i)(?<![\\p{L}\\d])xp(?![\\p{L}\\d])") to "опыт",
        Regex("(?i)(?<![\\p{L}\\d])npc(?![\\p{L}\\d])") to "эн-пи-си",
        Regex("(?i)(?<![\\p{L}\\d])pvp(?![\\p{L}\\d])") to "пэ-вэ-пэ",
        Regex("(?i)(?<![\\p{L}\\d])dps(?![\\p{L}\\d])") to "дэ-пэ-эс",
        Regex("(?i)(?<![\\p{L}\\d])vip(?![\\p{L}\\d])") to "вип",
        Regex("(?i)(?<![\\p{L}\\d])gm(?![\\p{L}\\d])") to "джи-эм",
        Regex("(?i)(?<![\\p{L}\\d])atk(?![\\p{L}\\d])") to "атака",
        Regex("(?i)(?<![\\p{L}\\d])def(?![\\p{L}\\d])") to "защита",
        Regex("(?i)(?<![\\p{L}\\d])str(?![\\p{L}\\d])") to "сила",
        Regex("(?i)(?<![\\p{L}\\d])agi(?![\\p{L}\\d])") to "ловкость",
        Regex("(?i)(?<![\\p{L}\\d])int(?![\\p{L}\\d])") to "интеллект",
        Regex("(?i)(?<![\\p{L}\\d])vit(?![\\p{L}\\d])") to "выносливость",
        Regex("(?i)(?<![\\p{L}\\d])luk(?![\\p{L}\\d])") to "удача",
        Regex("(?i)(?<![\\p{L}\\d])ok(?![\\p{L}\\d])") to "окей"
    )

    private val HAS_LAUGH = Regex("(?iu)(?<![а-яё])(ха-ха|хе-хе|хи-хи)")
    private val HAS_SIGH = Regex("(?iu)^(уф|эх|ох|ах)[.,…\\s]")
    private val BRACKETS_ANY = Regex("[\\[\\]【】<>]")
    private val END_PUNCT = setOf('.', '!', '?', '…')

    private fun rankName(code: String): String = when (code.lowercase()) {
        "sss" -> "три-эс"
        "ss" -> "дабл-эс"
        "s" -> "эс"
        "a" -> "а"
        "b" -> "бэ"
        "c" -> "цэ"
        "d" -> "дэ"
        "e" -> "е"
        "f" -> "эф"
        else -> code
    }

    /**
     * Полная подготовка реплики к отправке в синтезатор речи.
     * [raw] — распознанный текст; исходник в [TextMemory] не меняется.
     */
    fun prepareForTts(
        raw: String,
        style: SpeechStyle = SpeechStyle.NORMAL,
        forFish: Boolean = false,
        enableYo: Boolean = true,
        enableTags: Boolean = true,
        yo: YoDict? = null,
        userRules: List<PronunciationRule> = emptyList()
    ): String {
        var s = raw.trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return ""

        // 1. В Fish Audio текст в [...] трактуется как служебный тег и не озвучивается!
        //    В манхве в [...] пишут системные сообщения («[Уровень повышен!]») — снимаем скобки.
        val hadBrackets = '[' in s || '【' in s
        if (forFish || hadBrackets) {
            s = BRACKETS_ANY.replace(s, " ").replace(Regex("\\s+"), " ").trim()
        }
        val playful = '~' in s
        s = s.replace("~", "").trim()
        if (s.isEmpty()) return ""

        // 2. Пользовательский словарь произношений (имена героев, термины)
        for (rule in userRules) {
            s = rule.regex.replace(s, Regex.escapeReplacement(rule.to))
        }

        // 3. RPG-термины и числовые записи («Lv.10», «S-ранг», «HP», «+50%», «100/100»)
        s = LVL_RE.replace(s) { "уровень ${it.groupValues[1]}" }
        s = RANK_RE.replace(s) { "${rankName(it.groupValues[1])} ${it.groupValues[2]}" }
        s = PLUS_NUM.replace(s) { "плюс ${it.groupValues[1]}" }
        s = FRAC_NUM.replace(s) { "${it.groupValues[1]} из ${it.groupValues[2]}" }
        for ((re, repl) in RPG_WORDS) s = re.replace(s, repl)

        // 4. Комиксные заикания: «Ч-что?!» → «Что?!» (чтобы TTS не читал «чэ дефис что»)
        var stuttered = false
        if (SINGLE_STUTTER.containsMatchIn(s)) {
            stuttered = true
            s = SINGLE_STUTTER.replace(s) { m ->
                // Сохраняем заглавную, если заикание было в начале фразы («Ч-что» → «Что»)
                val c = m.groupValues[1]
                if (c[0].isUpperCase()) "\u0001" else ""
            }
            // Восстанавливаем заглавную на следующей букве после маркера
            val sb = StringBuilder(s.length)
            var cap = false
            for (ch in s) {
                if (ch == '\u0001') { cap = true; continue }
                sb.append(if (cap && ch.isLetter()) { cap = false; ch.uppercaseChar() } else ch)
            }
            s = sb.toString()
        }
        if (SYLLABLE_STUTTER.containsMatchIn(s)) {
            stuttered = true
            s = SYLLABLE_STUTTER.replace(s) { "${it.groupValues[1]}... " }
        }

        // 5. Растяжки («Неееееет!» → «Неет!» / «Нееет!», «Стоййй!» → «Стой!»)
        val maxVowels = if (forFish) 3 else 2
        s = REPEATED_LETTERS.replace(s) { m ->
            val ch = m.groupValues[1]
            val low = ch[0].lowercaseChar()
            if (low in VOWELS) {
                val keep = min(m.value.length, maxVowels)
                m.value.substring(0, keep)
            } else {
                // Согласные: для «тсс», «грр», «пфф», «шш» оставляем 2, для остальных 1
                val keep = if (low in setOf('с', 'р', 'ф', 'ш', 'м')) 2 else 1
                m.value.substring(0, min(m.value.length, keep))
            }
        }

        // 6. Смех и комиксные междометия
        s = LAUGH_HA.replace(s, "ха-ха-ха")
        s = LAUGH_HE.replace(s, "хе-хе-хе")
        s = LAUGH_HI.replace(s, "хи-хи-хи")
        for ((re, repl) in INTERJECTIONS) s = re.replace(s, repl)

        // 7. Восстановление буквы «ё»
        if (enableYo && yo != null) {
            s = yo.restore(s)
        }

        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return ""

        // 8. Закрывающая пунктуация: без неё нейро-TTS и системный голос часто обрывают интонацию
        if (s.last() !in END_PUNCT) s += "."

        // 9. Эмоциональные теги Fish Audio (s2.1-pro / s3-pro / drama-3)
        if (forFish && enableTags) {
            val tag = fishEmotionTag(s, style, stuttered, playful)
            if (tag != null) s = "$tag $s"
        }
        return s
    }

    /** Подбирает тег актёрской подачи Fish Audio по стилю и содержанию фразы. */
    fun fishEmotionTag(
        text: String,
        style: SpeechStyle,
        stuttered: Boolean = false,
        playful: Boolean = false
    ): String? {
        val letters = text.count { it.isLetter() }
        // Сверхкороткие 1–2-буквенные фразы («А?», «Да.») лучше читать без тега,
        // иначе нейросеть иногда проглатывает короткое слово
        if (letters < 3) return null
        return when (style) {
            SpeechStyle.SHOUT -> "[shouting]"
            SpeechStyle.WHISPER -> "[whispering]"
            SpeechStyle.THOUGHT -> if (letters >= 4) "[softly]" else null
            SpeechStyle.NARRATOR -> if (letters >= 5) "[calm]" else null
            SpeechStyle.SYSTEM -> null
            SpeechStyle.NORMAL -> when {
                letters < 4 -> null
                stuttered -> "[nervous]"
                HAS_LAUGH.containsMatchIn(text) -> "[chuckle]"
                HAS_SIGH.containsMatchIn(text) -> "[sigh]"
                "?!" in text || "!?" in text -> "[surprised]"
                playful -> "[playful]"
                else -> null
            }
        }
    }

    /**
     * Можно ли склеить две соседние реплики в одну (часто одно предложение в манхве
     * разбито на два соприкасающихся пузыря: «Я не могу поверить,» + «что он выжил!»).
     */
    fun canMerge(a: Phrase, b: Phrase, screenH: Int): Boolean {
        val ta = a.text.trim()
        val tb = b.text.trim()
        if (ta.isEmpty() || tb.isEmpty()) return false
        if (ta.length + tb.length > 260) return false
        // Не смешиваем разные роли (рассказчика / Систему с диалогом)
        if (roleOf(a.style) != roleOf(b.style)) return false
        if (a.style == SpeechStyle.SYSTEM || b.style == SpeechStyle.SYSTEM) return false

        // Расстояние между пузырями должно быть небольшим (в пределах одного кадра/группы)
        val vGap = b.box.top - a.box.bottom
        val hGap = max(0, max(a.box.left, b.box.left) - min(a.box.right, b.box.right))
        val refH = max(screenH, 800)
        if (vGap > refH * 0.13f || vGap < -refH * 0.15f) return false
        if (hGap > refH * 0.28f) return false

        val firstLetterB = tb.firstOrNull { it.isLetter() }
        val bStartsLower = firstLetterB != null && firstLetterB.isLowerCase()
        val endsHard = ta.last() in setOf('.', '!', '?')
        val endsEllipsis = ta.endsWith("...") || ta.endsWith("…")
        val endsCommaOrDash = ta.last() in setOf(',', ';', ':', '—', '–', '-')

        return when {
            endsCommaOrDash -> true
            endsEllipsis -> bStartsLower || tb.startsWith("...") || tb.startsWith("…")
            !endsHard -> bStartsLower || a.box.bottom + max(a.letterH, 20) * 2 >= b.box.top
            else -> false
        }
    }

    /** Склеивает два куска одной фразы в общую реплику. */
    fun mergePhrases(a: Phrase, b: Phrase): Phrase {
        val ta = a.text.trim()
        val tb = b.text.trim()
        val joined = when {
            ta.endsWith("...") && tb.startsWith("...") -> ta + " " + tb.removePrefix("...").trimStart()
            ta.endsWith("…") && tb.startsWith("…") -> ta + " " + tb.removePrefix("…").trimStart()
            else -> "$ta $tb"
        }
        // Если вторая часть — крик, сохраняем повышенную выразительность
        val style = if (b.style == SpeechStyle.SHOUT || a.style == SpeechStyle.SHOUT) SpeechStyle.SHOUT else a.style
        return Phrase(
            text = joined,
            box = a.box.union(b.box),
            conf = (a.conf + b.conf) / 2.0,
            style = style,
            allCaps = a.allCaps && b.allCaps,
            letterH = max(a.letterH, b.letterH)
        )
    }

    /**
     * Динамическая микропауза между репликами одного экрана:
     *  - между обычными пузырями — [baseMs];
     *  - при переходе к новому кадру (большой вертикальный зазор) — ×1.7;
     *  - при смене роли (диалог ↔ рассказчик ↔ система) — +120 мс.
     */
    fun pauseBetweenMs(prev: Phrase?, cur: Phrase, screenH: Int, baseMs: Long): Long {
        if (prev == null || baseMs <= 0L) return 0L
        var ms = baseMs
        val vGap = cur.box.top - prev.box.bottom
        if (screenH > 0 && vGap > screenH * 0.12f) {
            ms = (ms * 1.7f).toLong()
        }
        if (roleOf(prev.style) != roleOf(cur.style)) {
            ms += 120L
        }
        return ms.coerceIn(0L, 1200L)
    }
}
