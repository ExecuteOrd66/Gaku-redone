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

use std::cmp;

use self::trie::Trie;
use self::word_id_table::WordIdTable;
use self::word_params::WordParams;
use crate::analysis::stateful_tokenizer::StatefulTokenizer;
use crate::dic::binary_loader::BinaryLexicon;
use crate::dic::lexicon::strings::CompactedStrings;
use crate::dic::subset::InfoSubset;
use crate::dic::word_id::{EntryId, WordId};
use crate::dic::word_info::{WordInfoEntryIdCursor, WordInfoRefData, WordInfos};
use crate::dic::DictionaryAccess;
use crate::prelude::*;

pub mod strings;
pub mod trie;
pub mod word_id_table;
pub mod word_infos;
pub mod word_params;

/// The first 4 bits of word_id are used to indicate that from which lexicon
/// the word comes, thus we can only hold 15 lexicons in the same time.
/// 16th is reserved for marking OOVs.
pub const MAX_DICTIONARIES: usize = 15;

use crate::dic::gsd1::CompactLexicon;
use crate::dic::word_info::WordInfo;

pub enum Lexicon<'a> {
    Stock(StockLexicon<'a>),
    Compact(Box<CompactLexicon<'a>>),
}

pub struct StockLexicon<'a> {
    lex_id: u8,

    trie: Trie<'a>,
    word_id_table: WordIdTable<'a>,
    word_params: WordParams<'a>,
    word_infos: WordInfos<'a>,
    strings: CompactedStrings<'a>,

    num_total_entries: u32,
}

impl<'a> Lexicon<'a> {
    const USER_DICT_COST_PER_MORPH: i32 = -20;

    pub fn from_binary(binary_lexicon: BinaryLexicon<'a>) -> Self {
        Lexicon::Stock(StockLexicon {
            trie: binary_lexicon.trie,
            word_id_table: binary_lexicon.word_id_table,
            word_params: binary_lexicon.word_params,
            word_infos: binary_lexicon.word_infos,
            strings: binary_lexicon.strings,
            lex_id: u8::MAX,
            num_total_entries: binary_lexicon.num_total_entries,
        })
    }

    pub fn from_compact(compact: CompactLexicon<'a>) -> Self {
        Lexicon::Compact(Box::new(compact))
    }

    /// Returns the number of entries in the lexicon
    pub fn size(&self) -> u32 {
        match self {
            Lexicon::Stock(s) => s.num_total_entries,
            Lexicon::Compact(c) => c.num_total,
        }
    }

    pub fn entry_ids_in_order(&self) -> Vec<EntryId> {
        match self {
            Lexicon::Stock(s) => match s.word_infos.entry_ids_in_order(s.num_total_entries) {
                Some(result) => result,
                None => {
                    let mut result: Vec<EntryId> = s.word_id_table.all_entries().collect();
                    result.sort_unstable();
                    result
                }
            },
            Lexicon::Compact(c) => (0..c.num_total).map(EntryId::new).collect(),
        }
    }

