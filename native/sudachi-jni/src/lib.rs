//! Gaku's bridge to sudachi.rs.
//!
//! * [`Engine`] owns a loaded Sudachi system dictionary and tokenizes text (mode A/B/C).
//! * [`merge`] folds Sudachi's short units into the word units Jiten (jiten.moe) shows: verb/adjective + auxiliaries
//!   (食べ|させ|られ|なかっ|た → 食べさせられなかった), て-form + subsidiary いる/しまう/おく…, suru-nouns + する, and a
//!   port of Jiten's SpecialCases2/3 fixed expressions. JMdict-dependent decisions stay on the Kotlin side.
//! * [`encode`] turns tokens into the compact record format read by `SudachiTokenizer.kt`.
//! * The `jni` module exposes `open` / `tokenize` / `close` to `app.gaku.dictionary.sudachi.SudachiNative`.

use std::path::PathBuf;
use std::sync::Arc;

use sudachi::analysis::stateless_tokenizer::StatelessTokenizer;
use sudachi::analysis::{Mode, Tokenize};
use sudachi::config::Config;
use sudachi::dic::dictionary::JapaneseDictionary;

pub mod rules;

/// One Sudachi morpheme, or a merged word built from several.
#[derive(Clone, Debug)]
pub struct Token {
    pub surface: String,
    /// UTF-16 offsets into the input (what Kotlin/Java strings index by).
    pub begin: usize,
    pub end: usize,
    /// Lemma: Sudachi dictionary form of the head (or the fixed expression for special cases).
    pub dict_form: String,
    /// Katakana reading of the surface.
    pub reading: String,
    /// Best-effort katakana reading of [dict_form].
    pub lemma_reading: String,
    pub normalized: String,
    pub pos: Vec<String>,
    pub oov: bool,
    /// Raw Sudachi surfaces this token was built from (one entry when unmerged).
    pub parts: Vec<String>,
    /// Why parts were merged: "" (single), "infl" (inflection chain), "suru", "expr" (special case).
    pub merge: &'static str,
}

impl Token {
    pub fn pos0(&self) -> &str { self.pos.first().map(|s| s.as_str()).unwrap_or("") }
    pub fn pos1(&self) -> &str { self.pos.get(1).map(|s| s.as_str()).unwrap_or("") }
    pub fn pos2(&self) -> &str { self.pos.get(2).map(|s| s.as_str()).unwrap_or("") }
}

pub struct Engine {
    dict: Arc<JapaneseDictionary>,
}

impl Engine {
    /// `config`: sudachi.json (optional), `resources`: dir holding char.def/unk.def/rewrite.def (optional; embedded
    /// copies are the fallback), `dic`: system_*.dic or system_compact.gsd.
    pub fn open(config: Option<PathBuf>, resources: Option<PathBuf>, dic: PathBuf) -> Result<Engine, String> {
        let cfg = Config::new(config, resources, Some(dic)).map_err(|e| format!("config: {e}"))?;
        let dict = JapaneseDictionary::from_cfg(&cfg).map_err(|e| format!("dictionary: {e}"))?;
        Ok(Engine { dict: Arc::new(dict) })
    }

    /// Zero-copy mmap of a sub-range `[offset..offset+length]` of an open file descriptor (e.g. Android AssetFileDescriptor).
    /// Supports both GSD1 compact dictionaries and stock Sudachi `.dic` files with 0 bytes extracted to disk.
    #[cfg(unix)]
    pub fn open_fd(
        config: Option<PathBuf>,
        resources: Option<PathBuf>,
        fd: i32,
        offset: u64,
        length: usize,
    ) -> Result<Engine, String> {
        if fd < 0 || length == 0 {
            return Err(format!("invalid fd={fd} or length={length}"));
        }
        let cfg = Config::new(config, resources, None).map_err(|e| format!("config: {e}"))?;
        let storage = unsafe { sudachi::dic::storage::Storage::from_raw_fd_range(fd, offset, length) }
            .map_err(|e| format!("mmap fd: {e}"))?;
        let data = sudachi::dic::storage::SudachiDicData::new(storage);
        let dict = JapaneseDictionary::from_cfg_storage(&cfg, data).map_err(|e| format!("dictionary: {e}"))?;
        Ok(Engine { dict: Arc::new(dict) })
    }

    pub fn tokenize(&self, text: &str, mode: char) -> Result<Vec<Token>, String> {
        let mode = match mode { 'A' | 'a' => Mode::A, 'C' | 'c' => Mode::C, _ => Mode::B };
        let tok = StatelessTokenizer::new(self.dict.as_ref());
        let ms = tok.tokenize(text, mode, false).map_err(|e| format!("tokenize: {e}"))?;
        let mut out = Vec::with_capacity(ms.len());
        // Byte offsets -> UTF-16 offsets, walked incrementally (morphemes come in order).
        let mut byte_pos = 0usize;
        let mut u16_pos = 0usize;
        let mut to_u16 = |b: usize| -> usize {
            if b < byte_pos { byte_pos = 0; u16_pos = 0; }
            u16_pos += text[byte_pos..b].encode_utf16().count();
            byte_pos = b;
            u16_pos
        };
        for m in ms.iter() {
            let begin = to_u16(m.begin());
            let end = to_u16(m.end());
            let surface = m.surface().to_string();
            let dict_form = m.dictionary_form().to_string();
            let reading = m.reading_form().to_string();
            let lemma_reading = rules::lemma_reading(&surface, &reading, &dict_form);
            out.push(Token {
                parts: vec![surface.clone()],
                surface,
                begin,
                end,
                dict_form,
                reading,
                lemma_reading,
                normalized: m.normalized_form().to_string(),
                pos: m.part_of_speech().to_vec(),
                oov: m.is_oov(),
                merge: "",
            });
        }
        Ok(out)
    }
}

/// Sudachi tokens -> Jiten-style word units.
pub fn merge(tokens: Vec<Token>) -> Vec<Token> { rules::merge(tokens) }

pub const REC: char = '\u{1E}';
pub const FLD: char = '\u{1F}';

/// Records separated by U+001E, fields by U+001F:
/// surface, begin, end, dict_form, lemma_reading, reading, normalized, pos (comma-joined), parts ('|'-joined), merge, oov(0/1)
pub fn encode(tokens: &[Token]) -> String {
    let mut s = String::with_capacity(tokens.len() * 48);
    for (i, t) in tokens.iter().enumerate() {
        if i > 0 { s.push(REC); }
        let fields: [&str; 11] = [
            &t.surface, &t.begin.to_string(), &t.end.to_string(), &t.dict_form, &t.lemma_reading, &t.reading,
            &t.normalized, &t.pos.join(","), &t.parts.join("|"), t.merge, if t.oov { "1" } else { "0" },
        ];
        for (j, f) in fields.iter().enumerate() {
            if j > 0 { s.push(FLD); }
            // Control separators can't appear in OCR text in practice; strip defensively.
            s.extend(f.chars().filter(|c| *c != REC && *c != FLD));
        }
    }
    s
}

#[cfg(any(target_os = "android", target_os = "linux"))]
mod jni_bridge;
