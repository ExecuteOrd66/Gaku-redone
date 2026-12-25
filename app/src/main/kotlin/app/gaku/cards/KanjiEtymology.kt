package app.gaku.cards

/**
 * Radical and etymological data for Japanese Kanji:
 * - 214 Classical Kangxi Radicals (部首 Bushū) with readings, meanings, stroke counts, and variants.
 * - 六書 (Rikusho) etymological classification:
 *     - 象形 (Shōkei · Pictograph)
 *     - 指事 (Shiji · Simple Ideograph)
 *     - 会意 (Kaii · Compound Ideograph)
 *     - 形声 (Keisei · Phono-semantic Compound)
 * - Component breakdown and historical origin explanation.
 */
object KanjiEtymology {

    data class Radical(
        val number: Int,
        val glyph: String,
        val variants: List<String> = emptyList(),
        val jaName: String,
        val enMeaning: String,
        val strokes: Int,
    )

    data class Etymology(
        val radical: Radical?,
        val category: String,
        val components: String,
        val explanation: String,
    )

    // Complete Kangxi 214 Radicals table (indexed by number 1..214)
    val RADICALS: Map<Int, Radical> = mapOf(
        1 to Radical(1, "一", listOf("イチ"), "いち", "One", 1),
        2 to Radical(2, "丨", emptyList(), "ぼう", "Vertical line / Rod", 1),
        3 to Radical(3, "丶", emptyList(), "てん", "Dot", 1),
        4 to Radical(4, "丿", emptyList(), "の", "Slash / Bend", 1),
        5 to Radical(5, "乙", listOf("⺄", "乚"), "おつ", "Second / Bent", 1),
        6 to Radical(6, "亅", emptyList(), "はねぼう", "Hook", 1),
        7 to Radical(7, "二", emptyList(), "に", "Two", 2),
        8 to Radical(8, "亠", emptyList(), "なべぶた", "Lid / Top", 2),
        9 to Radical(9, "人", listOf("亻", "𠆢"), "ひと / にんべん", "Person / Human", 2),
        10 to Radical(10, "儿", emptyList(), "ひとあし", "Legs / Human", 2),
        11 to Radical(11, "入", emptyList(), "いる", "Enter", 2),
        12 to Radical(12, "八", listOf("丷"), "はち", "Eight / Divide", 2),
        13 to Radical(13, "冂", emptyList(), "けいがまえ", "Down box / Enclosure", 2),
        14 to Radical(14, "冖", emptyList(), "わかんむり", "Crown / Cover", 2),
        15 to Radical(15, "冫", emptyList(), "にすい", "Ice", 2),
        16 to Radical(16, "几", emptyList(), "きにょう", "Small table / Desk", 2),
        17 to Radical(17, "凵", emptyList(), "かんにょう", "Open box / Container", 2),
        18 to Radical(18, "刀", listOf("刂"), "かたな / りっとう", "Knife / Sword", 2),
        19 to Radical(19, "力", emptyList(), "ちから", "Power / Strength", 2),
        20 to Radical(20, "勹", emptyList(), "つつみがまえ", "Wrap / Package", 2),
        21 to Radical(21, "匕", emptyList(), "さじ", "Spoon", 2),
        22 to Radical(22, "匚", emptyList(), "はこがまえ", "Box", 2),
        23 to Radical(23, "匸", emptyList(), "かくしがまえ", "Hiding enclosure", 2),
        24 to Radical(24, "十", emptyList(), "じゅう", "Ten / Complete", 2),
        25 to Radical(25, "卜", emptyList(), "ぼく", "Divination / Oracle", 2),
        26 to Radical(26, "卩", listOf("⺋"), "ふしづくり", "Seal / Kneeling person", 2),
        27 to Radical(27, "厂", emptyList(), "がんだれ", "Cliff", 2),
        28 to Radical(28, "厶", emptyList(), "む", "Private", 2),
        29 to Radical(29, "又", emptyList(), "また", "Again / Right hand", 2),
        30 to Radical(30, "口", emptyList(), "くち", "Mouth / Opening", 3),
        31 to Radical(31, "囗", emptyList(), "くにがまえ", "Enclosure / Border", 3),
        32 to Radical(32, "土", emptyList(), "つち", "Earth / Soil", 3),
        33 to Radical(33, "士", emptyList(), "さむらい", "Scholar / Samurai", 3),
        34 to Radical(34, "夂", emptyList(), "ふゆがしら", "Go slowly / Winter", 3),
        35 to Radical(35, "夊", emptyList(), "すいにょう", "Winter legs", 3),
        36 to Radical(36, "夕", emptyList(), "ゆうべ", "Evening", 3),
        37 to Radical(37, "大", emptyList(), "だい", "Big / Large", 3),
        38 to Radical(38, "女", emptyList(), "おんな", "Woman / Female", 3),
        39 to Radical(39, "子", emptyList(), "こ", "Child / Son", 3),
        40 to Radical(40, "宀", emptyList(), "うかんむり", "Roof / House", 3),
        41 to Radical(41, "寸", emptyList(), "すん", "Inch / Thumb", 3),
        42 to Radical(42, "小", listOf("⺌", "⺍"), "しょう", "Small", 3),
        43 to Radical(43, "尢", listOf("尣"), "まげあし", "Lame / Crooked leg", 3),
        44 to Radical(44, "尸", emptyList(), "しかばね", "Corpse / Flag", 3),
        45 to Radical(45, "屮", emptyList(), "てつ", "Sprout", 3),
        46 to Radical(46, "山", emptyList(), "やま", "Mountain", 3),
        47 to Radical(47, "巛", listOf("川"), "まがりがわ / かわ", "River / Stream", 3),
        48 to Radical(48, "工", emptyList(), "たくみ", "Work / Construction", 3),
        49 to Radical(49, "己", listOf("已", "巳"), "おのれ", "Oneself", 3),
        50 to Radical(50, "巾", emptyList(), "はば", "Cloth / Turban", 3),
        51 to Radical(51, "干", emptyList(), "かん", "Dry / Shield", 3),
        52 to Radical(52, "幺", emptyList(), "いとがしら", "Short thread", 3),
        53 to Radical(53, "广", emptyList(), "まだれ", "Slanting roof / Lean-to", 3),
        54 to Radical(54, "廴", emptyList(), "えんにょう", "Long stride", 3),
        55 to Radical(55, "廾", emptyList(), "にじゅうあし", "Two hands / Arch", 3),
        56 to Radical(56, "弋", emptyList(), "しきがまえ", "Shoot / Ceremonial arrow", 3),
        57 to Radical(57, "弓", emptyList(), "ゆみ", "Bow", 3),
        58 to Radical(58, "彐", listOf("彑"), "けいがしら", "Snout / Pig head", 3),
        59 to Radical(59, "彡", emptyList(), "さんづくり", "Hair / Pattern", 3),
        60 to Radical(60, "彳", emptyList(), "ぎょうにんべん", "Step / Stride", 3),
        61 to Radical(61, "心", listOf("忄", "⺗"), "こころ / りっしんべん", "Heart / Mind", 4),
        62 to Radical(62, "戈", emptyList(), "ほこ", "Spear / Halberd", 4),
        63 to Radical(63, "戶", listOf("戸", "户"), "と", "Door", 4),
        64 to Radical(64, "手", listOf("扌"), "て / てへん", "Hand", 4),
        65 to Radical(65, "支", emptyList(), "しにょう", "Branch", 4),
        66 to Radical(66, "攴", listOf("攵"), "ぼくにょう / のぶん", "Action / Strike", 4),
        67 to Radical(67, "文", emptyList(), "ぶん", "Literature / Pattern", 4),
        68 to Radical(68, "斗", emptyList(), "ます", "Dipper / Measure", 4),
        69 to Radical(69, "斤", emptyList(), "おの", "Axe", 4),
        70 to Radical(70, "方", emptyList(), "ほう", "Direction / Square", 4),
        71 to Radical(71, "无", listOf("旡"), "なし", "Not / Without", 4),
        72 to Radical(72, "日", emptyList(), "ひ / にち", "Sun / Day", 4),
        73 to Radical(73, "曰", emptyList(), "いわく", "Say / Speak", 4),
        74 to Radical(74, "月", emptyList(), "つき", "Moon / Month", 4),
        75 to Radical(75, "木", emptyList(), "き", "Tree / Wood", 4),
        76 to Radical(76, "欠", emptyList(), "あくび", "Yawn / Lack", 4),
        77 to Radical(77, "止", emptyList(), "とめる", "Stop", 4),
        78 to Radical(78, "歹", listOf("歺"), "がつへん", "Death / Decay", 4),
        79 to Radical(79, "殳", emptyList(), "ほこづくり", "Weapon / Pike", 4),
        80 to Radical(80, "毋", listOf("母"), "なかれ / はは", "Do not / Mother", 4),
        81 to Radical(81, "比", emptyList(), "くらべる", "Compare", 4),
        82 to Radical(82, "毛", emptyList(), "け", "Fur / Hair", 4),
        83 to Radical(83, "氏", emptyList(), "うじ", "Clan", 4),
        84 to Radical(84, "气", emptyList(), "きがまえ", "Steam / Breath", 4),
        85 to Radical(85, "水", listOf("氵", "氺"), "みず / さんずい", "Water", 4),
        86 to Radical(86, "火", listOf("灬"), "ひ / れっか", "Fire", 4),
        87 to Radical(87, "爪", listOf("爫"), "つめ", "Claw / Nail", 4),
        88 to Radical(88, "父", emptyList(), "ちち", "Father", 4),
        89 to Radical(89, "爻", emptyList(), "こう", "Mix / Twine", 4),
        90 to Radical(90, "爿", emptyList(), "しょうへん", "Split wood / Bed", 4),
        91 to Radical(91, "片", emptyList(), "かた", "Slice / Sheet", 4),
        92 to Radical(92, "牙", emptyList(), "きば", "Fang", 4),
        93 to Radical(93, "牛", listOf("牜"), "うし", "Cow / Ox", 4),
        94 to Radical(94, "犬", listOf("犭"), "いぬ / けものへん", "Dog / Beast", 4),
        95 to Radical(95, "玄", emptyList(), "げん", "Dark / Profound", 5),
        96 to Radical(96, "玉", listOf("王"), "たま / おうへん", "Jade / King", 5),
        97 to Radical(97, "瓜", emptyList(), "うり", "Melon", 5),
        98 to Radical(98, "瓦", emptyList(), "かわら", "Tile", 5),
        99 to Radical(99, "甘", emptyList(), "あまい", "Sweet", 5),
        100 to Radical(100, "生", emptyList(), "うまれる", "Life / Birth", 5),
        101 to Radical(101, "用", emptyList(), "もちいる", "Use", 5),
        102 to Radical(102, "田", emptyList(), "た", "Field / Rice paddy", 5),
        103 to Radical(103, "疋", listOf("⺪"), "ひき", "Bolt of cloth / Foot", 5),
        104 to Radical(104, "疒", emptyList(), "やまいだれ", "Sickness", 5),
        105 to Radical(105, "癶", emptyList(), "はつがしら", "Footsteps", 5),
        106 to Radical(106, "白", emptyList(), "しろ", "White", 5),
        107 to Radical(107, "皮", emptyList(), "けがわ", "Skin / Hide", 5),
        108 to Radical(108, "皿", emptyList(), "さら", "Dish / Plate", 5),
        109 to Radical(109, "目", emptyList(), "め", "Eye", 5),
        110 to Radical(110, "矛", emptyList(), "むほ", "Spear", 5),
        111 to Radical(111, "矢", emptyList(), "や", "Arrow", 5),
        112 to Radical(112, "石", emptyList(), "いし", "Stone / Rock", 5),
        113 to Radical(113, "示", listOf("礻"), "しめす / しめすへん", "Altar / Ritual", 5),
        114 to Radical(114, "禸", emptyList(), "じゅう", "Track / Footprint", 5),
        115 to Radical(115, "禾", emptyList(), "のぎへん", "Grain / Two-branch tree", 5),
        116 to Radical(116, "穴", emptyList(), "あなかんむり", "Cave / Hole", 5),
        117 to Radical(117, "立", emptyList(), "たつ", "Stand / Erect", 5),
        118 to Radical(118, "竹", listOf("⺮"), "たけ / たけかんむり", "Bamboo", 6),
        119 to Radical(119, "米", emptyList(), "こめ", "Rice", 6),
        120 to Radical(120, "糸", emptyList(), "いと", "Silk / Thread", 6),
        121 to Radical(121, "缶", emptyList(), "ほとぎ", "Jar / Can", 6),
        122 to Radical(122, "网", listOf("罒", "⺲"), "あみがしら", "Net", 6),
        123 to Radical(123, "羊", listOf("⺶"), "ひつじ", "Sheep", 6),
        124 to Radical(124, "羽", emptyList(), "はね", "Feather / Wing", 6),
        125 to Radical(125, "老", listOf("耂"), "おいかんむり", "Old / Elderly", 6),
        126 to Radical(126, "而", emptyList(), "しかして", "Rake / Beard", 6),
        127 to Radical(127, "耒", emptyList(), "らいすき", "Plow", 6),
        128 to Radical(128, "耳", emptyList(), "みみ", "Ear", 6),
        129 to Radical(129, "聿", listOf("⺻"), "ふでづくり", "Brush / Pen", 6),
        130 to Radical(130, "肉", listOf("⺼"), "にく / にくづき", "Meat / Flesh", 6),
        131 to Radical(131, "臣", emptyList(), "しん", "Minister / Official", 6),
        132 to Radical(132, "自", emptyList(), "みずから", "Self / Nose", 6),
        133 to Radical(133, "至", emptyList(), "いたる", "Arrive / Reach", 6),
        134 to Radical(134, "臼", emptyList(), "うす", "Mortar", 6),
        135 to Radical(135, "舌", emptyList(), "した", "Tongue", 6),
        136 to Radical(136, "舛", emptyList(), "まいあし", "Oppose / Flawed", 6),
        137 to Radical(137, "舟", emptyList(), "ふね", "Boat / Ship", 6),
        138 to Radical(138, "艮", emptyList(), "うしとら", "Stopping / Stiff", 6),
        139 to Radical(139, "色", emptyList(), "いろ", "Color / Lust", 6),
        140 to Radical(140, "艸", listOf("艹"), "くさ / くさかんむり", "Grass / Plant", 6),
        141 to Radical(141, "虍", emptyList(), "とらかんむり", "Tiger stripes", 6),
        142 to Radical(142, "虫", emptyList(), "むし", "Insect / Bug", 6),
        143 to Radical(143, "血", emptyList(), "ち", "Blood", 6),
        144 to Radical(144, "行", emptyList(), "ぎょうがまえ", "Go / Crossroad", 6),
        145 to Radical(145, "衣", listOf("衤"), "ころも / ころもへん", "Clothes / Garment", 6),
        146 to Radical(146, "襾", listOf("西", "覀"), "にし", "Cover / West", 6),
        147 to Radical(147, "見", emptyList(), "みる", "See / Look", 7),
        148 to Radical(148, "角", emptyList(), "つの", "Horn / Angle", 7),
        149 to Radical(149, "言", listOf("訁"), "ことば / ごんべん", "Words / Speech", 7),
        150 to Radical(150, "谷", emptyList(), "たに", "Valley", 7),
        151 to Radical(151, "豆", emptyList(), "まめ", "Bean / Vessel", 7),
        152 to Radical(152, "豕", emptyList(), "いのこ", "Pig / Boar", 7),
        153 to Radical(153, "豸", emptyList(), "むじな", "Badger / Feline", 7),
        154 to Radical(154, "貝", emptyList(), "かい", "Shell / Money", 7),
        155 to Radical(155, "赤", emptyList(), "あか", "Red", 7),
        156 to Radical(156, "走", emptyList(), "そうにょう", "Run", 7),
        157 to Radical(157, "足", listOf("𧾷"), "あし", "Foot / Leg", 7),
        158 to Radical(158, "身", emptyList(), "み", "Body", 7),
        159 to Radical(159, "車", emptyList(), "くるま", "Cart / Vehicle", 7),
        160 to Radical(160, "辛", emptyList(), "からい", "Bitter / Pungent", 7),
        161 to Radical(161, "辰", emptyList(), "しんのたつ", "Dragon / Morning", 7),
        162 to Radical(162, "辵", listOf("辶"), "しんにょう", "Walk / Movement", 7),
        163 to Radical(163, "邑", listOf("阝"), "おおざと", "Town / Village", 7),
        164 to Radical(164, "酉", emptyList(), "ひよみのとり", "Wine jar / Sake", 7),
        165 to Radical(165, "釆", emptyList(), "のごめ", "Distinguish / Sift", 7),
        166 to Radical(166, "里", emptyList(), "さと", "Village / Mile", 7),
        167 to Radical(167, "金", listOf("釒"), "かね / かねへん", "Metal / Gold", 8),
        168 to Radical(168, "長", emptyList(), "ながい", "Long / Leader", 8),
        169 to Radical(169, "門", emptyList(), "もんがまえ", "Gate", 8),
        170 to Radical(170, "阜", listOf("阝"), "こざとへん", "Hill / Mound", 8),
        171 to Radical(171, "隶", emptyList(), "れいづくり", "Slave / Capture", 8),
        172 to Radical(172, "隹", emptyList(), "ふるとり", "Small bird", 8),
        173 to Radical(173, "雨", emptyList(), "あめ", "Rain", 8),
        174 to Radical(174, "靑", listOf("青"), "あお", "Blue / Green", 8),
        175 to Radical(175, "非", emptyList(), "あらず", "Wrong / Not", 8),
        176 to Radical(176, "面", emptyList(), "めん", "Face / Mask", 9),
        177 to Radical(177, "革", emptyList(), "かわ", "Leather / Hide", 9),
        178 to Radical(178, "韋", emptyList(), "なめしがわ", "Tanned leather", 9),
        179 to Radical(179, "韭", emptyList(), "にら", "Leek", 9),
        180 to Radical(180, "音", emptyList(), "おと", "Sound / Tone", 9),
        181 to Radical(181, "頁", emptyList(), "おおがい", "Leaf / Page / Head", 9),
        182 to Radical(182, "風", emptyList(), "かぜ", "Wind", 9),
        183 to Radical(183, "飛", emptyList(), "とぶ", "Fly", 9),
        184 to Radical(184, "食", listOf("飠"), "しょく / しょくへん", "Eat / Food", 9),
        185 to Radical(185, "首", emptyList(), "くび", "Neck / Head", 9),
        186 to Radical(186, "香", emptyList(), "かおり", "Fragrance / Incense", 9),
        187 to Radical(187, "馬", emptyList(), "うま", "Horse", 10),
        188 to Radical(188, "骨", emptyList(), "ほね", "Bone", 10),
        189 to Radical(189, "高", emptyList(), "たかい", "Tall / High", 10),
        190 to Radical(190, "髟", emptyList(), "かみがしら", "Long hair", 10),
        191 to Radical(191, "鬥", emptyList(), "とうがまえ", "Fight / Struggle", 10),
        192 to Radical(192, "鬯", emptyList(), "ちょう", "Sacrificial wine", 10),
        193 to Radical(193, "鬲", emptyList(), "かなえ", "Tripod cauldron", 10),
        194 to Radical(194, "鬼", emptyList(), "おに", "Ghost / Demon", 10),
        195 to Radical(195, "魚", emptyList(), "うお", "Fish", 11),
        196 to Radical(196, "鳥", emptyList(), "とり", "Bird", 11),
        197 to Radical(197, "鹵", emptyList(), "しお", "Salt", 11),
        198 to Radical(198, "鹿", emptyList(), "しか", "Deer", 11),
        199 to Radical(199, "麥", listOf("麦"), "むぎ", "Wheat / Barley", 11),
        200 to Radical(200, "麻", emptyList(), "あさ", "Hemp / Flax", 11),
        201 to Radical(201, "黃", listOf("黄"), "きいろ", "Yellow", 12),
        202 to Radical(202, "黍", emptyList(), "きび", "Millet", 12),
        203 to Radical(203, "黑", listOf("黒"), "くろ", "Black", 12),
        204 to Radical(204, "黹", emptyList(), "ぬいとり", "Embroidery", 12),
        205 to Radical(205, "黽", emptyList(), "べん", "Frog / Toad", 13),
        206 to Radical(206, "鼎", emptyList(), "かなえ", "Sacrificial tripod", 13),
        207 to Radical(207, "鼓", emptyList(), "つづみ", "Drum", 13),
        208 to Radical(208, "鼠", emptyList(), "ねずみ", "Mouse / Rat", 13),
        209 to Radical(209, "鼻", emptyList(), "はな", "Nose", 14),
        210 to Radical(210, "齊", listOf("斉"), "せい", "Alike / Equal", 14),
        211 to Radical(211, "齒", listOf("歯"), "は", "Tooth / Age", 15),
        212 to Radical(212, "龍", listOf("竜"), "りゅう", "Dragon", 16),
        213 to Radical(213, "龜", listOf("亀"), "かめ", "Turtle / Tortoise", 16),
        214 to Radical(214, "龠", emptyList(), "やく", "Flute / Pipe", 17),
    )