    pub(crate) fn entry_ids(&self) -> Box<dyn Iterator<Item = SudachiResult<EntryId>> + '_> {
        match self {
            Lexicon::Stock(s) => Box::new(s.word_infos.entry_ids(s.num_total_entries)),
            Lexicon::Compact(c) => Box::new((0..c.num_total).map(|id| Ok(EntryId::new(id)))),
        }
    }

    pub(crate) fn entry_id_cursor(&self) -> WordInfoEntryIdCursor {
        WordInfos::entry_id_cursor(self.size())
    }

    pub(crate) fn next_entry_id(
        &self,
        cursor: &mut WordInfoEntryIdCursor,
    ) -> SudachiResult<Option<EntryId>> {
        match self {
            Lexicon::Stock(s) => s.word_infos.next_entry_id(cursor),
            Lexicon::Compact(c) => {
                let done = c.num_total.saturating_sub(cursor.remaining);
                if done >= c.num_total {
                    Ok(None)
                } else {
                    cursor.remaining -= 1;
                    Ok(Some(EntryId::new(done)))
                }
            }
        }
    }

    /// Assign lexicon id to the current Lexicon
    pub fn set_dic_id(&mut self, id: u8) {
        assert!(id < MAX_DICTIONARIES as u8);
        match self {
            Lexicon::Stock(s) => s.lex_id = id,
            Lexicon::Compact(c) => c.lex_id = id,
        }
    }

    /// Returns an iterator of word_id and end of words that matches given input
    #[inline]
    pub fn lookup(
        &'a self,
        input: &'a [u8],
        offset: usize,
    ) -> Box<dyn Iterator<Item = LexiconEntry> + 'a> {
        match self {
            Lexicon::Stock(s) => {
                debug_assert!(s.lex_id < MAX_DICTIONARIES as u8);
                let lex_id = s.lex_id;
                Box::new(s.trie.common_prefix_iterator(input, offset).flat_map(move |e| {
                    s.word_id_table
                        .entries(e.value as usize)
                        .map(move |eid| LexiconEntry::new(WordId::new(lex_id, eid.as_raw()), e.end))
                }))
            }
            Lexicon::Compact(c) => {
                let mut results = Vec::new();
                c.lookup_each(input, offset, |wid, end| {
                    results.push(LexiconEntry::new(wid, end));
                });
                Box::new(results.into_iter())
            }
        }
    }

    /// Pipelined + prefetched batch form of [`Lexicon::lookup`].
    #[inline]
    pub fn lookup_batch<F: FnMut(usize, LexiconEntry)>(
        &self,
        input: &[u8],
        starts: &[usize],
        mut emit: F,
    ) {
        match self {
            Lexicon::Stock(s) => {
                debug_assert!(s.lex_id < MAX_DICTIONARIES as u8);
                let lex_id = s.lex_id;
                s.trie
                    .common_prefix_batch(input, starts, |bucket, value, end| {
                        for eid in s.word_id_table.entries(value as usize) {
                            emit(bucket, LexiconEntry::new(WordId::new(lex_id, eid.as_raw()), end));
                        }
                    });
            }
            Lexicon::Compact(c) => {
                for (bucket, &start) in starts.iter().enumerate() {
                    c.lookup_each(input, start, |wid, end| {
                        emit(bucket, LexiconEntry::new(wid, end));
                    });
                }
            }
        }
    }

    /// Returns end offsets of trie prefixes that match given input.
    #[inline]
    pub(crate) fn lookup_prefix_ends(
        &'a self,
        input: &'a [u8],
        offset: usize,
    ) -> Box<dyn Iterator<Item = usize> + 'a> {
        match self {
            Lexicon::Stock(s) => Box::new(
                s.trie
                    .common_prefix_iterator(input, offset)
                    .map(|entry| entry.end),
            ),
            Lexicon::Compact(c) => Box::new(c.lookup_prefix_ends_vec(input, offset).into_iter()),
        }
    }

    /// Returns WordInfo for given word_id (Stock path)
    pub fn get_word_info(
        &self,
        entry_id: EntryId,
        subset: InfoSubset,
    ) -> SudachiResult<WordInfoRefData> {
        match self {
            Lexicon::Stock(s) => s.word_infos.get_word_info(entry_id, subset),
            Lexicon::Compact(_) => Err(SudachiError::InvalidDataFormat(
                0,
                "use get_resolved_word_info for compact lexicon".into(),
            )),
        }
    }

    /// Unified resolved WordInfo lookup supporting both Stock and GSD1 Compact lexicons.
    pub fn get_resolved_word_info(
        &self,
        id: WordId,
        num_system_pos: usize,
        pos_offsets: &[usize],
        subset: InfoSubset,
    ) -> SudachiResult<WordInfo> {
        match self {
            Lexicon::Stock(s) => {
                let data = s.word_infos.get_word_info(id.entry(), subset)?.resolve(
                    id.dict(),
                    num_system_pos,
                    pos_offsets,
                    subset,
                );
                Ok(WordInfo::new(data, id))
            }
            Lexicon::Compact(c) => c.infos.get_word_info(id, subset),
        }
    }

    /// Returns word_param for given word_id.
    /// Params are (left_id, right_id, cost).
    #[inline]
    pub fn get_word_param(&self, entry_id: EntryId) -> (i16, i16, i16) {
        match self {
            Lexicon::Stock(s) => {
                let params = s.word_params.get_params(entry_id);
                (params.left_id(), params.right_id(), params.cost())
            }
            Lexicon::Compact(c) => c.params.get_params(entry_id),
        }
    }

    pub fn get_word_param_checked(&self, entry_id: EntryId) -> Option<(i16, i16, i16)> {
        match self {
            Lexicon::Stock(s) => {
                let params = s.word_params.get_params_checked(entry_id)?;
                Some((params.left_id(), params.right_id(), params.cost()))
            }
            Lexicon::Compact(c) => c.params.get_params_checked(entry_id),
        }
    }

    #[inline]
    pub fn get_string(&self, strptr: strings::StringPointer) -> SudachiResult<String> {
        match self {
            Lexicon::Stock(s) => s.strings.get_string(strptr),
            Lexicon::Compact(_) => Ok(String::new()),
        }
    }

    /// update word_param cost based on current tokenizer
    pub fn update_cost<D: DictionaryAccess>(&mut self, dict: &D) -> SudachiResult<()> {
        let Lexicon::Stock(s) = self else {
            return Ok(());
        };
        let mut tok = StatefulTokenizer::create(dict, false, Mode::C);
        let mut ms = MorphemeList::empty(dict);

        for entry_id in s.word_id_table.all_entries() {
            if s.word_params.get_cost(entry_id) != i16::MIN {
                continue;
            }
            let wi = s.word_infos.get_word_info(entry_id, InfoSubset::HEADWORD)?;
            tok.reset()
                .push_str(s.strings.get_string(wi.headword_strptr())?.as_str());
            tok.do_tokenize()?;
            ms.collect_results(&mut tok)?;
            let internal_cost = ms.get_internal_cost();
            let cost = internal_cost + Lexicon::USER_DICT_COST_PER_MORPH * ms.len() as i32;
            let cost = cmp::min(cost, i16::MAX as i32);
            let cost = cmp::max(cost, i16::MIN as i32);
            s.word_params.set_cost(entry_id, cost as i16);
        }

        Ok(())
    }
}

/// Result of the Lexicon lookup
#[derive(Eq, PartialEq, Debug)]
pub struct LexiconEntry {
    /// Id of the returned word
    pub word_id: WordId,
    /// Byte index of the word end
    pub end: usize,
}

impl LexiconEntry {
    pub fn new(word_id: WordId, end: usize) -> LexiconEntry {
        LexiconEntry { word_id, end }
    }
}
