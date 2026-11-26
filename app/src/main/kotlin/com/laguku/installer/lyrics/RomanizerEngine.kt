package com.laguku.installer.lyrics

/**
 * Pure-Kotlin Unicode script detector and lightweight transliteration engine
 * supporting Hangul (Revised Romanization), Hiragana/Katakana (Hepburn),
 * Cyrillic, Arabic, and common CJK Hanzi/Kanji.
 */
object RomanizerEngine {

    enum class ScriptType {
        LATIN,
        HANGUL,
        JAPANESE,
        CJK,
        CYRILLIC,
        ARABIC
    }

    private val HANGUL_INITIALS = arrayOf(
        "g", "kk", "n", "d", "tt", "r", "m", "b", "pp",
        "s", "ss", "", "j", "jj", "ch", "k", "t", "p", "h"
    )
    private val HANGUL_MEDIALS = arrayOf(
        "a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o",
        "wa", "wae", "oe", "yo", "u", "wo", "we", "wi", "yu",
        "eu", "ui", "i"
    )
    private val HANGUL_FINALS = arrayOf(
        "", "k", "k", "k", "n", "n", "n", "t", "l", "l", "l",
        "l", "l", "l", "l", "l", "m", "p", "p", "t", "t", "ng",
        "t", "t", "k", "t", "p", "t"
    )

    private val KANA_DIGRAPHS = mapOf(
        "きゃ" to "kya", "きゅ" to "kyu", "きょ" to "kyo",
        "ぎゃ" to "gya", "ぎゅ" to "gyu", "ぎょ" to "gyo",
        "しゃ" to "sha", "しゅ" to "shu", "しょ" to "sho",
        "じゃ" to "ja", "じゅ" to "ju", "じょ" to "jo",
        "ちゃ" to "cha", "ちゅ" to "chu", "ちょ" to "cho",
        "にゃ" to "nya", "にゅ" to "nyu", "にょ" to "nyo",
        "ひゃ" to "hya", "ひゅ" to "hyu", "ひょ" to "hyo",
        "びゃ" to "bya", "びゅ" to "byu", "びょ" to "byo",
        "ぴゃ" to "pya", "ぴゅ" to "pyu", "ぴょ" to "pyo",
        "みゃ" to "mya", "みゅ" to "myu", "みょ" to "myo",
        "りゃ" to "rya", "りゅ" to "ryu", "りょ" to "ryo",
        "キャ" to "kya", "キュ" to "kyu", "キョ" to "kyo",
        "ギャ" to "gya", "ギュ" to "gyu", "ギョ" to "gyo",
        "シャ" to "sha", "シュ" to "shu", "ショ" to "sho",
        "ジャ" to "ja", "ジュ" to "ju", "ジョ" to "jo",
        "チャ" to "cha", "チュ" to "chu", "チョ" to "cho",
        "ニャ" to "nya", "ニュ" to "nyu", "ニョ" to "nyo",
        "ヒャ" to "hya", "ヒュ" to "hyu", "ヒョ" to "hyo",
        "ビャ" to "bya", "ビュ" to "byu", "ビョ" to "byo",
        "ピャ" to "pya", "ピュ" to "pyu", "ピョ" to "pyo",
        "ミャ" to "mya", "ミュ" to "myu", "ミョ" to "myo",
        "リャ" to "rya", "リュ" to "ryu", "リョ" to "ryo",
        "ファ" to "fa", "フィ" to "fi", "フェ" to "fe", "フォ" to "fo",
        "ティ" to "ti", "ディ" to "di", "ウィ" to "wi", "ウェ" to "we"
    )

