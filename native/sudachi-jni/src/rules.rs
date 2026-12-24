//! Adapted from Jiten (https://github.com/Sirush/Jiten, Apache-2.0).
//! Merge rules ported (in simplified form) from Jiten.Parser's MorphologicalAnalyser:
//! CombineInflections (base + auxiliary/conjunctive particle chains), the て-form auxiliary chain verbs
//! (TeFormAuxChainVerbs), suru-noun + する, and the SpecialCases2/SpecialCases3 fixed expressions.
//! Jiten validates many merges against JMdict and its deconjugator; here the whitelists are stricter instead, and the
//! Kotlin side falls back to the built-in parser for any merged token JMdict can't resolve.

use crate::Token;

/// Auxiliary verbs (助動詞, by dictionary form) that conjugate a verb/adjective and are folded into it.
const AUX_INFLECTIONS: &[&str] = &[
    "た", "ます", "ない", "ぬ", "ん", "れる", "られる", "せる", "させる", "たい", "う", "よう", "まい", "ず",
    "たがる", "ちゃう", "じゃう", "てる", "でる", "とく", "どく", "ちまう", "じまう", "す", "やす",
];

/// Conjunctive particles (助詞,接続助詞) folded into the preceding inflected word.
const CONJ_PARTICLES: &[&str] = &["て", "で", "ば", "ちゃ", "じゃ", "たり", "だり", "つつ", "きゃ"];

/// Subsidiary verbs folded after a て/で form (Jiten TeFormAuxChainVerbs + contractions). Benefactives
/// (くださる, いただく, もらう, くれる, あげる) deliberately stay separate, as in Jiten (させて|いただきます).
const TE_AUX_VERBS: &[&str] = &[
    "いる", "居る", "ある", "有る", "おく", "置く", "しまう", "仕舞う", "いく", "行く", "くる", "来る", "みる", "見る",
];

/// Contracted subsidiaries Sudachi tags as (non-independent) verbs; merged after any inflectable stem.
const CONTRACTED_AUX: &[&str] = &["ちゃう", "じゃう", "ちまう", "じまう", "とく", "どく", "てる", "でる", "てく", "でく", "とる", "どる"];

/// Jiten SpecialCases3 (surface triples).
const SPECIAL3: &[(&str, &str, &str)] = &[
    ("な", "の", "で"), ("それ", "で", "も"), ("ほう", "が", "いい"), ("に", "とっ", "て"), ("に", "つい", "て"),
    ("か", "の", "ように"), ("それ", "よ", "か"), ("に", "劣ら", "ず"), ("しょう", "が", "ねぇ"), ("しょう", "が", "ねー"),
    ("どう", "あって", "も"), ("じゃ", "ない", "か"), ("か", "も", "しれ"),
];

