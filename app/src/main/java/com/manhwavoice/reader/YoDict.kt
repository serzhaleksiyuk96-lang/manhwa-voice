package com.manhwavoice.reader

/**
 * Компактный офлайн-ёфикатор (на базе безопасного словаря eyo-kernel, лицензия MIT —
 * только однозначные слова без омографов вроде «все/всё» или «небо/нёбо»).
 *
 * Хранится одной строкой с двоичным поиском по е-ключу (≈2.5 МБ в памяти, ~330 КБ в APK).
 * Дополнительно обрабатывает самые частые устойчивые выражения («всё-таки», «всё равно»,
 * «о чём», «чёрт возьми» и т.п.). Чистый Kotlin без Android.
 */
class YoDict private constructor(
    private val chars: CharArray,
    private val offsets: IntArray,
    private val capOnly: BooleanArray
) {
    val size get() = capOnly.size

    /** Возвращает слово с восстановленной «ё» (в исходном регистре) или исходное слово. */
    fun restoreWord(word: String): String {
        if (word.length < 2) return word
        if ('е' !in word && 'Е' !in word) return word
        val direct = lookup(word)
        if (direct != null) return matchCase(word, direct)
        // Составные через дефис: проверяем части по отдельности («по-чёрному» и т.п.)
        if ('-' in word) {
            val parts = word.split('-')
            var changed = false
            val rebuilt = parts.joinToString("-") { p ->
                val r = lookup(p)
                if (r != null) { changed = true; matchCase(p, r) } else p
            }
            if (changed) return rebuilt
        }
        return word
    }

    /** Восстанавливает букву «ё» во всей фразе (устойчивые выражения + однозначный словарь). */
    fun restore(text: String): String {
        if ('е' !in text && 'Е' !in text) return text
        var s = applyPhrases(text)
        s = WORD_RE.replace(s) { m -> restoreWord(m.value) }
        return s
    }

    private fun lookup(word: String): String? {
        val startsUpper = word[0].isUpperCase()
        val key = word.lowercase().replace('ё', 'е')
        var lo = 0
        var hi = capOnly.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = compareKeyAt(mid, key)
            when {
                c < 0 -> lo = mid + 1
                c > 0 -> hi = mid - 1
                else -> {
                    if (capOnly[mid] && !startsUpper) return null
                    val start = offsets[mid]
                    val len = offsets[mid + 1] - start
                    return String(chars, start, len)
                }
            }
        }
        return null
    }

    private fun compareKeyAt(i: Int, key: String): Int {
        val start = offsets[i]
        val len = offsets[i + 1] - start
        val n = minOf(len, key.length)
        for (j in 0 until n) {
            val ch = chars[start + j]
            val c = if (ch == 'ё') 'е' else ch
            val d = c - key[j]
            if (d != 0) return d
        }
        return len - key.length
    }

    private fun matchCase(src: String, yoLower: String): String {
        if (src.length != yoLower.length) return yoLower
        val sb = StringBuilder(src.length)
        for (i in src.indices) {
            val yc = yoLower[i]
            val sc = src[i]
            sb.append(if (sc.isUpperCase()) yc.uppercaseChar() else yc)
        }
        return sb.toString()
    }

    companion object {
        private val WORD_RE = Regex("[А-Яа-яЁё]+(?:-[А-Яа-яЁё]+)*")

        // Безопасные устойчивые выражения, где «ё» однозначна по контексту
        private val PHRASE_RULES: List<Pair<Regex, String>> = listOf(
            Regex("(?iu)(?<![а-яё])все-таки(?![а-яё])") to "всё-таки",
            Regex("(?iu)(?<![а-яё])все\\s+равно(?![а-яё])") to "всё равно",
            Regex("(?iu)(?<![а-яё])все\\s+ещ[её](?![а-яё])") to "всё ещё",
            Regex("(?iu)(?<![а-яё])все\\s+время(?![а-яё])") to "всё время",
            Regex("(?iu)(?<![а-яё])все\\s+хорошо(?![а-яё])") to "всё хорошо",
            Regex("(?iu)(?<![а-яё])все\\s+в\\s+порядке(?![а-яё])") to "всё в порядке",
            Regex("(?iu)(?<![а-яё])все\\s+кончено(?![а-яё])") to "всё кончено",
            Regex("(?iu)(?<![а-яё])все\\s+же(?![а-яё])") to "всё же",
            Regex("(?iu)(?<![а-яё])все\\s+верно(?![а-яё])") to "всё верно",
            Regex("(?iu)(?<![а-яё])все\\s+понятно(?![а-яё])") to "всё понятно",
            Regex("(?iu)(?<![а-яё])это\\s+все(?![а-яё])") to "это всё",
            Regex("(?iu)(?<![а-яё])вот\\s+и\\s+все(?![а-яё])") to "вот и всё",
            Regex("(?iu)(?<![а-яё])во\\s+всем(?![а-яё])") to "во всём",
            Regex("(?iu)(?<![а-яё])обо\\s+всем(?![а-яё])") to "обо всём",
            Regex("(?iu)(?<![а-яё])ни\\s+при\\s+чем(?![а-яё])") to "ни при чём",
            Regex("(?iu)(?<![а-яё])при\\s+чем(?![а-яё])") to "при чём",
            Regex("(?iu)(?<![а-яё])о\\s+чем(?![а-яё])") to "о чём",
            Regex("(?iu)(?<![а-яё])черт\\s+возьми(?![а-яё])") to "чёрт возьми",
            Regex("(?iu)(?<![а-яё])черт\\s+побери(?![а-яё])") to "чёрт побери",
            Regex("(?iu)(?<![а-яё])черт\\s+подери(?![а-яё])") to "чёрт подери",
            Regex("(?iu)(?<![а-яё])к\\s+черту(?![а-яё])") to "к чёрту",
            Regex("(?iu)(?<![а-яё])какого\\s+черта(?![а-яё])") to "какого чёрта",
            Regex("(?iu)(?<![а-яё])темным(?!-темно)(?![а-яё])") to "тёмным",
            Regex("(?iu)(?<![а-яё])черным(?!-черно)(?![а-яё])") to "чёрным"
        )

        private fun applyPhrases(text: String): String {
            var s = text
            for ((re, repl) in PHRASE_RULES) {
                s = re.replace(s) { m -> matchPhraseCase(m.value, repl) }
            }
            return s
        }

        private fun matchPhraseCase(src: String, repl: String): String {
            val letters = src.filter { it.isLetter() }
            return when {
                letters.isNotEmpty() && letters.all { it.isUpperCase() } -> repl.uppercase()
                src.firstOrNull()?.isUpperCase() == true -> repl.replaceFirstChar { it.uppercaseChar() }
                else -> repl
            }
        }

        /** Загружает словарь из отсортированного по е-ключу списка строк (ru_yo.txt.gz). */
        fun fromSortedLines(lines: Sequence<String>): YoDict {
            val sb = StringBuilder(1_200_000)
            var offs = IntArray(1 shl 15)
            var caps = BooleanArray(1 shl 15)
            var n = 0
            for (raw in lines) {
                val w = raw.trim()
                if (w.isEmpty()) continue
                if (n + 1 >= offs.size) {
                    offs = offs.copyOf(offs.size * 2)
                    caps = caps.copyOf(caps.size * 2)
                }
                offs[n] = sb.length
                caps[n] = w[0].isUpperCase()
                sb.append(w.lowercase())
                n++
            }
            offs[n] = sb.length
            val chars = CharArray(sb.length)
            sb.getChars(0, sb.length, chars, 0)
            return YoDict(chars, offs.copyOf(n + 1), caps.copyOf(n))
        }

        /** Для тестов: принимает произвольный список слов и сам сортирует его по е-ключу. */
        fun fromWords(words: Iterable<String>): YoDict {
            val sorted = words.map { it.trim() }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase().replace('ё', 'е') }
                .sortedBy { it.lowercase().replace('ё', 'е') }
            return fromSortedLines(sorted.asSequence())
        }
    }
}
