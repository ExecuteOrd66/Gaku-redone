package app.gaku.ocr

/**
 * Visually confusable characters (from Kaku's OcrCorrection, extended with common kanji/kana confusions).
 * These are offered as extra correction candidates, marked as LOOKALIKE (not model-scored).
 */
object Lookalikes {
    private val groups: List<List<String>> = listOf(
        listOf("あ", "ぁ", "お", "ぉ"), listOf("い", "ぃ", "り"), listOf("う", "ぅ", "ら"), listOf("え", "ぇ"),
        listOf("か", "が", "カ", "ガ", "ヵ", "力"), listOf("き", "ぎ", "さ", "ざ"), listOf("く", "ぐ", "〈", "<"),
        listOf("け", "げ"), listOf("こ", "ご", "二", "ニ"), listOf("し", "じ", "レ"), listOf("す", "ず"),
        listOf("せ", "ぜ", "ゼ", "セ"), listOf("そ", "ぞ", "ソ"), listOf("た", "だ"), listOf("ち", "ぢ", "5"),
        listOf("つ", "づ", "っ", "ッ", "ツ", "シ"), listOf("て", "で", "テ"), listOf("と", "ど", "ト", "ド", "卜"),
        listOf("ぬ", "め", "ね", "れ", "わ"), listOf("は", "ば", "ぱ", "ほ", "ぼ", "ぽ"), listOf("ひ", "び", "ぴ"),
        listOf("ふ", "ぶ", "ぷ"), listOf("へ", "べ", "ぺ", "ヘ", "ベ", "ペ"), listOf("ま", "も"),
        listOf("や", "ゃ", "ヤ", "ャ"), listOf("ゆ", "ゅ", "ユ", "ュ"), listOf("よ", "ょ", "ヨ", "ョ"),
        listOf("る", "ろ", "ル", "ロ", "口"), listOf("ん", "ン", "ソ", "ジ"), listOf("を", "ヲ"),
        listOf("ア", "ァ", "マ"), listOf("イ", "ィ", "亻"), listOf("ウ", "ゥ", "ワ", "ヮ", "ク"), listOf("エ", "ェ", "工"),
        listOf("オ", "ォ", "才"), listOf("キ", "ギ", "辛"), listOf("ク", "グ", "ケ", "タ", "夕"),
        listOf("コ", "ゴ", "ユ", "口"), listOf("サ", "ザ", "廿"), listOf("ス", "ズ", "又"), listOf("チ", "ヂ", "千"),
        listOf("ナ", "十", "メ"), listOf("ノ", "丿", "ソ"), listOf("ハ", "バ", "パ", "八"), listOf("ヒ", "ビ", "ピ", "匕", "七"),
        listOf("フ", "ブ", "プ", "ラ", "ヲ"), listOf("ホ", "ボ", "ポ", "木"), listOf("ミ", "三"), listOf("ム", "厶"),
        listOf("リ", "り", "川"), listOf("ワ", "ウ", "ク"), listOf("ン", "ソ", "シ", "ツ"),
        listOf("ー", "一", "―", "‐", "－", "-", "丨", "|"), listOf("、", "，", "`", "ヽ"), listOf("。", "o", "○", "〇", "0"),
        listOf("！", "!", "I", "l"), listOf("？", "?"), listOf("…", "...", "・・・"), listOf("・", "·", "."),
        // kanji
        listOf("人", "入", "八"), listOf("土", "士", "工"), listOf("未", "末", "木", "本", "朱"), listOf("日", "曰", "目", "白", "旧"),
        listOf("己", "已", "巳"), listOf("大", "太", "犬", "丈"), listOf("天", "夫", "失", "矢"), listOf("刀", "力", "万", "方"),
        listOf("千", "干", "于", "午", "牛"), listOf("王", "玉", "主"), listOf("右", "石", "古"), listOf("問", "間", "門", "聞"),
        listOf("待", "持", "特", "侍", "時"), listOf("見", "貝", "員"), listOf("体", "休", "本"), listOf("今", "令", "会"),
        listOf("住", "往", "注", "柱"), listOf("使", "便", "更"), listOf("話", "語", "詰"), listOf("読", "続", "説"),
        listOf("借", "惜", "措"), listOf("持", "待", "特"), listOf("貸", "資", "賃"), listOf("問", "向"), listOf("代", "伐", "化"),
        listOf("宇", "字", "守"), listOf("北", "比"), listOf("鳥", "烏", "島"), listOf("候", "侯"), listOf("壁", "璧"),
        listOf("微", "徴", "徽"), listOf("綱", "網", "鋼"), listOf("崇", "祟"), listOf("密", "蜜"), listOf("情", "清", "晴", "精", "請"),
        listOf("専", "博", "傅"), listOf("義", "議", "儀", "犠"), listOf("暑", "署", "著", "箸"), listOf("輪", "論", "倫", "輸"),
        listOf("績", "積", "責", "債"), listOf("険", "検", "験", "剣"), listOf("壊", "懐"), listOf("瞬", "隣"), listOf("戦", "単", "弾"),
        listOf("者", "考", "老"), listOf("田", "由", "甲", "申", "電"), listOf("気", "汽"), listOf("帰", "掃"), listOf("場", "湯", "陽", "傷"),
    )

    private val index: Map<String, List<String>> = HashMap<String, MutableSet<String>>().also { m ->
        for (g in groups) for (c in g) m.getOrPut(c) { LinkedHashSet() }.addAll(g.filter { it != c })
    }.mapValues { it.value.toList() }

    fun of(c: String): List<String> = index[c] ?: emptyList()
}
