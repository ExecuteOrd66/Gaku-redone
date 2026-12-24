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

use serde::Deserialize;
use serde_json::Value;
use std::collections::HashSet;

use crate::config::Config;
use crate::dic::category_type::CategoryType;
use crate::dic::character_category::CharacterCategory;
use crate::dic::grammar::Grammar;
use crate::input_text::{InputBuffer, InputEditor};
use crate::plugin::input_text::InputTextPlugin;
use crate::plugin::PluginError;
use crate::prelude::*;

#[cfg(test)]
mod tests;

/// Search katakana in the bracket after kanji character as Yomigana (読み仮名)
/// and removes it from tokenization target
#[derive(Default)]
pub struct IgnoreYomiganaPlugin {
    character_category: CharacterCategory,
    left_bracket_set: HashSet<char>,
    right_bracket_set: HashSet<char>,
    max_yomigana_length: usize,
}

/// Struct corresponds with raw config json file.
#[allow(non_snake_case)]
#[derive(Deserialize)]
struct PluginSettings {
    leftBrackets: Vec<char>,
    rightBrackets: Vec<char>,
    maxYomiganaLength: usize,
}

impl InputTextPlugin for IgnoreYomiganaPlugin {
    fn set_up(
        &mut self,
        settings: &Value,
        _config: &Config,
        grammar: &Grammar,
    ) -> SudachiResult<()> {
        let settings: PluginSettings =
            serde_json::from_value(settings.clone()).map_err(PluginError::from)?;

        self.character_category = grammar.character_category.clone();
        self.left_bracket_set = settings.leftBrackets.into_iter().collect();
        self.right_bracket_set = settings.rightBrackets.into_iter().collect();
        self.max_yomigana_length = settings.maxYomiganaLength;
        Ok(())
    }

    fn rewrite_impl<'a>(
        &'a self,
        input: &InputBuffer,
        mut edit: InputEditor<'a>,
    ) -> SudachiResult<InputEditor<'a>> {
        if self.max_yomigana_length == 0
            || self.left_bracket_set.is_empty()
            || self.right_bracket_set.is_empty()
        {
            return Ok(edit);
        }
        let data = input.current();
        let reading_cat = CategoryType::HIRAGANA | CategoryType::KATAKANA;
        let mut iter = data.char_indices().peekable();
        while let Some((_k_idx, ch)) = iter.next() {
            if !self
                .character_category
                .get_category_types(ch)
                .intersects(CategoryType::KANJI)
            {
                continue;
            }
            let Some(&(lb_idx, lb_ch)) = iter.peek() else {
                break;
            };
            if !self.left_bracket_set.contains(&lb_ch) {
                continue;
            }
            let after_lb = lb_idx + lb_ch.len_utf8();
            let mut look = data[after_lb..].char_indices();
            let mut kana_count = 0usize;
            let mut match_end: Option<usize> = None;
            for (rel_idx, rch) in look.by_ref() {
                if kana_count > 0 && self.right_bracket_set.contains(&rch) {
                    match_end = Some(after_lb + rel_idx + rch.len_utf8());
                    break;
                }
                if kana_count < self.max_yomigana_length
                    && self
                        .character_category
                        .get_category_types(rch)
                        .intersects(reading_cat)
                {
                    kana_count += 1;
                } else {
                    break;
                }
            }
            if let Some(end) = match_end {
                edit.replace_ref(lb_idx..end, "");
                while let Some(&(next_idx, _)) = iter.peek() {
                    if next_idx < end {
                        iter.next();
                    } else {
                        break;
                    }
                }
            }
        }
        Ok(edit)
    }
}