    private val KANA_SINGLE = mapOf(
        'あ' to "a", 'い' to "i", 'う' to "u", 'え' to "e", 'お' to "o",
        'か' to "ka", 'き' to "ki", 'く' to "ku", 'け' to "ke", 'こ' to "ko",
        'が' to "ga", 'ぎ' to "gi", 'ぐ' to "gu", 'げ' to "ge", 'ご' to "go",
        'さ' to "sa", 'し' to "shi", 'す' to "su", 'せ' to "se", 'そ' to "so",
        'ざ' to "za", 'じ' to "ji", 'ず' to "zu", 'ぜ' to "ze", 'ぞ' to "zo",
        'た' to "ta", 'ち' to "chi", 'つ' to "tsu", 'て' to "te", 'と' to "to",
        'だ' to "da", 'ぢ' to "ji", 'づ' to "zu", 'で' to "de", 'ど' to "do",
        'な' to "na", 'に' to "ni", 'ぬ' to "nu", 'ね' to "ne", 'の' to "no",
        'は' to "ha", 'ひ' to "hi", 'ふ' to "fu", 'へ' to "he", 'ほ' to "ho",
        'ば' to "ba", 'び' to "bi", 'ぶ' to "bu", 'べ' to "be", 'ぼ' to "bo",
        'ぱ' to "pa", 'ぴ' to "pi", 'ぷ' to "pu", 'ぺ' to "pe", 'ぽ' to "po",
        'ま' to "ma", 'み' to "mi", 'む' to "mu", 'め' to "me", 'も' to "mo",
        'や' to "ya", 'ゆ' to "yu", 'よ' to "yo",
        'ら' to "ra", 'り' to "ri", 'る' to "ru", 'れ' to "re", 'ろ' to "ro",
        'わ' to "wa", 'を' to "o", 'ん' to "n",
        'ぁ' to "a", 'ぃ' to "i", 'ぅ' to "u", 'ぇ' to "e", 'ぉ' to "o",
        'ア' to "a", 'イ' to "i", 'ウ' to "u", 'エ' to "e", 'オ' to "o",
        'カ' to "ka", 'キ' to "ki", 'ク' to "ku", 'ケ' to "ke", 'コ' to "ko",
        'ガ' to "ga", 'ギ' to "gi", 'グ' to "gu", 'ゲ' to "ge", 'ゴ' to "go",
        'サ' to "sa", 'シ' to "shi", 'ス' to "su", 'セ' to "se", 'ソ' to "so",
        'ザ' to "za", 'ジ' to "ji", 'ズ' to "zu", 'ゼ' to "ze", 'ゾ' to "zo",
        'タ' to "ta", 'チ' to "chi", 'ツ' to "tsu", 'テ' to "te", 'ト' to "to",
        'ダ' to "da", 'ヂ' to "ji", 'ヅ' to "zu", 'デ' to "de", 'ド' to "do",
        'ナ' to "na", 'ニ' to "ni", 'ヌ' to "nu", 'ネ' to "ne", 'ノ' to "no",
        'ハ' to "ha", 'ヒ' to "hi", 'フ' to "fu", 'ヘ' to "he", 'ホ' to "ho",
        'バ' to "ba", 'ビ' to "bi", 'ブ' to "bu", 'ベ' to "be", 'ボ' to "bo",
        'パ' to "pa", 'ピ' to "pi", 'プ' to "pu", 'ペ' to "pe", 'ポ' to "po",
        'マ' to "ma", 'ミ' to "mi", 'ム' to "mu", 'メ' to "me", 'モ' to "mo",
        'ヤ' to "ya", 'ユ' to "yu", 'ヨ' to "yo",
        'ラ' to "ra", 'リ' to "ri", 'ル' to "ru", 'レ' to "re", 'ロ' to "ro",
        'ワ' to "wa", 'ヲ' to "o", 'ン' to "n",
        'ァ' to "a", 'ィ' to "i", 'ゥ' to "u", 'ェ' to "e", 'ォ' to "o"
    )

    private val CYRILLIC_MAP = mapOf(
        'А' to "A", 'Б' to "B", 'В' to "V", 'Г' to "G", 'Д' to "D", 'Е' to "E", 'Ё' to "Yo",
        'Ж' to "Zh", 'З' to "Z", 'И' to "I", 'Й' to "Y", 'К' to "K", 'Л' to "L", 'М' to "M",
        'Н' to "N", 'О' to "O", 'П' to "P", 'Р' to "R", 'С' to "S", 'Т' to "T", 'У' to "U",
        'Ф' to "F", 'Х' to "Kh", 'Ц' to "Ts", 'Ч' to "Ch", 'Ш' to "Sh", 'Щ' to "Shch",
        'Ъ' to "", 'Ы' to "Y", 'Ь' to "", 'Э' to "E", 'Ю' to "Yu", 'Я' to "Ya",
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "yo",
        'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m",
        'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
        'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch",
        'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya"
    )

    private val ARABIC_MAP = mapOf(
        'ا' to "a", 'أ' to "a", 'إ' to "i", 'آ' to "aa", 'ب' to "b", 'ت' to "t", 'ث' to "th",
        'ج' to "j", 'ح' to "h", 'خ' to "kh", 'د' to "d", 'ذ' to "dh", 'ر' to "r", 'ز' to "z",
        'س' to "s", 'ش' to "sh", 'ص' to "s", 'ض' to "d", 'ط' to "t", 'ظ' to "z", 'ع' to "a",
        'غ' to "gh", 'ف' to "f", 'ق' to "q", 'ك' to "k", 'ل' to "l", 'م' to "m", 'ن' to "n",
        'ه' to "h", 'ة' to "a", 'و' to "w", 'ي' to "y", 'ى' to "a", 'ء' to "'",
        '\u064E' to "a", '\u064F' to "u", '\u0650' to "i"
    )

    private val CJK_COMMON_PINYIN = mapOf(
        '你' to "ni", '好' to "hao", '我' to "wo", '爱' to "ai", '的' to "de", '是' to "shi",
        '在' to "zai", '世' to "shi", '界' to "jie", '心' to "xin", '夜' to "ye", '风' to "feng",
        '星' to "xing", '光' to "guang", '梦' to "meng", '泪' to "lei", '笑' to "xiao", '天' to "tian",
        '空' to "kong", '海' to "hai", '花' to "hua", '月' to "yue", '亮' to "liang", '人' to "ren",
        '不' to "bu", '了' to "le", '有' to "you", '着' to "zhe", '他' to "ta", '她' to "ta",
        '这' to "zhe", '那' to "na", '想' to "xiang", '听' to "ting", '说' to "shuo", '走' to "zou",
        '来' to "lai", '去' to "qu", '看' to "kan", '雨' to "yu", '雪' to "xue", '春' to "chun"
    )

