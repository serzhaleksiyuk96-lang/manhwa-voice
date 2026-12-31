package com.manhwavoice.reader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Оттенок пузыря/рамки (определяется по цветному снимку до перевода в оттенки серого). */
enum class BubbleTint { NEUTRAL, BLUE, RED, WARM, DARK }

/**
 * Речевой стиль реплики: нужен для автоматических эмоций (теги Fish Audio),
 * выбора второго голоса (рассказчик/мысли), аудио-эффектов и динамической интонации.
 */
enum class SpeechStyle {
    NORMAL,
    SHOUT,
    WHISPER,
    NARRATOR,
    THOUGHT,
    SYSTEM
}

/**
 * Классификация оттенка пузыря и стиля речи по визуальным признакам кадра и тексту.
 * Чистый Kotlin без Android — проверяется unit-тестами.
 */
object StyleDetector {

    private val SYSTEM_WORDS = Regex(
        "(?i)\\b(уровень|уровня|навык|навыка|система|системное|квест|задание|ранг|ранга|опыт|опыта|мана|маны|здоровье|получен|получено|активирован|повышен|уведомление|предупреждение|характеристик|инвентарь|статус|hp|mp|xp|exp|lvl|lv)\\b"
    )
    private val SYSTEM_PREFIX = Regex("(?i)^(система|уведомление|квест|задание|предупреждение|навык|статус)\\s*[:\\-—]")
    private val BRACKETED = Regex("^\\s*[\\[【<«][^\\]】>»]{2,}[\\]】>»]\\s*[.!?…]*\\s*$")

    /**
     * Определяет преобладающий оттенок фона/рамки надписи по цветному снимку рабочего масштаба.
     * Синие панели — окна Системы, красные — ярость/угроза, тёплые бежево-жёлтые — рассказчик.
     */
    fun detectTint(
        argb: IntArray?,
        w: Int,
        h: Int,
        box: Box,
        inverse: Boolean,
        bubble: Bubble?
    ): BubbleTint {
        if (argb == null || w <= 0 || h <= 0 || argb.size < w * h) {
            return if (inverse) BubbleTint.DARK else BubbleTint.NEUTRAL
        }
        // Для пузыря берём пиксели строго внутри его формы, чтобы фон рисунка по углам
        // прямоугольной рамки вокруг овала не окрашивал белый диалог в цвет рассказчика
        val pad = if (bubble != null) 0 else 4
        val x0 = max(0, box.left - pad)
        val y0 = max(0, box.top - pad)
        val x1 = min(w, box.right + pad)
        val y1 = min(h, box.bottom + pad)
        if (x1 <= x0 || y1 <= y0) return if (inverse) BubbleTint.DARK else BubbleTint.NEUTRAL

        val stepX = max(1, (x1 - x0) / 24)
        val stepY = max(1, (y1 - y0) / 24)
        var total = 0
        var blue = 0
        var red = 0
        var warm = 0
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            while (x < x1) {
                if (bubble != null && !bubble.inside(x, y)) {
                    x += stepX
                    continue
                }
                val p = argb[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val lum = (r * 30 + g * 59 + b * 11) / 100
                // Пропускаем почти чёрные «чернила» букв внутри светлых пузырей
                val isInk = if (inverse) lum > 225 else lum < 45
                if (!isInk) {
                    total++
                    val sat = mx - mn
                    if (sat >= 28) {
                        when {
                            b > r + 24 && b >= g - 12 -> blue++
                            r > g + 34 && r > b + 34 -> red++
                            r > b + 24 && g > b + 16 && r >= g - 12 && lum >= 155 -> warm++
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        if (total < 8) return if (inverse) BubbleTint.DARK else BubbleTint.NEUTRAL
        val threshold = max(3, (total * 0.16f).toInt())
        val warmThreshold = max(4, (total * 0.35f).toInt())
        return when {
            blue >= threshold && blue >= red && blue >= warm -> BubbleTint.BLUE
            red >= threshold && red > blue && red >= warm -> BubbleTint.RED
            !inverse && warm >= warmThreshold && bubble != null -> BubbleTint.WARM
            inverse -> BubbleTint.DARK
            else -> BubbleTint.NEUTRAL
        }
    }

    /** Определяет стиль реплики по форме пузыря, цвету, кеглю и тексту. */
    fun classify(
        text: String,
        allCaps: Boolean,
        hasBubble: Boolean,
        shape: BubbleShape?,
        tint: BubbleTint,
        letterH: Int,
        medianLetterH: Int
    ): SpeechStyle {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return SpeechStyle.NORMAL

        // 1. Системное окно (ЛитРПГ / «Система» в манхве)
        val hasSysWords = SYSTEM_WORDS.containsMatchIn(trimmed)
        if (BRACKETED.matches(trimmed) || SYSTEM_PREFIX.containsMatchIn(trimmed)) {
            return SpeechStyle.SYSTEM
        }
        if (tint == BubbleTint.BLUE && (shape == BubbleShape.RECT || hasSysWords || !hasBubble)) {
            return SpeechStyle.SYSTEM
        }

        // 2. Крик / сильный всплеск эмоций
        val bigFont = medianLetterH > 0 && letterH >= (medianLetterH * 1.35f)
        val hugeFont = medianLetterH > 0 && letterH >= (medianLetterH * 1.75f)
        val strongExcl = "!!" in trimmed || "?!" in trimmed || "!?" in trimmed
        val hasExcl = '!' in trimmed
        if (shape == BubbleShape.SPIKY) return SpeechStyle.SHOUT
        if (tint == BubbleTint.RED && (hasExcl || allCaps)) return SpeechStyle.SHOUT
        if (bigFont && (hasExcl || '?' in trimmed)) return SpeechStyle.SHOUT
        if (hugeFont && (hasBubble || allCaps)) return SpeechStyle.SHOUT
        if (strongExcl) return SpeechStyle.SHOUT

        // 3. Рассказчик (прямоугольная рамка, тёплая плашка или длинный повествовательный текст без пузыря)
        val words = trimmed.split(Regex("\\s+")).count { it.any { c -> c.isLetter() } }
        if (shape == BubbleShape.RECT) return SpeechStyle.NARRATOR
        if (tint == BubbleTint.WARM && hasBubble) return SpeechStyle.NARRATOR
        if (!hasBubble && tint != BubbleTint.DARK && words >= 5 && !hasExcl && '?' !in trimmed) {
            return SpeechStyle.NARRATOR
        }

        // 4. Мысли / внутренний монолог / флешбэк
        val hasEllipsis = "..." in trimmed || '…' in trimmed
        if (tint == BubbleTint.DARK) return SpeechStyle.THOUGHT
        if (!hasBubble && (hasEllipsis || (trimmed.startsWith('(') && trimmed.endsWith(')')))) {
            return SpeechStyle.THOUGHT
        }

        // 5. Шёпот / неуверенная тихая реплика
        val smallFont = medianLetterH > 0 && letterH > 0 && letterH <= (medianLetterH * 0.78f)
        if (smallFont && hasBubble && !hasExcl) return SpeechStyle.WHISPER
        if (hasEllipsis && !hasExcl && trimmed.length <= 36 &&
            (trimmed.startsWith("...") || trimmed.startsWith("…"))
        ) {
            return SpeechStyle.WHISPER
        }

        return SpeechStyle.NORMAL
    }
}