    // Radical glyph -> number lookup (including variants)
    private val GLYPH_TO_RADICAL: Map<String, Int> = buildMap {
        for ((num, rad) in RADICALS) {
            put(rad.glyph, num)
            for (v in rad.variants) put(v, num)
        }
    }

    // Direct Kangxi radical lookup for common/Joyo Kanji characters
    private val KANJI_TO_RADICAL: Map<String, Int> = buildMap {
        fun map(rad: Int, chars: String) {
            for (c in chars) put(c.toString(), rad)
        }
        map(85, "海清水洗油湖港泳漢河波涙汁泥浅深消温湯涼治流減渡測活満準浮漁潮激濁滴潤濯渇汗汚池決注江汚汽沿泣沢泰泊法沖津浴洋洞海浸海消淡渓滋溺滅漆演濃濁瀬")
        map(9, "休作信仏仕他付出代令件任伝似位低住体何佳使例供依便係保個借値倒候倣停健側偵偶億儀優償伐伏仲企伐伯伴仰伺伸侵促保侮俘侯便侵侶俄俗俊修俵俸倡傾")
        map(64, "持指打払投折抜抱押担拾挑挟捨探授接推掲握援損操拡拒技批抗拒捕振捜拘拾控措掌拠擬拓排搭摯擦")
        map(149, "話語読訪訳認設許試詩誠詳訴誕課調談論諸講謝識警議計討訓記詐証評詞詣詠詰誘語誌誤説誓読課諮謡謎講謝讃")
        map(75, "本林森校板析枠柱根格桃案桜梅条枝構橋機樹杉杖柄柏柴枯柳栗栄核株植検極棒楚楊業極枢梢標欄枢楼")
        map(140, "花草茶若苦苗苛菜著落葉蒸蔵薬芸芽英荷荘華芳芝荒茎苗芝苗若苛菊菌薪薄薦藍藤薄藻藩")
        map(167, "鉄銀銅針鉱釣銭鋭鏡鑑錯鋼録鈍鉛銘銃銘銭鋳鋸鋼錐錆鐘鎖鍋鏡鑑")
        map(72, "明早旬晴暖暗昨昼景暑暇暮曜昭時映星春昭晒昼時晚暗暖暮暦暴")
        map(61, "愛情感念怒悲患悪想志忘忠忙快怖性悟悔慣憎慎恐悔恒恨恩恭悦悠恵惑惜惧悼惰悶悼愉愁慈態慕慢慧懲懐憂懇")
        map(162, "道込近返追退送通連進週遅運遊達遠遺避辺辻迅述迫逅途這速逐透逢逝進逸遭遮遷選適遼遵")
        map(30, "古右名叶吸呼叫咲味命和員品唱善喜器嘆吉名召叱司吐吟吹呆吠各吉周呼命令呻咲哀哉咽員唱商喝喚喫唯喧啼喉喝喬器喧嘱噂")
        map(38, "好如妙妻姉妹始姓姿婚婦娘嫌奴妃委妊妖妥妙妹姥姪姓姻姫娘娠娠娯婚婆嫌嫁婿嬢")
        map(39, "学孝存季孤孫孟孔子孕字孩孫孰孱")
        map(40, "安宇守宅定官宙宝実客室宮家居宿寂富寒察寝字完宏宗宙宜宛宝客宣害容宴密寄寛寝寮写")
        map(94, "猫犯狂狩独狭猛猟猪状狐狼狽猟猶獄狡猫獲猟")
        map(173, "電雲雪震雷霜霧露零雫雷震霊霍霜霞霧露靄靂")
        map(184, "飲食飯飼館飽餅餌養飢飲飴飾養餌館饗")
        map(120, "紅級約紀納純紙紛素紡索累細結終絵給統絶続経緑緒線編練締縛繁織績糾紋納紛紡索紫緊網綱綿縄繊緯繰")
        map(169, "間開閉関閣閥閲闘閂閉開閏閔閣閥閲閻閾闇闊")
        map(128, "聞聖聴職耿耽聡聯聲聴職聾")
        map(154, "財敗貨責貴買貸費貿賀賃資賞質賛贈貧販貯貴貼購贈贍贖贅")
        map(159, "軌軍転軽載輸輪輝軒軌軟転軸軽載輪輸輻轄")
        map(112, "研破砲硝磁確磯礎砂砥砧破硝硬研碌碑礁")
        map(86, "灯灰炭焼煙照熟熱燃燥灼炉炊炎炒炙炮烈烏烘烹烽無焦然煎煙照煮煌熊熱燃燦燥燭")
        map(32, "地均坊坂城埋域執基堂堅堤堪境増壊壇圧坑地坂坊坎坑坪垣埋域基堀埼堂場塚堤塩塀境増墳墟壇壊")
        map(102, "男町界畑留異畳町界畔留畝畜番異畿疇")
        map(109, "直相看県真眼着眠眺瞬眉盲看眠眺眼睡督瞬瞪瞻")
        map(46, "岩岸峰島崩崖嵐岐岡岩岬岨嶺巌岳峡崎岸崩峯嶋嶼嶽")
        map(53, "庁広床店頭庫庭康庶廃廉庇度座庫庵庸康廉廟廓廃")
        map(44, "居屋屈展属層履尼屁居届屋屍屏展屑属層屡履")
        map(104, "病痛疲疾症療痕痴癖疾病痛痘痣痕痘癒療癖痴癌")
        map(118, "笑第筆等筋筒答策節箇箸箱簡簿竿笈笏符笨第等筏筒答筋策箋箱箴節範篤篠築簿")
        map(115, "秋科私秒秘移税程稚種稲稼稿穀穂穫利禿私秒租科秤移稀程税稠稔稗種稲稼稽稿穀穂穫")
        map(19, "加助効勇勉動勘勤勝勢効勁勇勉動勒勅勝勢勤勲")
        map(18, "切刈刑列初利判別刺刷到着制刻削前割創列判削剖剛剣剤剪割副創")
        map(170, "防降限陛院陣除陸陰陵陶陽階随険障隠阪阮防限陣陛陸陪陶隙障隣")
        map(163, "郡都郵郷部郭邦邸郊郎郡部都郷郵郭")
        map(142, "蚊蚕蛇蛍蛮融蜂蜜蝶虹蚊蚤蚕蛇蛉蛍蛋蛤蚊蛭蛹蛾蜀蜂蜜蝶蝸蝦蝕螂螺蟹蟻蟾蠅")
        map(145, "初被袖補装裸製複褐褒襟裕被裂装裏裾複褐褓襟")
        map(113, "礼社祈祉祖祝神票祭視禁福禅祈祉祖祝神票祭禎福禅禦")
        map(116, "空突窓窒窮窃窟穿窄窪窓窒窟窮竈")
        map(156, "起越超趣赴走赴起趁超越趙趣趨")
        map(157, "路跳踏躍距跡踊趾跳跡跨践跌跪路踊踏蹤蹟躊躍")
        map(195, "鮮鯉鯖鯛鯨鮎鮮鯉鯖鯛鰹鰻鯨鼈鱗")
        map(196, "鳴鶴鴎鷹鳩鳴鳶鴎鴨鴻鵜鵠鵜鵬鶴鸚鷹")
        map(187, "駅駆駐騎駄騒駕駒駐駿騎騙騰騒驟")
        map(181, "頂順預領頭頼頻額顔顕項順頌頑頗領頻頼頭頬題額顔顕類顧")
        map(130, "肌肖肝肢肥肩肯育胃胆胎胞胸能脂脅脈脚脱脳腎腹膜膨臓股肺服胸能脂胴脇脈脛脱脳腹膏膚膜膨膳臆臓")
    }

