package com.manhwavoice.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.cos
import kotlin.math.sin

class VoiceImprovementsTest {

    private fun loadRealYoDict(): YoDict {
        val candidates = listOf(
            File("src/main/assets/ru_yo.txt.gz"),
            File("app/src/main/assets/ru_yo.txt.gz")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("ru_yo.txt.gz not found from ${File(".").absolutePath}")
        return GZIPInputStream(file.inputStream()).bufferedReader().useLines { YoDict.fromSortedLines(it) }
    }

    @Test
    fun yoDictRealAssetRestoresSafeWordsAndRespectsHomographs() {
        val yo = loadRealYoDict()
        assertTrue("Expected >100k yo words, got ${yo.size}", yo.size > 100_000)

        // Однозначные слова + сохранение регистра
        assertEquals("Ещё не поздно! Она пошла вперёд, а он пришёл и её нашёл.",
            yo.restore("Еще не поздно! Она пошла вперед, а он пришел и ее нашел."))
        assertEquals("Он умрёт и будет сражён чёрным мечом в тёмном лесу, серьёзно!",
            yo.restore("Он умрет и будет сражен черным мечом в темном лесу, серьезно!"))
        assertEquals("ЕЩЁ ВПЕРЁД!", yo.restore("ЕЩЕ ВПЕРЕД!"))

        // Имя собственное с заглавной восстанавливается, строчная форма — нет
        assertEquals("Артём пошёл домой.", yo.restore("Артем пошел домой."))

        // Омографы не должны ломаться
        assertEquals("Все вышли на небо и села за стол, а вокруг темным-темно.",
            yo.restore("Все вышли на небо и села за стол, а вокруг темным-темно."))

        // Устойчивые контекстные выражения
        assertEquals("Всё-таки всё равно, о чём ты говоришь — чёрт возьми, это всё!",
            yo.restore("Все-таки все равно, о чем ты говоришь — черт возьми, это все!"))
        assertEquals("Во всём этом он ни при чём.", yo.restore("Во всем этом он ни при чем."))
    }

    @Test
    fun speechTextNormalizesComicSpeechAndRpgTerms() {
        val yo = loadRealYoDict()
        val rules = SpeechText.parseDictionary(
            """
            # Имена манхвы
            Сон Джин-Ву = Сон Джинву
            мурим -> мури́м
            """.trimIndent()
        )
        assertEquals(2, rules.size)

        // Системные скобки снимаются (иначе Fish Audio съест их как тег!)
        assertEquals(
            "Уровень повышен! Получен навык.",
            SpeechText.prepareForTts("[Уровень повышен!] Получен навык", SpeechStyle.SYSTEM, forFish = true, yo = yo)
        )

        // RPG-термины
        assertEquals(
            "уровень 15 эс ранг: хэ-пэ 100 из 100, плюс 50% эм-пэ.",
            SpeechText.prepareForTts("Lv.15 S-ранг: HP 100/100, +50% MP", SpeechStyle.SYSTEM, forFish = false, yo = yo)
        )

        // Заикания + тег [nervous] для Fish
        assertEquals(
            "Что?! Ты серьёзно?",
            SpeechText.prepareForTts("Ч-что?! Т-ты серьезно?", SpeechStyle.NORMAL, forFish = false, yo = yo)
        )
        assertEquals(
            "[nervous] Что?! Ты серьёзно?",
            SpeechText.prepareForTts("Ч-что?! Т-ты серьезно?", SpeechStyle.NORMAL, forFish = true, yo = yo)
        )
        assertEquals(
            "По... подожди!",
            SpeechText.prepareForTts("По-подожди!", SpeechStyle.NORMAL, forFish = false, yo = yo)
        )

        // Растяжки и междометия
        assertEquals(
            "Неет! Стой!",
            SpeechText.prepareForTts("Неееееет! Стойййй!", SpeechStyle.NORMAL, forFish = false, yo = yo)
        )
        assertEquals(
            "[shouting] Нееет! Стой!",
            SpeechText.prepareForTts("Неееееет! Стойййй!", SpeechStyle.SHOUT, forFish = true, yo = yo)
        )
        assertEquals(
            "тс... пфф, угу, ха-ха-ха!",
            SpeechText.prepareForTts("Тц... пфффф, мгм, хахахаха!", SpeechStyle.NORMAL, forFish = false, yo = yo)
        )

        // Пользовательский словарь произношений
        assertEquals(
            "Сон Джинву покорил мури́м.",
            SpeechText.prepareForTts("Сон Джин-Ву покорил мурим", SpeechStyle.NORMAL, forFish = false, yo = yo, userRules = rules)
        )

        // Сверхкороткие реплики без тегов в Fish Audio (чтобы не проглатывались)
        assertEquals(
            "Да.",
            SpeechText.prepareForTts("Да", SpeechStyle.NORMAL, forFish = true, yo = yo)
        )
    }

    @Test
    fun speechTextMergesSplitBubblesAndComputesPauses() {
        val b1 = Phrase("Я не могу поверить,", Box(100, 100, 300, 180), style = SpeechStyle.NORMAL, letterH = 20)
        val b2 = Phrase("что он выжил!", Box(120, 200, 320, 270), style = SpeechStyle.SHOUT, letterH = 20)
        assertTrue(SpeechText.canMerge(b1, b2, screenH = 1920))
        val merged = SpeechText.mergePhrases(b1, b2)
        assertEquals("Я не могу поверить, что он выжил!", merged.text)
        assertEquals(SpeechStyle.SHOUT, merged.style)

        // Два законченных предложения не склеиваются
        val c1 = Phrase("Привет!", Box(100, 100, 250, 170), style = SpeechStyle.NORMAL, letterH = 20)
        val c2 = Phrase("Как дела?", Box(120, 200, 270, 270), style = SpeechStyle.NORMAL, letterH = 20)
        assertFalse(SpeechText.canMerge(c1, c2, screenH = 1920))

        // Рассказчик и диалог не склеиваются
        val n1 = Phrase("В тот вечер", Box(100, 100, 300, 170), style = SpeechStyle.NARRATOR, letterH = 20)
        val d2 = Phrase("он вошёл в зал.", Box(100, 190, 300, 260), style = SpeechStyle.NORMAL, letterH = 20)
        assertFalse(SpeechText.canMerge(n1, d2, screenH = 1920))

        // Паузы: обычная, переход кадра, смена роли
        assertEquals(220L, SpeechText.pauseBetweenMs(c1, c2, screenH = 1920, baseMs = 220L))
        val far = Phrase("Новый кадр.", Box(100, 600, 300, 670), style = SpeechStyle.NORMAL)
        assertTrue(SpeechText.pauseBetweenMs(c1, far, screenH = 1920, baseMs = 220L) > 350L)
        assertEquals(340L, SpeechText.pauseBetweenMs(n1, d2, screenH = 1920, baseMs = 220L))
    }

    @Test
    fun bubbleShapeAndStyleClassification() {
        // 1) Прямоугольник (одиночный и две соприкасающиеся рамки рассказчика «ступенькой»)
        val bh = 40
        val bw = 100
        val rectMin = IntArray(bh) { 10 }
        val rectMax = IntArray(bh) { 109 }
        assertEquals(BubbleShape.RECT, BubbleFinder.classifyShape(bw, bh, 0.96, rectMin, rectMax))

        val steppedMin = IntArray(bh) { r -> if (r < 22) 10 else 35 }
        val steppedMax = IntArray(bh) { r -> if (r < 18) 75 else 109 }
        assertEquals(BubbleShape.RECT, BubbleFinder.classifyShape(bw, bh, 0.72, steppedMin, steppedMax))

        // 2) Гладкий овал
        val ovalMin = IntArray(bh) { r ->
            val t = (r - bh / 2.0) / (bh / 2.0)
            val half = (bw / 2.0 * kotlin.math.sqrt((1.0 - t * t).coerceAtLeast(0.0))).toInt()
            60 - half
        }
        val ovalMax = IntArray(bh) { r ->
            val t = (r - bh / 2.0) / (bh / 2.0)
            val half = (bw / 2.0 * kotlin.math.sqrt((1.0 - t * t).coerceAtLeast(0.0))).toInt()
            60 + half
        }
        assertEquals(BubbleShape.OVAL, BubbleFinder.classifyShape(bw, bh, 0.78, ovalMin, ovalMax))

        // 3) Зубчатый пузырь крика
        val spikyMin = IntArray(bh) { r -> 20 + (if (r % 4 < 2) 0 else 12) }
        val spikyMax = IntArray(bh) { r -> 100 - (if (r % 4 < 2) 0 else 12) }
        assertEquals(BubbleShape.SPIKY, BubbleFinder.classifyShape(bw, bh, 0.62, spikyMin, spikyMax))

        // 4) Определение оттенка (синее окно Системы, красный крик, белый овал на тёплом фоне НЕ должен стать WARM)
        val w = 100; val h = 100
        val blueImg = IntArray(w * h) { 0xFF1E50B8.toInt() }
        assertEquals(BubbleTint.BLUE, StyleDetector.detectTint(blueImg, w, h, Box(10, 10, 90, 90), inverse = true, bubble = null))

        val redImg = IntArray(w * h) { 0xFFD82828.toInt() }
        assertEquals(BubbleTint.RED, StyleDetector.detectTint(redImg, w, h, Box(10, 10, 90, 90), inverse = false, bubble = null))

        val warmBgWhiteOval = IntArray(w * h) { 0xFFF2D69B.toInt() }
        val rMin = IntArray(80) { 50 }; val rMax = IntArray(80) { 50 }
        val cMin = IntArray(80) { 50 }; val cMax = IntArray(80) { 50 }
        for (y in 10 until 90) for (x in 10 until 90) {
            val dx = (x - 50) / 38.0; val dy = (y - 50) / 38.0
            if (dx * dx + dy * dy <= 1.0) {
                warmBgWhiteOval[y * w + x] = 0xFFFFFFFF.toInt()
                val ry = y - 10; val cx = x - 10
                if (x < rMin[ry]) rMin[ry] = x; if (x > rMax[ry]) rMax[ry] = x
                if (y < cMin[cx]) cMin[cx] = y; if (y > cMax[cx]) cMax[cx] = y
            }
        }
        val whiteOval = Bubble(Box(10, 10, 90, 90), 1, 10, 10, rMin, rMax, cMin, cMax, BubbleShape.OVAL)
        assertEquals(BubbleTint.NEUTRAL, StyleDetector.detectTint(warmBgWhiteOval, w, h, whiteOval.box, inverse = false, bubble = whiteOval))

        // 5) Классификация стилей речи
        // Обычный капс в манхве без крика — остаётся NORMAL!
        assertEquals(
            SpeechStyle.NORMAL,
            StyleDetector.classify("Я пойду туда завтра.", allCaps = true, hasBubble = true, shape = BubbleShape.OVAL, tint = BubbleTint.NEUTRAL, letterH = 20, medianLetterH = 20)
        )
        // Крупный заголовок без восклицания вне пузыря — НЕ должен ложно считаться криком
        assertEquals(
            SpeechStyle.NORMAL,
            StyleDetector.classify("Глава пятая", allCaps = false, hasBubble = false, shape = null, tint = BubbleTint.NEUTRAL, letterH = 30, medianLetterH = 20)
        )
        // Крупный шрифт + восклицание → SHOUT
        assertEquals(
            SpeechStyle.SHOUT,
            StyleDetector.classify("Стой!", allCaps = true, hasBubble = true, shape = BubbleShape.OVAL, tint = BubbleTint.NEUTRAL, letterH = 30, medianLetterH = 20)
        )
        // Мелкий шрифт → WHISPER
        assertEquals(
            SpeechStyle.WHISPER,
            StyleDetector.classify("Прости...", allCaps = false, hasBubble = true, shape = BubbleShape.OVAL, tint = BubbleTint.NEUTRAL, letterH = 14, medianLetterH = 20)
        )
        // Прямоугольная рамка → NARRATOR
        assertEquals(
            SpeechStyle.NARRATOR,
            StyleDetector.classify("Прошло три года.", allCaps = false, hasBubble = true, shape = BubbleShape.RECT, tint = BubbleTint.NEUTRAL, letterH = 20, medianLetterH = 20)
        )
        // Тёмный фон → THOUGHT
        assertEquals(
            SpeechStyle.THOUGHT,
            StyleDetector.classify("Неужели это конец?", allCaps = false, hasBubble = false, shape = null, tint = BubbleTint.DARK, letterH = 20, medianLetterH = 20)
        )
        // Синее системное окно → SYSTEM
        assertEquals(
            SpeechStyle.SYSTEM,
            StyleDetector.classify("Уровень повышен!", allCaps = false, hasBubble = false, shape = null, tint = BubbleTint.BLUE, letterH = 20, medianLetterH = 20)
        )
    }

    @Test
    fun textLayoutKeepsRpgTokensAndCapsFlag() {
        assertTrue(TextLayout.isRpgToken("HP"))
        assertTrue(TextLayout.isRpgToken("Lv.15"))
        assertTrue(TextLayout.isRpgToken("S-ранг"))
        assertFalse(TextLayout.isRpgToken("xyz123"))

        val words = listOf(
            OcrWord("УРОВЕНЬ", Box(10, 10, 120, 34), 90f),
            OcrWord("HP", Box(130, 10, 165, 34), 88f),
            OcrWord("ПОВЫШЕН!", Box(175, 10, 310, 34), 92f)
        )
        val checked = TextLayout.blockPhraseChecked(words, Box(0, 0, 320, 50))
        val ph = checked.phrase
        assertNotNull(ph)
        assertTrue(ph!!.allCaps)
        assertTrue("Expected HP preserved in '${ph.text}'", ph.text.contains("HP", ignoreCase = true))
    }

    @Test
    fun fishSpeedSplittingCapsApiSpeedAndOmitsProsodyOnFreeModels() {
        // Платные модели: до 1.25× в API, остальное на клиенте
        assertEquals(1.0f to 1.0f, FishTts.splitSpeed(1.0f, isFreeModel = false))
        assertEquals(1.25f to 1.0f, FishTts.splitSpeed(1.25f, isFreeModel = false))
        val (api, client) = FishTts.splitSpeed(1.5f, isFreeModel = false)
        assertEquals(1.25f, api, 0.001f)
        assertEquals(1.2f, client, 0.001f)
        val (api2, client2) = FishTts.splitSpeed(2.0f, isFreeModel = false)
        assertEquals(1.25f, api2, 0.001f)
        assertEquals(1.6f, client2, 0.001f)

        // Бесплатные модели (s3-pro-free / s2.1-pro-free): всегда 1.0× в API, полная скорость плеером
        assertTrue(FishTts.isFreeModel(FishTts.MODEL_S3_FREE))
        assertTrue(FishTts.isFreeModel(FishTts.MODEL_FREE))
        assertFalse(FishTts.isFreeModel(FishTts.MODEL_S3_PAID))
        assertFalse(FishTts.isFreeModel(FishTts.MODEL_DRAMA))
        assertEquals(1.0f to 1.5f, FishTts.splitSpeed(1.5f, isFreeModel = true))
        assertEquals(1.0f to 0.8f, FishTts.splitSpeed(0.8f, isFreeModel = true))
    }
}
