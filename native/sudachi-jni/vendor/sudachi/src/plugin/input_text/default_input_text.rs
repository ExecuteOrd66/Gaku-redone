/*
 * Copyright (c) 2021-2026 Works Applications Co., Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

use std::collections::{HashMap, HashSet};
use std::io::BufRead;
use std::path::PathBuf;

use serde::Deserialize;
use serde_json::Value;
use unicode_normalization::{is_nfkc_quick, IsNormalized, UnicodeNormalization};

use crate::config::{Config, DEFAULT_REWRITE_DEF_FILE};
use crate::dic::grammar::Grammar;
use crate::hash::RoMu;
use crate::input_text::{InputBuffer, InputEditor};
use crate::plugin::input_text::InputTextPlugin;
use crate::plugin::PluginError;
use crate::prelude::*;

#[cfg(test)]
mod tests;

/// Provides basic normalization of the input text
#[derive(Default)]
pub struct DefaultInputTextPlugin {
    /// Set of characters to skip normalization
    ignore_normalize_set: HashSet<char, RoMu>,
    /// Mapping from a character to the maximum char_length of possible replacement
    key_lengths: HashMap<char, usize, RoMu>,
    /// Replacement mapping
    replace_char_map: HashMap<String, String>,
}

/// Struct corresponds with raw config json file.
#[allow(non_snake_case)]
#[derive(Deserialize)]
struct PluginSettings {
    rewriteDef: Option<PathBuf>,
}

impl DefaultInputTextPlugin {
    /// Loads rewrite definition
    ///
    /// Definition syntax:
    ///     Ignored normalize:
    ///         Each line contains a character
    ///     Replace char list:
    ///         Each line contains two strings separated by white spaces
    ///         Plugin replaces the first by the second
    ///         Same target string cannot be defined multiple times
    ///     Empty or line starts with "#" will be ignored
    fn read_rewrite_lists<T: BufRead>(&mut self, reader: T) -> SudachiResult<()> {
        let mut ignore_normalize_set = HashSet::with_hasher(RoMu::new());
        let mut key_lengths = HashMap::with_hasher(RoMu::new());
        let mut replace_char_map = HashMap::new();
        for (i, line) in reader.lines().enumerate() {
            let line = line?;
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let cols: Vec<_> = line.split_whitespace().collect();

            // ignored normalize list
            if cols.len() == 1 {
                if cols[0].chars().count() != 1 {
                    return Err(SudachiError::PluginError(
                        PluginError::InvalidDataFormatWithLine {
                            line: i,
                            message: format!("{} is not character", cols[0]),
                        },
                    ));
                }
                ignore_normalize_set.insert(cols[0].chars().next().unwrap());
                continue;
            }
            // replace char list
            if cols.len() == 2 {
                if replace_char_map.contains_key(cols[0]) {
                    return Err(SudachiError::PluginError(
                        PluginError::InvalidDataFormatWithLine {
                            line: i,
                            message: format!("{} is already defined", cols[0]),
                        },
                    ));
                }
                let first_char = cols[0].chars().next().unwrap();
                let n_char = cols[0].chars().count();
                if key_lengths.get(&first_char).copied().unwrap_or(0) < n_char {
                    key_lengths.insert(first_char, n_char);
                }
                replace_char_map.insert(cols[0].to_string(), cols[1].to_string());
                continue;
            }
            return Err(SudachiError::PluginError(
                PluginError::InvalidDataFormatWithLine {
                    line: i,
                    message: String::new(),
                },
            ));
        }

        self.ignore_normalize_set = ignore_normalize_set;
        self.key_lengths = key_lengths;
        self.replace_char_map = replace_char_map;

        Ok(())
    }

    #[inline]
    fn should_ignore(&self, ch: char) -> bool {
        self.ignore_normalize_set.contains(&ch)
    }

    /// Leftmost-longest replacement match starting at byte `offset` with first char `ch`.
    #[inline]
    fn match_replacement(&self, cur: &str, offset: usize, ch: char) -> Option<(usize, &str)> {
        let max_chars = *self.key_lengths.get(&ch)?;
        let rest = &cur[offset..];
        if max_chars == 1 {
            let end = ch.len_utf8();
            return self
                .replace_char_map
                .get(&rest[..end])
                .map(|r| (offset + end, r.as_str()));
        }
        // Collect byte end offsets for 1..=max_chars characters, then check longest first.
        let mut ends = [0usize; 8];
        let mut count = 0usize;
        let limit = max_chars.min(ends.len());
        for (rel, c) in rest.char_indices() {
            let end = rel + c.len_utf8();
            if count < limit {
                ends[count] = end;
                count += 1;
            }
            if count == limit {
                break;
            }
        }
        for &end in ends[..count].iter().rev() {
            if let Some(r) = self.replace_char_map.get(&rest[..end]) {
                return Some((offset + end, r.as_str()));
            }
        }
        None
    }

    /// Fast case: lowercasing is not needed and the string is already in NFKC
    fn replace_fast<'a>(
        &'a self,
        buffer: &InputBuffer,
        mut replacer: InputEditor<'a>,
    ) -> SudachiResult<InputEditor<'a>> {
        let cur = buffer.current();
        let mut min_offset = 0;

        for (offset, ch) in cur.char_indices() {
            if offset < min_offset {
                continue;
            }
            if let Some((end, replacement)) = self.match_replacement(cur, offset, ch) {
                min_offset = end;
                replacer.replace_ref(offset..end, replacement);
            }
        }

        Ok(replacer)
    }

    /// Slow case: need to handle lowercasing or NFKC normalization
    fn replace_slow<'a>(
        &'a self,
        buffer: &InputBuffer,
        mut replacer: InputEditor<'a>,
    ) -> SudachiResult<InputEditor<'a>> {
        let cur = buffer.current();
        let mut min_offset = 0;

        for (offset, ch) in cur.char_indices() {
            if offset < min_offset {
                continue;
            }
            // 1. replacement as defined by rewrite.def
            if let Some((end, replacement)) = self.match_replacement(cur, offset, ch) {
                min_offset = end;
                replacer.replace_ref(offset..end, replacement);
                continue;
            }

            // 2. handle normalization
            let need_lowercase = ch.is_uppercase();
            let need_nkfc =
                !self.should_ignore(ch) && is_nfkc_quick(std::iter::once(ch)) != IsNormalized::Yes;

            // iterator types are incompatible, so calls can't be moved outside branches
            match (need_lowercase, need_nkfc) {
                //no need to do anything
                (false, false) => continue,
                // only lowercasing
                (true, false) => {
                    let chars = ch.to_lowercase();
                    self.handle_normalization_slow(chars, &mut replacer, offset, ch.len_utf8(), ch)
                }
                // only normalization
                (false, true) => {
                    let chars = std::iter::once(ch).nfkc();
                    self.handle_normalization_slow(chars, &mut replacer, offset, ch.len_utf8(), ch)
                }
                // both
                (true, true) => {
                    let chars = ch.to_lowercase().nfkc();
                    self.handle_normalization_slow(chars, &mut replacer, offset, ch.len_utf8(), ch)
                }
            }
        }
        Ok(replacer)
    }

    fn handle_normalization_slow<'a, I: Iterator<Item = char>>(
        &'a self,
        mut data: I,
        replacer: &mut InputEditor<'a>,
        start: usize,
        len: usize,
        ch: char,
    ) {
        if let Some(ch2) = data.next() {
            if ch2 != ch {
                replacer.replace_char_iter(start..start + len, ch2, data)
            }
        }
    }
}

impl InputTextPlugin for DefaultInputTextPlugin {
    fn set_up(
        &mut self,
        settings: &Value,
        config: &Config,
        _grammar: &Grammar,
    ) -> SudachiResult<()> {
        let settings: PluginSettings =
            serde_json::from_value(settings.clone()).map_err(PluginError::from)?;

        let rewrite_def = config.resolve_resource(
            settings
                .rewriteDef
                .unwrap_or_else(|| DEFAULT_REWRITE_DEF_FILE.into()),
        )?;
        self.read_rewrite_lists(rewrite_def.reader()?)?;

        Ok(())
    }

    fn uses_chars(&self) -> bool {
        true
    }

    fn rewrite_impl<'a>(
        &'a self,
        buffer: &InputBuffer,
        edit: InputEditor<'a>,
    ) -> SudachiResult<InputEditor<'a>> {
        let chars = buffer.current_chars();
        let need_nkfc = is_nfkc_quick(chars.iter().cloned()) != IsNormalized::Yes;

        let need_lowercase = chars.iter().any(|c| c.is_uppercase());

        if need_nkfc || need_lowercase {
            self.replace_slow(buffer, edit)
        } else {
            self.replace_fast(buffer, edit)
        }
    }
}