    // Curated etymological knowledge base for high-frequency Joyo kanji
    private val CURATED_ETYMOLOGY: Map<String, Pair<String, Pair<String, String>>> = mapOf(
        "見" to ("象形 (Pictograph)" to ("目 (eye) + 儿 (human legs)" to "An eye perched on human legs, picturing an active person looking and observing.")),
        "食" to ("会意 (Compound ideograph)" to ("亼 (cover) + 皀 (fragrant food vessel)" to "A vessel filled with grain food with a lid/cover to keep warm.")),
        "言" to ("指事 (Simple ideograph)" to ("口 (mouth) + 辛/丨 (sound lines)" to "Sound and breath rising from the mouth, depicting spoken words and speech.")),
        "語" to ("形声 (Phono-semantic)" to ("言 (meaning: words/speech) + 吾 (sound: go · I/oneself)" to "Words spoken by oneself to convey meaning; speech, language.")),
        "話" to ("会意 / 形声" to ("言 (speech) + 舌 (tongue)" to "The tongue articulating words to converse or tell a tale.")),
        "日" to ("象形 (Pictograph)" to ("Sun" to "A depiction of the round sun with a center spot or radiation bar.")),
        "月" to ("象形 (Pictograph)" to ("Crescent moon" to "A depiction of the crescent moon with nocturnal shadows.")),
        "本" to ("指事 (Simple ideograph)" to ("木 (tree) + 一 (marker at base)" to "A mark at the lower trunk and roots of a tree: foundation, origin, book.")),
        "休" to ("会意 (Compound ideograph)" to ("人 (person) + 木 (tree)" to "A tired person leaning against the trunk of a tree to rest.")),
        "明" to ("会意 (Compound ideograph)" to ("日 (sun) + 月 (moon)" to "The union of the sun and the moon: supreme light and brilliance.")),
        "林" to ("会意 (Compound ideograph)" to ("木 (tree) + 木 (tree)" to "Two trees standing side by side: a grove or woods.")),
        "森" to ("会意 (Compound ideograph)" to ("木 + 木 + 木 (three trees)" to "A profusion of trees growing densely together: a forest.")),
        "人" to ("象形 (Pictograph)" to ("Standing human" to "A profile of a standing human being with arms and legs.")),
        "大" to ("象形 (Pictograph)" to ("Human with outstretched arms" to "A person standing with arms and legs spread out wide: great, large.")),
        "小" to ("指事 (Simple ideograph)" to ("Split / small pieces" to "Dividing something into tiny fragments: small, little.")),
        "中" to ("指事 (Simple ideograph)" to ("Target struck in center" to "A banner or vertical rod piercing the exact middle of a target.")),
        "上" to ("指事 (Simple ideograph)" to ("Base line + mark above" to "An indicator mark placed above the baseline: up, above.")),
        "下" to ("指事 (Simple ideograph)" to ("Base line + mark below" to "An indicator mark placed below the baseline: down, below.")),
        "心" to ("象形 (Pictograph)" to ("Human heart" to "A stylized anatomical sketch of the heart valves and pericardium.")),
        "手" to ("象形 (Pictograph)" to ("Hand and fingers" to "Five outstretched fingers and lines of the human palm.")),
        "目" to ("象形 (Pictograph)" to ("Eye and pupil" to "An eye with outer lids and an iris/pupil in the center.")),
        "耳" to ("象形 (Pictograph)" to ("Ear" to "An outline of the human ear and canal: hearing.")),
        "口" to ("象形 (Pictograph)" to ("Mouth" to "An open human mouth: speaking and consuming.")),
        "山" to ("象形 (Pictograph)" to ("Three mountain peaks" to "Three steep peaks rising from a range: mountain.")),
        "川" to ("象形 (Pictograph)" to ("River streams" to "Three curving banks of flowing water: river.")),
        "水" to ("象形 (Pictograph)" to ("Water drops and ripples" to "A stream of flowing water surrounded by splashes: water.")),
        "火" to ("象形 (Pictograph)" to ("Rising flames" to "Tongues of fire flickering upward from burning fuel.")),
        "木" to ("象形 (Pictograph)" to ("Tree with branches and roots" to "Trunk of a tree with spreading boughs above and roots below.")),
        "金" to ("会意 / 形声" to ("土 (earth) + 今 (sound kin) + nuggets" to "Precious golden metal mined from the depths of the earth.")),
        "土" to ("象形 (Pictograph)" to ("Mound of clay on ground" to "A lump of clay or soil resting upon the surface of the earth.")),
        "天" to ("指事 (Simple ideograph)" to ("大 (man) + 一 (space above head)" to "The vast celestial sky stretching far above human heads.")),
        "生" to ("象形 (Pictograph)" to ("Shoot sprouting from soil" to "A green plant shoot budding and sprouting out of the ground: life.")),
        "花" to ("形声 (Phono-semantic)" to ("艹 (plant) + 化 (sound: ka · change)" to "The colorful transformative blossom that blooms from a plant.")),
        "草" to ("形声 (Phono-semantic)" to ("艹 (plant) + 早 (sound: sō)" to "Herbaceous green plants and grass covering fields.")),
        "雨" to ("象形 (Pictograph)" to ("Rain falling from cloud/sky" to "Drops of rain falling downward from celestial cloud formations.")),
        "電" to ("形声 (Phono-semantic)" to ("雨 (rain) + 申 (lightning bolt)" to "Lightning flashing through storm clouds: electricity.")),
        "雲" to ("形声 (Phono-semantic)" to ("雨 (rain) + 云 (sound: un · swirling vapor)" to "Atmospheric water vapor condensing into storm clouds.")),
        "車" to ("象形 (Pictograph)" to ("Chariot with axle and wheels" to "An overhead bird's-eye view of a chariot axle and two wheels.")),
        "道" to ("会意 / 形声" to ("辶 (walking) + 首 (head/leader)" to "The proper path along which one directs one's head and steps: way, road.")),
        "行" to ("象形 (Pictograph)" to ("Crossroads" to "A four-way road intersection where travellers journey and go.")),
        "出" to ("指事 (Simple ideograph)" to ("Foot exiting a boundary" to "Steps leading outward beyond an enclosure: go out, exit.")),
        "入" to ("象形 (Pictograph)" to ("Wedge entering a crack" to "A sharp root or wedge driving into a space: enter, insert.")),
        "立" to ("象形 (Pictograph)" to ("Man standing on ground" to "A person standing resolutely upright upon the solid ground.")),
        "男" to ("会意 (Compound ideograph)" to ("田 (field) + 力 (plow/strength)" to "One who exerts muscular physical strength in the agricultural field: man.")),
        "女" to ("象形 (Pictograph)" to ("Kneeling woman" to "A graceful silhouette of a woman sitting in a kneeling posture.")),
        "子" to ("象形 (Pictograph)" to ("Infant in swaddling" to "A baby with open arms and swaddled legs: child.")),
        "学" to ("会意 / 形声" to ("宀 (school building) + 子 (child)" to "Children gathered under a roof to acquire wisdom and study.")),
        "校" to ("形声 (Phono-semantic)" to ("木 (wood) + 交 (sound: kō · mingle)" to "A wooden architectural structure where scholars mingle to study.")),
        "先" to ("会意 (Compound ideograph)" to ("之 (foot going ahead) + 人 (person)" to "Steps moving in front of others: earlier, previous, ahead.")),
        "聞" to ("形声 (Phono-semantic)" to ("耳 (meaning: ear) + 門 (sound: mon)" to "Straining the ears at a gateway to listen and hear news.")),
        "問" to ("形声 (Phono-semantic)" to ("口 (meaning: mouth) + 門 (sound: mon)" to "Asking questions and speaking inquiries at the entrance gate.")),
        "私" to ("会意 / 形声" to ("禾 (grain) + 厶 (private)" to "Personal grain harvested for oneself: private, I, me.")),
        "海" to ("形声 (Phono-semantic)" to ("氵 (meaning: water) + 毎 (sound: kai/mai · dark/mother)" to "The vast, deep mother ocean containing infinite waters.")),
        "空" to ("形声 (Phono-semantic)" to ("穴 (cavity/hole) + 工 (sound: kō)" to "A wide hollow expanse without obstruction: sky, empty.")),
        "猫" to ("形声 (Phono-semantic)" to ("犭 (beast/animal) + 苗 (sound: byō/myō · mew)" to "A small domestic beast known for its mewing sound (onomatopoeic): cat.")),
        "犬" to ("象形 (Pictograph)" to ("Dog with curved tail" to "A drawing of a canine with a pointed snout and curled tail.")),
        "鳥" to ("象形 (Pictograph)" to ("Bird with eye and plumage" to "A perching bird showing its beak, plumage, and legs.")),
        "魚" to ("象形 (Pictograph)" to ("Fish with scales and tail" to "A swimming fish showing its head, scaled body, and caudal fin.")),
        "馬" to ("象形 (Pictograph)" to ("Horse with mane and hooves" to "A standing horse with flowing mane, four legs, and tail.")),
        "門" to ("象形 (Pictograph)" to ("Two swinging gate doors" to "A grand entrance gate with two hinged swinging leaves.")),
        "家" to ("会意 (Compound ideograph)" to ("宀 (roof) + 豕 (pig)" to "A roof sheltering domestic livestock: a dwelling, household, home.")),
        "屋" to ("会意 (Compound ideograph)" to ("尸 (roof/abode) + 至 (arrive)" to "A sheltered structure where one arrives to rest: roof, shop, house.")),
        "国" to ("会意 (Compound ideograph)" to ("囗 (borders) + 玉 (jeweled seal)" to "Sovereign land enclosed by defensive borders with a royal seal: nation.")),
        "読" to ("形声 (Phono-semantic)" to ("言 (speech) + 売 (sound: toku/doku)" to "Vocalizing and articulating the meaning of written words: read.")),
        "書" to ("会意 / 指事" to ("聿 (hand holding brush) + 者/曰 (words)" to "A hand holding a scribe's brush committing thoughts to paper: write.")),
        "友" to ("会意 (Compound ideograph)" to ("又 + 又 (two hands clasping)" to "Two right hands clasping one another in mutual alliance: friend.")),
        "愛" to ("形声 / 会意" to ("心 (heart) + 旡/夊 (slow longing steps)" to "The heart yearning deeply and following closely: love, affection.")),
        "買" to ("会意 (Compound ideograph)" to ("网 (net) + 貝 (cowrie money)" to "Gathering valuable sea-shell currency to purchase goods: buy.")),
        "売" to ("会意 (Compound ideograph)" to ("士 (scholar/man) + 買 (buy)" to "Releasing and exchanging possessions for currency: sell.")),
        "作" to ("形声 (Phono-semantic)" to ("亻 (human) + 乍 (sound: saku · sudden/cut)" to "A person fashioning raw materials into tools: make, create.")),
        "新" to ("会意 / 形声" to ("斤 (axe) + 木 (tree) + 辛 (sound)" to "Clearing fresh timber with an axe to construct anew: new, fresh.")),
        "古" to ("会意 (Compound ideograph)" to ("十 (ten generations) + 口 (mouths)" to "Traditions passed down through ten generations of mouths: old, ancient.")),
        "白" to ("象形 (Pictograph)" to ("White grain / rising acorn" to "A polished white grain or dawn light spreading: white.")),
        "黒" to ("会意 (Compound ideograph)" to ("里 (smoke flue) + 灬 (fire)" to "Soot and chimney ash darkened by rising furnace flames: black.")),
        "赤" to ("会意 (Compound ideograph)" to ("大 (man) + 火 (fire)" to "Blazing fire illuminating a human figure: bright red, crimson.")),
        "青" to ("会意 / 形声" to ("生 (sprouting) + 井 (well water)" to "Fresh young vegetation sprouting by clear well water: blue, green, youth.")),
        "黄" to ("象形 (Pictograph)" to ("Jade pendant worn at waist" to "A radiant yellow jade medallion hanging from a ceremonial belt.")),
        "鉄" to ("形声 (Phono-semantic)" to ("金 (metal) + 佚/失 (sound: tetsu)" to "The essential hard metallic ore of civilization: iron.")),
        "気" to ("象形 (Pictograph)" to ("Vapor / steam rising" to "Ethereal vapor and mist rising into the atmosphere: spirit, air, energy.")),
    )