/// Jiten SpecialCases2 (surface pairs). Pairs that are routinely a case particle + something else in running text
/// (で+も "at … also", の+で, と+か, だ+が …) are left out: without Jiten's JMdict scoring they over-merge.
const SPECIAL2: &[(&str, &str)] = &[
    ("じゃ", "ない"), ("とんでも", "なく"), ("とんでも", "なかっ"), ("本当", "に"), ("ため", "に"), ("す", "べき"),
    ("で", "さえ"), ("で", "すら"), ("と", "いう"), ("と", "して"), ("だ", "から"), ("から", "して"),
    ("これ", "まで"), ("それ", "も"), ("それ", "だけ"), ("くせ", "に"), ("なの", "に"), ("なの", "で"), ("誰", "も"),
    ("誰", "か"), ("すぐ", "に"), ("たしか", "に"), ("確か", "に"), ("直", "に"), ("ゆえ", "に"), ("故", "に"),
    ("とう", "に"), ("どう", "こう"), ("何で", "も"), ("ただ", "今"), ("度", "に"), ("なん", "か"), ("なん", "て"),
    ("だっ", "たら"), ("よう", "に"), ("ん", "です"), ("ん", "だ"), ("何", "の"), ("カッコ", "いい"), ("ドキッ", "と"),
    ("チラッ", "と"), ("ニッ", "と"), ("か", "な"), ("何も", "かも"), ("何と", "も"), ("何と", "なく"), ("中途", "半端"),
    ("常", "に"), ("なくて", "も"), ("なんに", "も"), ("なし", "で"), ("なん", "で"), ("に", "とって"), ("に", "ついて"),
    ("だ", "って"), ("どこ", "か"), ("急", "に"), ("と", "ても"), ("として", "も"), ("に", "よる"), ("に", "より"),
    ("とっく", "に"), ("どうして", "も"), ("か", "も"), ("かも", "しれない"), ("何に", "も"), ("いっしょ", "に"),
    ("そう", "いえば"), ("こそ", "あれ"), ("こう", "やって"), ("そう", "やって"), ("って", "ば"), ("と", "する"),
    ("しきり", "に"), ("要する", "に"), ("この", "前"), ("ならび", "に"), ("一緒", "に"), ("別", "に"), ("先", "に"),
    ("仮", "に"), ("滅多", "に"), ("何", "か"), ("何", "も"), ("実", "は"), ("後", "で"), ("真っ先", "に"),
    ("です", "から"), ("それ", "じゃ"), ("に", "つれ"), ("いつまで", "も"), ("だから", "こそ"), ("に", "於いて"),
    ("ばかり", "に"), ("それ", "では"), ("に", "対して"), ("に", "よって"), ("に", "おいて"), ("に", "関して"),
];

fn is_verb(t: &Token) -> bool { t.pos0() == "動詞" }
fn is_adj(t: &Token) -> bool { t.pos0() == "形容詞" }
fn is_suru_noun(t: &Token) -> bool { t.pos0() == "名詞" && t.pos2() == "サ変可能" }
fn is_suru(t: &Token) -> bool { is_verb(t) && matches!(t.dict_form.as_str(), "する" | "為る") }

/// Can [next] attach to the inflected word whose surface so far is [cur]?
fn attaches(cur: &Token, next: &Token) -> bool {
    let p0 = next.pos0();
    let df = next.dict_form.as_str();
    let s = cur.surface.as_str();
    let ends_te = s.ends_with('て') || s.ends_with('で');
    match p0 {
        "助動詞" => {
            if AUX_INFLECTIONS.contains(&df) { return true; }
            // ませ|ん|でし|た: polite negative past.
            if df == "です" && s.ends_with("ません") { return true; }
            // ん after ませ is tagged as 助動詞 "ぬ"; covered above. だ only as the voiced past (読ん|だ): Sudachi uses
            // dict form た for it, so a bare copula だ never attaches.
            false
        }
        "助詞" => next.pos1() == "接続助詞" && CONJ_PARTICLES.contains(&next.surface.as_str()),
        "動詞" => {
            if CONTRACTED_AUX.contains(&df) { return true; }
            ends_te && next.pos1() == "非自立可能" && TE_AUX_VERBS.contains(&df)
        }
        // 面白く|ない, 食べ|なく|て (ない tagged 形容詞,非自立可能 after a く-form).
        "形容詞" => df == "ない" && (s.ends_with('く') || s.ends_with("なく")) && next.pos1() == "非自立可能",
        _ => false,
    }
}

fn join(mut a: Token, b: &Token, kind: &'static str) -> Token {
    a.surface.push_str(&b.surface);
    a.reading.push_str(&b.reading);
    a.end = b.end;
    a.parts.extend(b.parts.iter().cloned());
    a.normalized = String::new();
    if a.merge.is_empty() || kind == "suru" { a.merge = kind; }
    a
}

