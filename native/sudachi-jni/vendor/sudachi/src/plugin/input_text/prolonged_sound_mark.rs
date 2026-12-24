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
use crate::dic::grammar::Grammar;
use crate::input_text::{InputBuffer, InputEditor};
use crate::plugin::input_text::InputTextPlugin;
use crate::plugin::PluginError;
use crate::prelude::*;

#[cfg(test)]
mod tests;

/// Replace (consecutive) prolonged sound mark by one symbol.
#[derive(Default)]
pub struct ProlongedSoundMarkPlugin {
    psm_set: HashSet<char>,
    replace_symbol: String,
}

/// Struct corresponds with raw config json file.
#[allow(non_snake_case)]
#[derive(Deserialize)]
struct PluginSettings {
    prolongedSoundMarks: Vec<char>,
    replacementSymbol: Option<String>,
}

impl InputTextPlugin for ProlongedSoundMarkPlugin {
    fn set_up(
        &mut self,
        settings: &Value,
        _config: &Config,
        _grammar: &Grammar,
    ) -> SudachiResult<()> {
        let settings: PluginSettings =
            serde_json::from_value(settings.clone()).map_err(PluginError::from)?;

        self.psm_set = settings.prolongedSoundMarks.into_iter().collect();
        self.replace_symbol = settings.replacementSymbol.unwrap_or_else(|| "ー".to_string());
        Ok(())
    }

    fn rewrite_impl<'a>(
        &'a self,
        input: &InputBuffer,
        mut edit: InputEditor<'a>,
    ) -> SudachiResult<InputEditor<'a>> {
        if self.psm_set.is_empty() {
            return Ok(edit);
        }
        let data = input.current();
        let mut run_start: Option<usize> = None;
        let mut run_count: usize = 0;

        for (idx, ch) in data.char_indices() {
            if self.psm_set.contains(&ch) {
                if run_start.is_none() {
                    run_start = Some(idx);
                    run_count = 1;
                } else {
                    run_count += 1;
                }
            } else {
                if let Some(start) = run_start.take() {
                    if run_count >= 2 {
                        edit.replace_ref(start..idx, &self.replace_symbol);
                    }
                    run_count = 0;
                }
            }
        }
        if let Some(start) = run_start {
            if run_count >= 2 {
                edit.replace_ref(start..data.len(), &self.replace_symbol);
            }
        }
        Ok(edit)
    }
}
