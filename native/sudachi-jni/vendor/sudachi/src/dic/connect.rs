/*
 *  Copyright (c) 2021-2026 Works Applications Co., Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

use nom::number::complete::le_i16;

use crate::dic::gsd1::CompactConnMatrix;
use crate::error::{SudachiError, SudachiResult};
use crate::util::cow_array::CowArray;

pub enum ConnectionMatrix<'a> {
    Dense {
        data: CowArray<'a, i16>,
        num_left: usize,
        num_right: usize,
    },
    Compact(Box<CompactConnMatrix<'a>>),
}

impl<'a> ConnectionMatrix<'a> {
    pub fn from_bytes(buf: &'a [u8]) -> SudachiResult<ConnectionMatrix<'a>> {
        let (rest, (num_left, num_right)) = nom::sequence::tuple((le_i16, le_i16))(buf)?;
        Self::from_offset_size(rest, 0, num_left as usize, num_right as usize)
    }

    pub fn from_compact(compact: CompactConnMatrix<'a>) -> ConnectionMatrix<'a> {
        ConnectionMatrix::Compact(Box::new(compact))
    }

    pub fn from_offset_size(
        data: &'a [u8],
        offset: usize,
        num_left: usize,
        num_right: usize,
    ) -> SudachiResult<ConnectionMatrix<'a>> {
        let size = num_left * num_right;
        let end = offset + size * std::mem::size_of::<i16>();
        if end > data.len() {
            return Err(SudachiError::InvalidDictionaryGrammar.with_context("connection matrix"));
        }

        Ok(ConnectionMatrix::Dense {
            data: CowArray::from_bytes(data, offset, size),
            num_left,
            num_right,
        })
    }

    #[inline(always)]
    pub fn cost(&self, left: u16, right: u16) -> i16 {
        match self {
            ConnectionMatrix::Dense {
                data,
                num_left,
                num_right,
            } => {
                let uleft = left as usize;
                let uright = right as usize;
                debug_assert!(uleft < *num_left);
                debug_assert!(uright < *num_right);
                let index = uright * *num_left + uleft;
                debug_assert!(index < data.len());
                *unsafe { data.get_unchecked(index) }
            }
            ConnectionMatrix::Compact(c) => c.cost(left, right),
        }
    }

    pub fn update(&mut self, left: u16, right: u16, value: i16) {
        match self {
            ConnectionMatrix::Dense {
                data,
                num_left,
                num_right,
            } => {
                let uleft = left as usize;
                let uright = right as usize;
                debug_assert!(uleft < *num_left);
                debug_assert!(uright < *num_right);
                let index = uright * *num_left + uleft;
                data.set(index, value);
            }
            ConnectionMatrix::Compact(c) => c.update(left, right, value),
        }
    }

    /// Returns maximum number of left connection ID
    pub fn num_left(&self) -> usize {
        match self {
            ConnectionMatrix::Dense { num_left, .. } => *num_left,
            ConnectionMatrix::Compact(c) => c.num_left(),
        }
    }

    /// Returns maximum number of right connection ID
    pub fn num_right(&self) -> usize {
        match self {
            ConnectionMatrix::Dense { num_right, .. } => *num_right,
            ConnectionMatrix::Compact(c) => c.num_right(),
        }
    }
}

impl ConnectionMatrix<'static> {
    pub fn empty() -> Self {
        ConnectionMatrix::Dense {
            data: CowArray::from_owned(Vec::new()),
            num_left: 0,
            num_right: 0,
        }
    }
}