fn special_cases(tokens: Vec<Token>) -> Vec<Token> {
    let mut out: Vec<Token> = Vec::with_capacity(tokens.len());
    let mut i = 0;
    while i < tokens.len() {
        let a = &tokens[i];
        if i + 2 < tokens.len() {
            let (b, c) = (&tokens[i + 1], &tokens[i + 2]);
            if SPECIAL3.iter().any(|(x, y, z)| *x == a.surface && *y == b.surface && (c.surface == *z || (*z == "しれ" && c.surface.starts_with(z)))) {
                let mut t = join(join(a.clone(), b, "expr"), c, "expr");
                t.dict_form = t.surface.clone();
                t.lemma_reading = t.reading.clone();
                if c.parts[0] == "しれ" { t.dict_form = "かもしれない".into(); t.lemma_reading = "カモシレナイ".into(); }
                t.pos = vec!["表現".into()];
                out.push(t); i += 3; continue;
            }
        }
        if i + 1 < tokens.len() {
            let b = &tokens[i + 1];
            // の|で is ので "because" unless the copula continues (のではない, のでもある): Jiten's IsNominaliserBeforeCopula.
            let node = a.surface == "の" && b.surface == "で" && b.pos0() == "助動詞"
                && !tokens.get(i + 2).is_some_and(|n| matches!(n.surface.as_str(), "は" | "も" | "ある" | "あっ" | "あり"));
            if node || SPECIAL2.iter().any(|(x, y)| *x == a.surface && *y == b.surface) {
                let mut t = join(a.clone(), b, "expr");
                t.dict_form = t.surface.clone();
                t.lemma_reading = t.reading.clone();
                t.pos = vec!["表現".into()];
                out.push(t); i += 2; continue;
            }
        }
        out.push(a.clone());
        i += 1;
    }
    out
}

pub fn merge(tokens: Vec<Token>) -> Vec<Token> {
    let mut out: Vec<Token> = Vec::with_capacity(tokens.len());
    let mut i = 0;
    while i < tokens.len() {
        let mut cur = tokens[i].clone();
        i += 1;
        // Suru-noun + する: 勉強|し|て → 勉強して (lemma 勉強する).
        if is_suru_noun(&cur) && i < tokens.len() && is_suru(&tokens[i]) && tokens[i].begin == cur.end {
            let lemma = format!("{}する", cur.dict_form);
            let lr = format!("{}スル", cur.reading);
            cur = join(cur, &tokens[i], "suru");
            cur.dict_form = lemma; cur.lemma_reading = lr;
            cur.pos = vec!["動詞".into(), "一般".into(), "*".into(), "*".into(), "サ行変格".into(), "*".into()];
            i += 1;
        }
        if is_verb(&cur) || is_adj(&cur) {
            // Benefactive heads (ください …) end chains but don't start them differently.
            while i < tokens.len() && tokens[i].begin == cur.end && attaches(&cur, &tokens[i]) {
                cur = join(cur, &tokens[i], "infl");
                i += 1;
            }
        }
        out.push(cur);
    }
    special_cases(out)
}

fn to_katakana(s: &str) -> String {
    s.chars().map(|c| if ('\u{3041}'..='\u{3096}').contains(&c) { char::from_u32(c as u32 + 0x60).unwrap() } else { c }).collect()
}

/// Reading of the dictionary form, derived from the surface's reading: 食べ/タベ/食べる → タベル, 行っ/イッ/行く → イク.
pub fn lemma_reading(surface: &str, reading: &str, dict_form: &str) -> String {
    if surface == dict_form { return reading.to_string(); }
    // 来る has a kanji whose reading changes with the ending.
    if dict_form == "来る" { return "クル".into(); }
    let common = surface.chars().zip(dict_form.chars()).take_while(|(a, b)| a == b).count();
    let s_tail: String = surface.chars().skip(common).collect();
    let d_tail: String = dict_form.chars().skip(common).collect();
    let s_tail_k = to_katakana(&s_tail);
    if s_tail.chars().all(|c| !is_kanji(c)) && d_tail.chars().all(|c| !is_kanji(c)) && reading.ends_with(&s_tail_k) {
        return format!("{}{}", &reading[..reading.len() - s_tail_k.len()], to_katakana(&d_tail));
    }
    to_katakana(dict_form)
}

fn is_kanji(c: char) -> bool { ('\u{4E00}'..='\u{9FFF}').contains(&c) || ('\u{3400}'..='\u{4DBF}').contains(&c) || c == '々' }