    // Component detection radicals for automatic heuristic classification
    private val COMPONENT_RULES = listOf(
        "氵" to 85, "氺" to 85,
        "亻" to 9, "𠆢" to 9,
        "扌" to 64,
        "訁" to 149, "言" to 149,
        "艹" to 140, "艸" to 140,
        "辶" to 162, "辵" to 162,
        "釒" to 167, "金" to 167,
        "阝" to 170, // will check position if needed
        "忄" to 61,
        "犭" to 94,
        "礻" to 113,
        "衤" to 145,
        "⺮" to 118, "竹" to 118,
        "飠" to 184, "食" to 184,
        "木" to 75,
        "日" to 72,
        "月" to 74,
        "火" to 86, "灬" to 86,
        "土" to 32,
        "口" to 30,
        "女" to 38,
        "子" to 39,
        "糸" to 120,
        "山" to 46,
        "目" to 109,
        "耳" to 128,
        "門" to 169,
        "雨" to 173,
        "貝" to 154,
        "車" to 159,
        "石" to 112,
        "魚" to 195,
        "鳥" to 196,
        "馬" to 187,
        "心" to 61,
        "手" to 64,
        "見" to 147,
        "走" to 156,
        "足" to 157,
        "宀" to 40,
        "广" to 53,
        "尸" to 44,
        "疒" to 104,
        "穴" to 116,
        "虫" to 142,
        "禾" to 115,
        "米" to 119,
        "力" to 19,
        "刀" to 18, "刂" to 18,
        "弓" to 57,
        "彳" to 60,
    )