    fun detectScript(text: String): ScriptType {
        var hasCjk = false
        for (ch in text) {
            val cp = ch.code
            when {
                cp in 0xAC00..0xD7AF || cp in 0x1100..0x11FF || cp in 0x3130..0x318F -> return ScriptType.HANGUL
                cp in 0x3040..0x309F || cp in 0x30A0..0x30FF || cp in 0x31F0..0x31FF -> return ScriptType.JAPANESE
                cp in 0x0400..0x04FF || cp in 0x0500..0x052F -> return ScriptType.CYRILLIC
                cp in 0x0600..0x06FF || cp in 0x0750..0x077F -> return ScriptType.ARABIC
                cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF -> hasCjk = true
            }
        }
        return if (hasCjk) ScriptType.CJK else ScriptType.LATIN
    }

    private const val ICU_TRANSLITERATION_ID = "Any-Latin; NFD; [:Nonspacing Mark:] Remove; NFC"

    /**
     * Transliterates [text] when it contains non-Latin script, or returns `null` for Latin text.
     * Uses Android native `android.icu.text.Transliterator` on API 29+ with pure-Kotlin fallback on JVM.
     */
    fun romanizeIfNonLatin(text: String): String? {
        if (!ThreeLayerLyricFormatter.containsNonLatinScript(text)) return null

        transliterateViaAndroidIcu(text)?.let { return it }

        val sb = StringBuilder(text.length * 2)
        var i = 0
        var doubleNextConsonant = false

        while (i < text.length) {
            val ch = text[i]
            val cp = ch.code

            // Sokuon (small tsu) doubles the initial consonant of the following kana.
            if (ch == 'っ' || ch == 'ッ') {
                doubleNextConsonant = true
                i++
                continue
            }

            if (ch == 'ー') {
                if (sb.isNotEmpty() && sb.last() in charArrayOf('a', 'e', 'i', 'o', 'u')) {
                    sb.append(sb.last())
                }
                i++
                continue
            }

            // Two-character kana digraph check
            if (i + 1 < text.length) {
                val pair = text.substring(i, i + 2)
                val digraph = KANA_DIGRAPHS[pair]
                if (digraph != null) {
                    appendMaybeDoubled(sb, digraph, doubleNextConsonant)
                    doubleNextConsonant = false
                    i += 2
                    continue
                }
            }

            val kana = KANA_SINGLE[ch]
            if (kana != null) {
                appendMaybeDoubled(sb, kana, doubleNextConsonant)
                doubleNextConsonant = false
                i++
                continue
            }
            doubleNextConsonant = false

            when {
                cp in 0xAC00..0xD7A3 -> {
                    val syllableIndex = cp - 0xAC00
                    val initialIdx = syllableIndex / (21 * 28)
                    val medialIdx = (syllableIndex % (21 * 28)) / 28
                    val finalIdx = syllableIndex % 28
                    sb.append(HANGUL_INITIALS[initialIdx])
                    sb.append(HANGUL_MEDIALS[medialIdx])
                    sb.append(HANGUL_FINALS[finalIdx])
                }
                CYRILLIC_MAP.containsKey(ch) -> sb.append(CYRILLIC_MAP[ch])
                ARABIC_MAP.containsKey(ch) -> sb.append(ARABIC_MAP[ch])
                CJK_COMMON_PINYIN.containsKey(ch) -> {
                    if (sb.isNotEmpty() && sb.last().isLetter()) sb.append(' ')
                    sb.append(CJK_COMMON_PINYIN[ch])
                }
                else -> sb.append(ch)
            }
            i++
        }

        val normalized = sb.toString().replace(Regex("""\s+"""), " ").trim()
        return normalized.takeIf { it.isNotEmpty() }
    }

    internal fun transliterateViaAndroidIcu(text: String): String? {
        return try {
            val transliterator = android.icu.text.Transliterator.getInstance(ICU_TRANSLITERATION_ID)
                ?: return null
            val raw = transliterator.transliterate(text) ?: return null
            val normalized = raw.replace(Regex("""\s+"""), " ").trim()
            if (normalized.isEmpty() || ThreeLayerLyricFormatter.containsNonLatinScript(normalized)) {
                null
            } else {
                normalized
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun appendMaybeDoubled(sb: StringBuilder, romanized: String, doubleConsonant: Boolean) {
        if (doubleConsonant && romanized.isNotEmpty()) {
            val first = romanized[0]
            if (first !in charArrayOf('a', 'e', 'i', 'o', 'u')) {
                sb.append(if (romanized.startsWith("ch")) 't' else first)
            }
        }
        sb.append(romanized)
    }
}