    /**
     * Finds the primary radical for [literal].
     */
    fun findRadical(literal: String): Radical? {
        if (literal.isEmpty()) return null
        val ch = literal.take(1)

        // 1. Is the character itself a Kangxi radical?
        GLYPH_TO_RADICAL[ch]?.let { return RADICALS[it] }

        // 2. Direct mapping for Kanji characters
        KANJI_TO_RADICAL[ch]?.let { return RADICALS[it] }

        // 3. Check component rules
        for ((sub, num) in COMPONENT_RULES) {
            if (literal.contains(sub)) return RADICALS[num]
        }

        // 3. Fallback: check Unicode radical blocks (CJK Radicals Supplement / Kangxi Radicals)
        val cp = ch.codePointAt(0)
        if (cp in 0x2F00..0x2FD5) {
            val num = cp - 0x2F00 + 1
            return RADICALS[num]
        }
        return null
    }

    /**
     * Looks up etymological information, formation classification, and component breakdown for [literal].
     */
    fun getEtymology(literal: String, fallbackMeanings: List<String> = emptyList()): Etymology {
        val rad = findRadical(literal)
        val curated = CURATED_ETYMOLOGY[literal]
        if (curated != null) {
            val (cat, compExp) = curated
            val (comp, exp) = compExp
            return Etymology(
                radical = rad,
                category = cat,
                components = comp,
                explanation = exp,
            )
        }

        // Automatic generation based on radical and structure
        val cat: String
        val comp: String
        val exp: String
        if (rad != null && rad.glyph == literal) {
            cat = "象形 / 基本部首 (Fundamental Radical)"
            comp = "部首 #${rad.number} · ${rad.strokes}画"
            exp = "Classical Kangxi radical #${rad.number} (${rad.jaName} · ${rad.enMeaning})."
        } else if (rad != null) {
            cat = "形声 (Phono-semantic Compound)"
            comp = "部首: ${rad.glyph} (${rad.jaName} · ${rad.enMeaning})"
            val meanStr = fallbackMeanings.firstOrNull()?.let { " Associated with \"$it\"." }.orEmpty()
            exp = "Combines semantic radical ${rad.glyph} (${rad.enMeaning}) with a phonetic/structural component.$meanStr"
        } else {
            cat = "漢字 (Kanji Ideograph)"
            comp = "Composed character"
            val meanStr = fallbackMeanings.firstOrNull()?.let { " Meaning: \"$it\"." }.orEmpty()
            exp = "Historical Chinese-derived logogram.$meanStr"
        }

        return Etymology(
            radical = rad,
            category = cat,
            components = comp,
            explanation = exp,
        )
    }
}
