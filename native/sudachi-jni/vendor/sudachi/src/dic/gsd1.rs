/*
 * Gaku Compact Sudachi Dictionary (GSD1) Reader
 *
 * Zero-copy mmap format featuring:
 *  - JP-Lex (JPK1) order-preserving compact Japanese codec (matching GDK2 spec)
 *  - 100% lossless 2D-delta + zigzag + byte-split Zstd row-block ConnectionMatrix
 *    with O(1) direct-indexed 512-row cache (4.6 MB RAM) + 1-block scratch cache
 *  - Null-escaped JP-Lex DoubleArrayTrie with inline contiguous EntryId ranges (0 B WordPointers)
 *  - Zstd byte-split 1024-entry WordParams blocks (256-slot cache = 1 MB RAM) or flat 4 B/entry
 *  - Columnar framed Zstd-19 + trained 32 KB dict WordInfo pool (64-slot LRU, JP-Lex strings)
 */

use std::collections::{HashMap, VecDeque};
use std::ffi::c_void;
use std::sync::{Arc, Mutex};

use crate::dic::lexicon::trie::Trie;
use crate::dic::pos::{PosList, POS_DEPTH};
use crate::dic::subset::InfoSubset;
use crate::dic::word_id::{DictId, EntryId, WordId};
use crate::dic::word_info::{WordInfo, WordInfoData, WordInfoRawData};
use crate::error::{SudachiError, SudachiResult};

pub const GSD1_MAGIC: &[u8; 4] = b"GSD1";
pub const GSD1_HEADER_SIZE: usize = 96;

pub const GSD1_FLAG_JP_LEX_TRIE: u16 = 0x0001;
pub const GSD1_FLAG_CONN_2D_ZSTD: u16 = 0x0002;
pub const GSD1_FLAG_WI_ZSTD_DICT: u16 = 0x0004;
pub const GSD1_FLAG_PARAMS_ZSTD: u16 = 0x0008;
pub const GSD1_FLAG_WI_COLUMNAR: u16 = 0x0010;

// ============================================================================
// Minimal C-zstd decode FFI (only decompress symbols -> ~100 KB after gc-sections)
// ============================================================================

#[repr(C)]
struct ZSTD_DCtx {
    _private: [u8; 0],
}

#[repr(C)]
struct ZSTD_DDict {
    _private: [u8; 0],
}

extern "C" {
    fn ZSTD_createDCtx() -> *mut ZSTD_DCtx;
    fn ZSTD_freeDCtx(dctx: *mut ZSTD_DCtx) -> usize;
    fn ZSTD_createDDict(dict_buffer: *const c_void, dict_size: usize) -> *mut ZSTD_DDict;
    fn ZSTD_freeDDict(ddict: *mut ZSTD_DDict) -> usize;
    fn ZSTD_decompressDCtx(
        dctx: *mut ZSTD_DCtx,
        dst: *mut c_void,
        dst_capacity: usize,
        src: *const c_void,
        src_size: usize,
    ) -> usize;
    fn ZSTD_decompress_usingDDict(
        dctx: *mut ZSTD_DCtx,
        dst: *mut c_void,
        dst_capacity: usize,
        src: *const c_void,
        src_size: usize,
        ddict: *const ZSTD_DDict,
    ) -> usize;
    fn ZSTD_isError(code: usize) -> std::ffi::c_uint;
}

struct ZstdDCtx(*mut ZSTD_DCtx);
unsafe impl Send for ZstdDCtx {}

impl ZstdDCtx {
    fn new() -> SudachiResult<Self> {
        let ptr = unsafe { ZSTD_createDCtx() };
        if ptr.is_null() {
            return Err(SudachiError::InvalidDataFormat(
                0,
                "ZSTD_createDCtx failed".into(),
            ));
        }
        Ok(Self(ptr))
    }

    fn decompress(
        &mut self,
        src: &[u8],
        dst: &mut [u8],
        ddict: Option<&ZstdDDict>,
    ) -> SudachiResult<usize> {
        let res = unsafe {
            match ddict {
                Some(dd) => ZSTD_decompress_usingDDict(
                    self.0,
                    dst.as_mut_ptr() as *mut c_void,
                    dst.len(),
                    src.as_ptr() as *const c_void,
                    src.len(),
                    dd.0,
                ),
                None => ZSTD_decompressDCtx(
                    self.0,
                    dst.as_mut_ptr() as *mut c_void,
                    dst.len(),
                    src.as_ptr() as *const c_void,
                    src.len(),
                ),
            }
        };
        if unsafe { ZSTD_isError(res) } != 0 {
            return Err(SudachiError::InvalidDataFormat(
                0,
                format!("zstd decompress error code {res}"),
            ));
        }
        Ok(res)
    }
}

impl Drop for ZstdDCtx {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { ZSTD_freeDCtx(self.0) };
        }
    }
}

struct ZstdDDict(*mut ZSTD_DDict);
unsafe impl Send for ZstdDDict {}
unsafe impl Sync for ZstdDDict {}

impl ZstdDDict {
    fn new(dict: &[u8]) -> SudachiResult<Self> {
        let ptr = unsafe { ZSTD_createDDict(dict.as_ptr() as *const c_void, dict.len()) };
        if ptr.is_null() {
            return Err(SudachiError::InvalidDataFormat(
                0,
                "ZSTD_createDDict failed".into(),
            ));
        }
        Ok(Self(ptr))
    }
}

impl Drop for ZstdDDict {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { ZSTD_freeDDict(self.0) };
        }
    }
}

// ============================================================================
// JP-Lex (JPK1) exact codec (Board Post #37 / GDK2 spec)
// ============================================================================

/// Encode a single Unicode scalar value into JP-Lex (JPK1) bytes, returning length (1..=4).
#[inline]
pub fn jp_lex_encode_char(ch: char, out: &mut [u8; 4]) -> usize {
    let cp = ch as u32;
    if cp < 0x3041 {
        out[0] = 0x00;
        out[1] = (cp >> 8) as u8;
        out[2] = (cp & 0xFF) as u8;
        3
    } else if cp <= 0x3096 {
        out[0] = (0x01 + (cp - 0x3041)) as u8;
        1
    } else if cp <= 0x30A0 {
        out[0] = 0x57;
        out[1] = (cp - 0x3097) as u8;
        2
    } else if cp <= 0x30F6 {
        out[0] = (0x58 + (cp - 0x30A1)) as u8;
        1
    } else if cp <= 0x30FB {
        out[0] = 0xAE;
        out[1] = (cp - 0x30F7) as u8;
        2
    } else if cp == 0x30FC {
        out[0] = 0xAF;
        1
    } else if cp <= 0x4DFF {
        out[0] = 0xB0;
        out[1] = (cp >> 8) as u8;
        out[2] = (cp & 0xFF) as u8;
        3
    } else if cp <= 0x9AFF {
        let d = cp - 0x4E00;
        out[0] = (0xB1 + (d >> 8)) as u8;
        out[1] = (d & 0xFF) as u8;
        2
    } else if cp <= 0xFFFF {
        out[0] = 0xFE;
        out[1] = (cp >> 8) as u8;
        out[2] = (cp & 0xFF) as u8;
        3
    } else {
        out[0] = 0xFF;
        out[1] = ((cp >> 16) & 0xFF) as u8;
        out[2] = ((cp >> 8) & 0xFF) as u8;
        out[3] = (cp & 0xFF) as u8;
        4
    }
}

/// Encode a single char into null-free escaped JP-Lex bytes for yada DoubleArrayTrie (max 8 bytes).
#[inline]
pub fn jp_lex_encode_char_trie(ch: char, out: &mut [u8; 8]) -> usize {
    let mut raw = [0u8; 4];
    let n = jp_lex_encode_char(ch, &mut raw);
    let mut j = 0;
    for &b in &raw[..n] {
        if b == 0x00 {
            out[j] = 0xFF;
            out[j + 1] = 0x01;
            j += 2;
        } else if b == 0xFF {
            out[j] = 0xFF;
            out[j + 1] = 0x02;
            j += 2;
        } else {
            out[j] = b;
            j += 1;
        }
    }
    j
}

/// Decode JP-Lex (JPK1) bytes into UTF-8 String.
pub fn jp_lex_decode(bytes: &[u8]) -> SudachiResult<String> {
    let mut out = String::with_capacity(bytes.len() * 2);
    let mut i = 0;
    let n = bytes.len();
    while i < n {
        let b = bytes[i];
        i += 1;
        let cp: u32 = match b {
            0x00 => {
                if i + 2 > n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 <3041".into()));
                }
                let v = ((bytes[i] as u32) << 8) | (bytes[i + 1] as u32);
                i += 2;
                v
            }
            0x01..=0x56 => 0x3041 + (b - 0x01) as u32,
            0x57 => {
                if i >= n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 3097".into()));
                }
                let v = 0x3097 + bytes[i] as u32;
                i += 1;
                v
            }
            0x58..=0xAD => 0x30A1 + (b - 0x58) as u32,
            0xAE => {
                if i >= n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 30F7".into()));
                }
                let v = 0x30F7 + bytes[i] as u32;
                i += 1;
                v
            }
            0xAF => 0x30FC,
            0xB0 => {
                if i + 2 > n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 30FD".into()));
                }
                let v = ((bytes[i] as u32) << 8) | (bytes[i + 1] as u32);
                i += 2;
                v
            }
            0xB1..=0xFD => {
                if i >= n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 CJK".into()));
                }
                let v = 0x4E00 + (((b - 0xB1) as u32) << 8) + (bytes[i] as u32);
                i += 1;
                v
            }
            0xFE => {
                if i + 2 > n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 9B00".into()));
                }
                let v = ((bytes[i] as u32) << 8) | (bytes[i + 1] as u32);
                i += 2;
                v
            }
            0xFF => {
                if i + 3 > n {
                    return Err(SudachiError::InvalidDataFormat(i, "truncated JPK1 >=10000".into()));
                }
                let v = ((bytes[i] as u32) << 16)
                    | ((bytes[i + 1] as u32) << 8)
                    | (bytes[i + 2] as u32);
                i += 3;
                v
            }
        };
        let ch = char::from_u32(cp)
            .ok_or_else(|| SudachiError::InvalidDataFormat(i, format!("invalid cp {cp:#x}")))?;
        out.push(ch);
    }
    Ok(out)
}

#[inline]
pub fn hiragana_to_katakana(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        let cp = ch as u32;
        if (0x3041..=0x3096).contains(&cp) {
            out.push(unsafe { char::from_u32_unchecked(cp + 0x60) });
        } else {
            out.push(ch);
        }
    }
    out
}

// ============================================================================
// Binary reading helpers
// ============================================================================

#[inline(always)]
fn read_u16_le(buf: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([buf[off], buf[off + 1]])
}

#[inline(always)]
fn read_i16_le(buf: &[u8], off: usize) -> i16 {
    i16::from_le_bytes([buf[off], buf[off + 1]])
}

#[inline(always)]
fn read_u32_le(buf: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

#[inline]
fn read_varint_u32(buf: &[u8], pos: &mut usize) -> SudachiResult<u32> {
    let mut val = 0u32;
    let mut shift = 0u32;
    loop {
        if *pos >= buf.len() {
            return Err(SudachiError::InvalidDataFormat(*pos, "truncated varint".into()));
        }
        let b = buf[*pos];
        *pos += 1;
        val |= ((b & 0x7F) as u32) << shift;
        if (b & 0x80) == 0 {
            return Ok(val);
        }
        shift += 7;
        if shift >= 35 {
            return Err(SudachiError::InvalidDataFormat(*pos, "varint overflow".into()));
        }
    }
}

#[inline(always)]
fn zigzag_decode_i32(u: u32) -> i32 {
    ((u >> 1) as i32) ^ (-((u & 1) as i32))
}

// ============================================================================
// GSD1 Header (96 bytes)
// ============================================================================

#[derive(Debug, Clone, Copy)]
pub struct Gsd1Header {
    pub version: u16,
    pub flags: u16,
    pub num_indexed: u32,
    pub num_total: u32,
    pub num_left: u16,
    pub num_right: u16,
    pub unique_cols: u16,
    pub unique_rows: u16,
    pub conn_block_rows: u16,
    pub conn_num_blocks: u16,
    pub num_pairs: u16,
    pub num_pos: u16,
    pub wi_frame_count: u32,
    pub wi_entries_per_frame: u32,
    pub pos_off: u32,
    pub pos_len: u32,
    pub conn_off: u32,
    pub conn_len: u32,
    pub trie_off: u32,
    pub trie_len: u32,
    pub params_off: u32,
    pub wi_dict_off: u32,
    pub wi_dict_len: u32,
    pub wi_dir_off: u32,
    pub wi_pool_off: u32,
    pub wi_pool_len: u32,
    pub params_len: u32,
    pub params_block_entries: u32,
}

impl Gsd1Header {
    pub fn parse(buf: &[u8]) -> SudachiResult<Self> {
        if buf.len() < GSD1_HEADER_SIZE || &buf[..4] != GSD1_MAGIC {
            return Err(SudachiError::InvalidDataFormat(0, "not a GSD1 dictionary".into()));
        }
        let version = read_u16_le(buf, 4);
        if version != 1 {
            return Err(SudachiError::InvalidDataFormat(
                4,
                format!("unsupported GSD1 version {version}"),
            ));
        }
        Ok(Self {
            version,
            flags: read_u16_le(buf, 6),
            num_indexed: read_u32_le(buf, 8),
            num_total: read_u32_le(buf, 12),
            num_left: read_u16_le(buf, 16),
            num_right: read_u16_le(buf, 18),
            unique_cols: read_u16_le(buf, 20),
            unique_rows: read_u16_le(buf, 22),
            conn_block_rows: read_u16_le(buf, 24),
            conn_num_blocks: read_u16_le(buf, 26),
            num_pairs: read_u16_le(buf, 28),
            num_pos: read_u16_le(buf, 30),
            wi_frame_count: read_u32_le(buf, 32),
            wi_entries_per_frame: read_u32_le(buf, 36),
            pos_off: read_u32_le(buf, 40),
            pos_len: read_u32_le(buf, 44),
            conn_off: read_u32_le(buf, 48),
            conn_len: read_u32_le(buf, 52),
            trie_off: read_u32_le(buf, 56),
            trie_len: read_u32_le(buf, 60),
            params_off: read_u32_le(buf, 64),
            wi_dict_off: read_u32_le(buf, 68),
            wi_dict_len: read_u32_le(buf, 72),
            wi_dir_off: read_u32_le(buf, 76),
            wi_pool_off: read_u32_le(buf, 80),
            wi_pool_len: read_u32_le(buf, 84),
            params_len: read_u32_le(buf, 88),
            params_block_entries: read_u32_le(buf, 92),
        })
    }
}

// ============================================================================
// 1. Compact Lossless 2D-Delta Zstd ConnectionMatrix
//    Direct-indexed 640-row cache (~5.7 MB RAM) + 1-block scratch cache -> O(1) warm lookup!
// ============================================================================

const CONN_MAX_CACHED_ROWS: usize = 1024;

struct ConnCacheState {
    dctx: ZstdDCtx,
    scratch: Vec<u8>,
    /// Direct-indexed row cache: row_table[unique_row] -> Box<[i16; unique_cols]>
    row_table: Vec<Option<Box<[i16]>>>,
    fifo: VecDeque<usize>,
    /// Last decompressed full block so multiple rows in the same block don't re-decompress
    last_blk_id: u32,
    last_blk_rows: usize,
    last_blk_data: Vec<i16>,
}

pub struct CompactConnMatrix<'a> {
    num_left: usize,
    num_right: usize,
    unique_cols: usize,
    unique_rows: usize,
    block_rows: usize,
    num_blocks: usize,
    col_map: &'a [u8],
    row_map: &'a [u8],
    block_offs: &'a [u8],
    blocks_data: &'a [u8],
    overrides: HashMap<(u16, u16), i16>,
    cache: Mutex<ConnCacheState>,
}

impl<'a> CompactConnMatrix<'a> {
    pub fn from_gsd1(buf: &'a [u8], hdr: &Gsd1Header) -> SudachiResult<Self> {
        let num_left = hdr.num_left as usize;
        let num_right = hdr.num_right as usize;
        let unique_cols = hdr.unique_cols as usize;
        let unique_rows = hdr.unique_rows as usize;
        let block_rows = hdr.conn_block_rows as usize;
        let num_blocks = hdr.conn_num_blocks as usize;

        let start = hdr.conn_off as usize;
        let end = start + hdr.conn_len as usize;
        let sec = buf
            .get(start..end)
            .ok_or_else(|| SudachiError::InvalidDictionaryGrammar.with_context("GSD1 conn"))?;

        let col_map_bytes = num_left * 2;
        let row_map_bytes = num_right * 2;
        let offs_bytes = (num_blocks + 1) * 4;
        let header_bytes = col_map_bytes + row_map_bytes + offs_bytes;
        if sec.len() < header_bytes {
            return Err(SudachiError::InvalidDictionaryGrammar.with_context("GSD1 conn tables"));
        }

        let col_map = &sec[0..col_map_bytes];
        let row_map = &sec[col_map_bytes..col_map_bytes + row_map_bytes];
        let block_offs = &sec[col_map_bytes + row_map_bytes..header_bytes];
        let blocks_data = &sec[header_bytes..];

        let state = ConnCacheState {
            dctx: ZstdDCtx::new()?,
            scratch: Vec::with_capacity(block_rows * unique_cols * 2),
            row_table: vec![None; unique_rows],
            fifo: VecDeque::with_capacity(CONN_MAX_CACHED_ROWS + 1),
            last_blk_id: u32::MAX,
            last_blk_rows: 0,
            last_blk_data: Vec::new(),
        };

        Ok(Self {
            num_left,
            num_right,
            unique_cols,
            unique_rows,
            block_rows,
            num_blocks,
            col_map,
            row_map,
            block_offs,
            blocks_data,
            overrides: HashMap::new(),
            cache: Mutex::new(state),
        })
    }

    #[inline]
    pub fn num_left(&self) -> usize {
        self.num_left
    }

    #[inline]
    pub fn num_right(&self) -> usize {
        self.num_right
    }

    pub fn update(&mut self, left: u16, right: u16, value: i16) {
        self.overrides.insert((left, right), value);
    }

    #[inline]
    pub fn cost(&self, left: u16, right: u16) -> i16 {
        if !self.overrides.is_empty() {
            if let Some(&v) = self.overrides.get(&(left, right)) {
                return v;
            }
        }
        let uleft = left as usize;
        let uright = right as usize;
        if uleft >= self.num_left || uright >= self.num_right {
            return 0;
        }
        let c = read_u16_le(self.col_map, uleft * 2) as usize;
        let r = read_u16_le(self.row_map, uright * 2) as usize;

        let mut st_guard = self.cache.lock().unwrap_or_else(|e| e.into_inner());
        let st = &mut *st_guard;

        // O(1) direct-indexed row cache hit!
        if let Some(ref row) = st.row_table[r] {
            return row[c];
        }

        // Row miss: check if the containing block is already in last_blk
        let blk_id = (r / self.block_rows) as u32;
        let in_blk = r % self.block_rows;
        let cols = self.unique_cols;

        if st.last_blk_id != blk_id {
            let bidx = blk_id as usize;
            if bidx >= self.num_blocks {
                return 0;
            }
            let o0 = read_u32_le(self.block_offs, bidx * 4) as usize;
            let o1 = read_u32_le(self.block_offs, (bidx + 1) * 4) as usize;
            let r0 = bidx * self.block_rows;
            let rows = (self.unique_rows - r0).min(self.block_rows);
            let n_cells = rows * cols;
            let raw_len = n_cells * 2;

            if st.scratch.len() < raw_len {
                st.scratch.resize(raw_len, 0);
            }
            let comp = &self.blocks_data[o0..o1];
            let dec_len = match st.dctx.decompress(comp, &mut st.scratch[..raw_len], None) {
                Ok(n) => n,
                Err(_) => return 0,
            };
            if dec_len != raw_len {
                return 0;
            }

            st.last_blk_data.resize(n_cells, 0);
            let lo = &st.scratch[..n_cells];
            let hi = &st.scratch[n_cells..raw_len];

            // Row 0: left prefix sum
            let mut prev_left: i32 = 0;
            for col in 0..cols {
                let u = (lo[col] as u16) | ((hi[col] as u16) << 8);
                let d = ((u >> 1) as i16) ^ (-((u & 1) as i16));
                let val = (d as i32 + prev_left) as i16;
                st.last_blk_data[col] = val;
                prev_left = val as i32;
            }
            // Rows 1..rows: cur = d + up + lf - ul
            for row in 1..rows {
                let base = row * cols;
                let pbase = (row - 1) * cols;
                let mut lf: i32 = 0;
                let mut ul: i32 = 0;
                for col in 0..cols {
                    let idx = base + col;
                    let u = (lo[idx] as u16) | ((hi[idx] as u16) << 8);
                    let d = ((u >> 1) as i16) ^ (-((u & 1) as i16));
                    let up = st.last_blk_data[pbase + col] as i32;
                    let val = (d as i32 + up + lf - ul) as i16;
                    st.last_blk_data[idx] = val;
                    lf = val as i32;
                    ul = up;
                }
            }
            st.last_blk_id = blk_id;
            st.last_blk_rows = rows;
        }

        // Copy only this single row into the direct-indexed row cache (evict FIFO if full)
        let r_start = in_blk * cols;
        let row_slice = &st.last_blk_data[r_start..r_start + cols];
        let ans = row_slice[c];

        if st.fifo.len() >= CONN_MAX_CACHED_ROWS {
            if let Some(evict_r) = st.fifo.pop_front() {
                st.row_table[evict_r] = None;
            }
        }
        st.row_table[r] = Some(row_slice.to_vec().into_boxed_slice());
        st.fifo.push_back(r);
        ans
    }
}

// ============================================================================
// 2. Compact WordParams (Flat 4 B/entry OR Zstd 1024-entry blocks w/ 512-slot cache)
// ============================================================================

const PARAM_MAX_CACHED_BLOCKS: usize = 512;

struct ParamCacheState {
    dctx: ZstdDCtx,
    scratch: Vec<u8>,
    /// Direct-indexed block cache: blocks[block_id] -> Box<[(u16, i16)]>
    blocks: Vec<Option<Box<[(u16, i16)]>>>,
    fifo: VecDeque<usize>,
}

enum ParamStorage<'a> {
    Flat(&'a [u8]),
    ZstdBlocks {
        block_entries: usize,
        num_blocks: usize,
        block_offs: &'a [u8],
        blocks_data: &'a [u8],
        cache: Mutex<ParamCacheState>,
    },
}

pub struct CompactWordParams<'a> {
    num_pairs: usize,
    num_total: usize,
    pair_table: &'a [u8],
    storage: ParamStorage<'a>,
}

impl<'a> CompactWordParams<'a> {
    pub fn from_gsd1(buf: &'a [u8], hdr: &Gsd1Header) -> SudachiResult<Self> {
        let num_pairs = hdr.num_pairs as usize;
        let num_total = hdr.num_total as usize;
        let start = hdr.params_off as usize;
        let pair_bytes = num_pairs * 4;
        if start + pair_bytes > buf.len() {
            return Err(SudachiError::InvalidDataFormat(start, "truncated GSD1 pair_table".into()));
        }
        let pair_table = &buf[start..start + pair_bytes];

        let storage = if (hdr.flags & GSD1_FLAG_PARAMS_ZSTD) != 0 {
            let block_entries = hdr.params_block_entries.max(1) as usize;
            let num_blocks = (num_total + block_entries - 1) / block_entries;
            let end = start + hdr.params_len as usize;
            let rest = buf
                .get(start + pair_bytes..end)
                .ok_or_else(|| SudachiError::InvalidDataFormat(start, "truncated GSD1 zstd params".into()))?;
            let offs_bytes = (num_blocks + 1) * 4;
            if rest.len() < offs_bytes {
                return Err(SudachiError::InvalidDataFormat(start, "truncated GSD1 param offs".into()));
            }
            let block_offs = &rest[..offs_bytes];
            let blocks_data = &rest[offs_bytes..];
            let state = ParamCacheState {
                dctx: ZstdDCtx::new()?,
                scratch: vec![0u8; block_entries * 4],
                blocks: vec![None; num_blocks],
                fifo: VecDeque::with_capacity(PARAM_MAX_CACHED_BLOCKS + 1),
            };
            ParamStorage::ZstdBlocks {
                block_entries,
                num_blocks,
                block_offs,
                blocks_data,
                cache: Mutex::new(state),
            }
        } else {
            let entry_bytes = num_total * 4;
            let end = start + pair_bytes + entry_bytes;
            if end > buf.len() {
                return Err(SudachiError::InvalidDataFormat(start, "truncated GSD1 flat params".into()));
            }
            ParamStorage::Flat(&buf[start + pair_bytes..end])
        };

        Ok(Self {
            num_pairs,
            num_total,
            pair_table,
            storage,
        })
    }

    #[inline]
    fn lookup_pair_cost(&self, idx: usize) -> (usize, i16) {
        match &self.storage {
            ParamStorage::Flat(entries) => {
                let off = idx * 4;
                (read_u16_le(entries, off) as usize, read_i16_le(entries, off + 2))
            }
            ParamStorage::ZstdBlocks {
                block_entries,
                num_blocks,
                block_offs,
                blocks_data,
                cache,
            } => {
                let bid = idx / *block_entries;
                let in_b = idx % *block_entries;
                let mut st_guard = cache.lock().unwrap_or_else(|e| e.into_inner());
                let st = &mut *st_guard;
                if let Some(ref blk) = st.blocks[bid] {
                    let (pid, cost) = blk[in_b];
                    return (pid as usize, cost);
                }
                if bid >= *num_blocks {
                    return (0, 0);
                }
                let o0 = read_u32_le(block_offs, bid * 4) as usize;
                let o1 = read_u32_le(block_offs, (bid + 1) * 4) as usize;
                let cnt = (self.num_total - bid * *block_entries).min(*block_entries);
                let raw_len = cnt * 4;
                if st.scratch.len() < raw_len {
                    st.scratch.resize(raw_len, 0);
                }
                let comp = &blocks_data[o0..o1];
                if st.dctx.decompress(comp, &mut st.scratch[..raw_len], None).is_err() {
                    return (0, 0);
                }
                let p_lo = &st.scratch[0..cnt];
                let p_hi = &st.scratch[cnt..cnt * 2];
                let c_lo = &st.scratch[cnt * 2..cnt * 3];
                let c_hi = &st.scratch[cnt * 3..cnt * 4];
                let mut decoded = Vec::with_capacity(cnt);
                for i in 0..cnt {
                    let pid = (p_lo[i] as u16) | ((p_hi[i] as u16) << 8);
                    let cost = i16::from_le_bytes([c_lo[i], c_hi[i]]);
                    decoded.push((pid, cost));
                }
                let ans = decoded[in_b];
                if st.fifo.len() >= PARAM_MAX_CACHED_BLOCKS {
                    if let Some(evict_b) = st.fifo.pop_front() {
                        st.blocks[evict_b] = None;
                    }
                }
                st.blocks[bid] = Some(decoded.into_boxed_slice());
                st.fifo.push_back(bid);
                (ans.0 as usize, ans.1)
            }
        }
    }

    #[inline]
    pub fn get_params(&self, entry_id: EntryId) -> (i16, i16, i16) {
        let (pair_id, cost) = self.lookup_pair_cost(entry_id.as_raw() as usize);
        let poff = pair_id * 4;
        let left_id = read_i16_le(self.pair_table, poff);
        let right_id = read_i16_le(self.pair_table, poff + 2);
        (left_id, right_id, cost)
    }

    #[inline]
    pub fn get_params_checked(&self, entry_id: EntryId) -> Option<(i16, i16, i16)> {
        let idx = entry_id.as_raw() as usize;
        if idx >= self.num_total {
            return None;
        }
        let (pair_id, cost) = self.lookup_pair_cost(idx);
        if pair_id >= self.num_pairs {
            return None;
        }
        let poff = pair_id * 4;
        let left_id = read_i16_le(self.pair_table, poff);
        let right_id = read_i16_le(self.pair_table, poff + 2);
        Some((left_id, right_id, cost))
    }
}

// ============================================================================
// 3. Compact WordInfos (Columnar Zstd-19 + 32 KB trained dict + JP-Lex)
//    Direct-indexed 256-frame raw-byte cache (~3.2 MB RAM) + single-entry zero-waste decoder!
// ============================================================================

const WI_MAX_CACHED_FRAMES: usize = 256;

struct DecodedWordEntry {
    pos_id: i16,
    headword: String,
    reading: String,
    normalized_form: u32,
    dictionary_form: u32,
    index_form_length: i16,
    c_unit_split: Vec<u32>,
    b_unit_split: Vec<u32>,
    a_unit_split: Vec<u32>,
    word_structure: Vec<u32>,
}

struct WiCacheState {
    dctx: ZstdDCtx,
    scratch: Vec<u8>,
    frames: Vec<Option<Arc<[u8]>>>,
    fifo: VecDeque<usize>,
}

pub struct CompactWordInfos<'a> {
    num_total: u32,
    entries_per_frame: u32,
    frame_count: u32,
    columnar: bool,
    frame_offs: &'a [u8],
    pool: &'a [u8],
    ddict: Option<ZstdDDict>,
    cache: Mutex<WiCacheState>,
}

impl<'a> CompactWordInfos<'a> {
    pub fn from_gsd1(buf: &'a [u8], hdr: &Gsd1Header) -> SudachiResult<Self> {
        let ddict = if hdr.wi_dict_len > 0 {
            let s = hdr.wi_dict_off as usize;
            let e = s + hdr.wi_dict_len as usize;
            let dict_bytes = buf
                .get(s..e)
                .ok_or_else(|| SudachiError::InvalidDataFormat(s, "truncated GSD1 wi_dict".into()))?;
            Some(ZstdDDict::new(dict_bytes)?)
        } else {
            None
        };

        let dir_start = hdr.wi_dir_off as usize;
        let dir_bytes = (hdr.wi_frame_count as usize + 1) * 4;
        let frame_offs = buf
            .get(dir_start..dir_start + dir_bytes)
            .ok_or_else(|| SudachiError::InvalidDataFormat(dir_start, "truncated GSD1 wi_dir".into()))?;

        let pool_start = hdr.wi_pool_off as usize;
        let pool_end = pool_start + hdr.wi_pool_len as usize;
        let pool = buf
            .get(pool_start..pool_end)
            .ok_or_else(|| SudachiError::InvalidDataFormat(pool_start, "truncated GSD1 wi_pool".into()))?;

        let state = WiCacheState {
            dctx: ZstdDCtx::new()?,
            scratch: vec![0u8; 64 * 1024],
            frames: vec![None; hdr.wi_frame_count as usize],
            fifo: VecDeque::with_capacity(WI_MAX_CACHED_FRAMES + 1),
        };

        Ok(Self {
            num_total: hdr.num_total,
            entries_per_frame: hdr.wi_entries_per_frame,
            frame_count: hdr.wi_frame_count,
            columnar: (hdr.flags & GSD1_FLAG_WI_COLUMNAR) != 0,
            frame_offs,
            pool,
            ddict,
            cache: Mutex::new(state),
        })
    }

    fn load_frame_bytes(&self, frame_id: u32) -> SudachiResult<Arc<[u8]>> {
        let fi = frame_id as usize;
        if fi >= self.frame_count as usize {
            return Err(SudachiError::InvalidDataFormat(
                fi,
                "invalid GSD1 wordinfo frame_id".into(),
            ));
        }
        let mut st_guard = self.cache.lock().unwrap_or_else(|e| e.into_inner());
        let st = &mut *st_guard;
        if let Some(ref bytes) = st.frames[fi] {
            return Ok(Arc::clone(bytes));
        }

        let o0 = read_u32_le(self.frame_offs, fi * 4) as usize;
        let o1 = read_u32_le(self.frame_offs, (fi + 1) * 4) as usize;
        let comp = self
            .pool
            .get(o0..o1)
            .ok_or_else(|| SudachiError::InvalidDataFormat(o0, "GSD1 wi frame OOB".into()))?;

        let mut cap = st.scratch.len();
        let dec_len = loop {
            if st.scratch.len() < cap {
                st.scratch.resize(cap, 0);
            }
            match st.dctx.decompress(comp, &mut st.scratch, self.ddict.as_ref()) {
                Ok(n) => break n,
                Err(e) => {
                    if cap >= 2 * 1024 * 1024 {
                        return Err(e);
                    }
                    cap *= 2;
                }
            }
        };

        let arc: Arc<[u8]> = Arc::from(&st.scratch[..dec_len]);
        if st.fifo.len() >= WI_MAX_CACHED_FRAMES {
            if let Some(evict_fi) = st.fifo.pop_front() {
                st.frames[evict_fi] = None;
            }
        }
        st.frames[fi] = Some(Arc::clone(&arc));
        st.fifo.push_back(fi);
        Ok(arc)
    }

    pub fn get_word_info(&self, word_id: WordId, _subset: InfoSubset) -> SudachiResult<WordInfo> {
        let eid = word_id.entry().as_raw();
        if eid >= self.num_total {
            return Err(SudachiError::InvalidWordId(word_id));
        }
        let frame_id = eid / self.entries_per_frame;
        let in_frame = (eid % self.entries_per_frame) as usize;
        let base_eid = frame_id * self.entries_per_frame;
        let count = (self.num_total - base_eid).min(self.entries_per_frame) as usize;
        let raw_bytes = self.load_frame_bytes(frame_id)?;
        let entry = if self.columnar {
            decode_wi_single_columnar(&raw_bytes, base_eid, count, in_frame)?
        } else {
            decode_wi_single_row(&raw_bytes, base_eid, count, in_frame)?
        };

        let raw = WordInfoRawData {
            pos_id: entry.pos_id,
            headword_strptr: Default::default(),
            reading_form_strptr: Default::default(),
            normalized_form: WordId::from_parts(DictId::SYSTEM, EntryId::new(entry.normalized_form))
                .as_raw(),
            dictionary_form: WordId::from_parts(DictId::SYSTEM, EntryId::new(entry.dictionary_form))
                .as_raw(),
            index_form_length: entry.index_form_length,
            c_unit_split_length: entry.c_unit_split.len() as i8,
            b_unit_split_length: entry.b_unit_split.len() as i8,
            a_unit_split_length: entry.a_unit_split.len() as i8,
            word_structure_length: entry.word_structure.len() as i8,
            synonym_group_ids_length: 0,
            user_data_flag: 0,
            c_unit_split: entry.c_unit_split,
            b_unit_split: entry.b_unit_split,
            a_unit_split: entry.a_unit_split,
            word_structure: entry.word_structure,
            synonym_group_ids: Vec::new(),
            user_data: String::new(),
        };
        Ok(WordInfo::new_with_headword_reading(
            WordInfoData::from_resolved(raw),
            word_id,
            entry.headword,
            entry.reading,
        ))
    }
}

#[inline]
fn skip_varint(buf: &[u8], pos: &mut usize) -> SudachiResult<()> {
    loop {
        if *pos >= buf.len() {
            return Err(SudachiError::InvalidDataFormat(*pos, "truncated skip_varint".into()));
        }
        let b = buf[*pos];
        *pos += 1;
        if (b & 0x80) == 0 {
            return Ok(());
        }
    }
}

/// Zero-waste single-entry decoder for a 5-stream columnar WordInfo frame: allocates ONLY the requested entry!
fn decode_wi_single_columnar(
    buf: &[u8],
    base_eid: u32,
    count: usize,
    target: usize,
) -> SudachiResult<DecodedWordEntry> {
    if count > buf.len() || target >= count {
        return Err(SudachiError::InvalidDataFormat(0, "bad columnar WI target".into()));
    }
    let flags_col = &buf[..count];
    let mut pos = count;

    // Stream 2: pos_id zigzag deltas (decode up to target, skip rest)
    let mut cur_pos: i32 = 0;
    let mut target_pos_id: i16 = 0;
    for i in 0..count {
        if i <= target {
            cur_pos += zigzag_decode_i32(read_varint_u32(buf, &mut pos)?);
            if i == target {
                target_pos_id = cur_pos as i16;
            }
        } else {
            skip_varint(buf, &mut pos)?;
        }
    }

    // Stream 3: headword suffix lens[count] + headword JP-Lex bytes
    let hw_lens_start = pos;
    let mut hw_total_bytes = 0usize;
    for _ in 0..count {
        hw_total_bytes += read_varint_u32(buf, &mut pos)? as usize;
    }
    let hw_data_start = pos;
    if hw_data_start + hw_total_bytes > buf.len() {
        return Err(SudachiError::InvalidDataFormat(hw_data_start, "bad columnar hw data".into()));
    }
    // Reconstruct ONLY the byte prefix chain up to `target` (stack-like single Vec<u8> reuse, 1 String alloc!)
    let mut lp = hw_lens_start;
    let mut dp = hw_data_start;
    let mut hw_jp: Vec<u8> = Vec::with_capacity(32);
    for i in 0..=target {
        let lcp = ((flags_col[i] >> 5) & 0x07) as usize;
        let slen = read_varint_u32(buf, &mut lp)? as usize;
        if lcp > hw_jp.len() || dp + slen > hw_data_start + hw_total_bytes {
            return Err(SudachiError::InvalidDataFormat(dp, "bad columnar hw lcp".into()));
        }
        hw_jp.truncate(lcp);
        hw_jp.extend_from_slice(&buf[dp..dp + slen]);
        dp += slen;
    }
    let headword = jp_lex_decode(&hw_jp)?;
    pos = hw_data_start + hw_total_bytes;

    // Stream 4: reading lens + reading JP-Lex bytes
    let mut rd_skip_bytes = 0usize;
    let mut target_rd_len = 0usize;
    let mut rd_total_bytes = 0usize;
    for i in 0..count {
        if (flags_col[i] & 0x01) != 0 {
            let rlen = read_varint_u32(buf, &mut pos)? as usize;
            if i < target {
                rd_skip_bytes += rlen;
            } else if i == target {
                target_rd_len = rlen;
            }
            rd_total_bytes += rlen;
        }
    }
    let rd_data_start = pos;
    if rd_data_start + rd_total_bytes > buf.len() {
        return Err(SudachiError::InvalidDataFormat(rd_data_start, "bad columnar rd data".into()));
    }
    let reading = if (flags_col[target] & 0x01) != 0 {
        let rs = rd_data_start + rd_skip_bytes;
        jp_lex_decode(&buf[rs..rs + target_rd_len])?
    } else {
        hiragana_to_katakana(&headword)
    };
    pos = rd_data_start + rd_total_bytes;

    // Stream 5: skip entries 0..target in refs_col, then decode ONLY `target`
    let skip_vec = |buf: &[u8], pos: &mut usize| -> SudachiResult<()> {
        let len = read_varint_u32(buf, pos)? as usize;
        for _ in 0..len {
            skip_varint(buf, pos)?;
        }
        Ok(())
    };
    for i in 0..target {
        let f = flags_col[i];
        if (f & 0x02) != 0 { skip_varint(buf, &mut pos)?; }
        if (f & 0x04) != 0 { skip_varint(buf, &mut pos)?; }
        if (f & 0x08) != 0 {
            if pos >= buf.len() {
                return Err(SudachiError::InvalidDataFormat(pos, "truncated sf".into()));
            }
            let sf = buf[pos];
            pos += 1;
            if (sf & 0x03) == 1 { skip_vec(buf, &mut pos)?; }
            if ((sf >> 2) & 0x03) == 2 { skip_vec(buf, &mut pos)?; }
            if ((sf >> 4) & 0x03) == 2 { skip_vec(buf, &mut pos)?; }
            if ((sf >> 6) & 0x03) == 2 { skip_vec(buf, &mut pos)?; }
        }
        if (f & 0x10) != 0 { skip_varint(buf, &mut pos)?; }
    }

    let cur_eid = base_eid + target as u32;
    let flags = flags_col[target];
    let normalized_form = if (flags & 0x02) != 0 {
        let delta = zigzag_decode_i32(read_varint_u32(buf, &mut pos)?);
        (cur_eid as i64 + delta as i64) as u32
    } else {
        cur_eid
    };
    let dictionary_form = if (flags & 0x04) != 0 {
        let delta = zigzag_decode_i32(read_varint_u32(buf, &mut pos)?);
        (cur_eid as i64 + delta as i64) as u32
    } else {
        cur_eid
    };
    let read_vec = |buf: &[u8], pos: &mut usize| -> SudachiResult<Vec<u32>> {
        let len = read_varint_u32(buf, pos)? as usize;
        let mut v = Vec::with_capacity(len);
        for _ in 0..len {
            v.push(read_varint_u32(buf, pos)?);
        }
        Ok(v)
    };
    let (c_unit_split, b_unit_split, a_unit_split, word_structure) = if (flags & 0x08) != 0 {
        let sf = buf[pos];
        pos += 1;
        let c_mode = sf & 0x03;
        let b_mode = (sf >> 2) & 0x03;
        let a_mode = (sf >> 4) & 0x03;
        let ws_mode = (sf >> 6) & 0x03;
        let c = if c_mode == 1 { read_vec(buf, &mut pos)? } else { Vec::new() };
        let b = match b_mode { 0 => Vec::new(), 1 => c.clone(), _ => read_vec(buf, &mut pos)? };
        let a = match a_mode { 0 => Vec::new(), 1 => b.clone(), _ => read_vec(buf, &mut pos)? };
        let ws = match ws_mode { 0 => Vec::new(), 1 => a.clone(), _ => read_vec(buf, &mut pos)? };
        (c, b, a, ws)
    } else {
        (Vec::new(), Vec::new(), Vec::new(), Vec::new())
    };
    let index_form_length = if (flags & 0x10) != 0 {
        read_varint_u32(buf, &mut pos)? as i16
    } else {
        headword.len() as i16
    };

    Ok(DecodedWordEntry {
        pos_id: target_pos_id,
        headword,
        reading,
        normalized_form,
        dictionary_form,
        index_form_length,
        c_unit_split,
        b_unit_split,
        a_unit_split,
        word_structure,
    })
}

fn decode_wi_single_row(
    buf: &[u8],
    base_eid: u32,
    count: usize,
    target: usize,
) -> SudachiResult<DecodedWordEntry> {
    let mut pos = 0usize;
    let mut hw_jp: Vec<u8> = Vec::with_capacity(32);

    for i in 0..=target {
        if i >= count || pos >= buf.len() {
            return Err(SudachiError::InvalidDataFormat(pos, "truncated WI row".into()));
        }
        let flags = buf[pos];
        pos += 1;
        let pos_id = read_varint_u32(buf, &mut pos)? as i16;
        let lcp = ((flags >> 5) & 0x07) as usize;
        let hw_suf_len = read_varint_u32(buf, &mut pos)? as usize;
        if pos + hw_suf_len > buf.len() || lcp > hw_jp.len() {
            return Err(SudachiError::InvalidDataFormat(pos, "bad WI hw slice".into()));
        }
        hw_jp.truncate(lcp);
        hw_jp.extend_from_slice(&buf[pos..pos + hw_suf_len]);
        pos += hw_suf_len;

        let rd_slice = if (flags & 0x01) != 0 {
            let rd_len = read_varint_u32(buf, &mut pos)? as usize;
            let s = &buf[pos..pos + rd_len];
            pos += rd_len;
            Some(s)
        } else {
            None
        };

        let cur_eid = base_eid + i as u32;
        let normalized_form = if (flags & 0x02) != 0 {
            let delta = zigzag_decode_i32(read_varint_u32(buf, &mut pos)?);
            (cur_eid as i64 + delta as i64) as u32
        } else {
            cur_eid
        };
        let dictionary_form = if (flags & 0x04) != 0 {
            let delta = zigzag_decode_i32(read_varint_u32(buf, &mut pos)?);
            (cur_eid as i64 + delta as i64) as u32
        } else {
            cur_eid
        };

        let read_vec = |buf: &[u8], pos: &mut usize| -> SudachiResult<Vec<u32>> {
            let len = read_varint_u32(buf, pos)? as usize;
            let mut v = Vec::with_capacity(len);
            for _ in 0..len {
                v.push(read_varint_u32(buf, pos)?);
            }
            Ok(v)
        };
        let (c, b, a, ws) = if (flags & 0x08) != 0 {
            let sf = buf[pos];
            pos += 1;
            let c_mode = sf & 0x03;
            let b_mode = (sf >> 2) & 0x03;
            let a_mode = (sf >> 4) & 0x03;
            let ws_mode = (sf >> 6) & 0x03;
            let c = if c_mode == 1 { read_vec(buf, &mut pos)? } else { Vec::new() };
            let b = match b_mode { 0 => Vec::new(), 1 => c.clone(), _ => read_vec(buf, &mut pos)? };
            let a = match a_mode { 0 => Vec::new(), 1 => b.clone(), _ => read_vec(buf, &mut pos)? };
            let ws = match ws_mode { 0 => Vec::new(), 1 => a.clone(), _ => read_vec(buf, &mut pos)? };
            (c, b, a, ws)
        } else {
            (Vec::new(), Vec::new(), Vec::new(), Vec::new())
        };
        let idx_len = if (flags & 0x10) != 0 {
            Some(read_varint_u32(buf, &mut pos)? as i16)
        } else {
            None
        };

        if i == target {
            let headword = jp_lex_decode(&hw_jp)?;
            let reading = match rd_slice {
                Some(s) => jp_lex_decode(s)?,
                None => hiragana_to_katakana(&headword),
            };
            let index_form_length = idx_len.unwrap_or(headword.len() as i16);
            return Ok(DecodedWordEntry {
                pos_id,
                headword,
                reading,
                normalized_form,
                dictionary_form,
                index_form_length,
                c_unit_split: c,
                b_unit_split: b,
                a_unit_split: a,
                word_structure: ws,
            });
        }
    }
    unreachable!()
}

// ============================================================================
// 4. Compact JP-Lex Trie + Inline Contiguous EntryId Ranges (0 B WordPointers)
// ============================================================================

#[inline]
pub fn decode_trie_range(val: u32) -> (u32, u32) {
    if (val & (1 << 30)) == 0 {
        (val, 1)
    } else {
        let start = val & 0x000F_FFFF;
        let count = ((val >> 20) & 0x3FF) + 2;
        (start, count)
    }
}

pub struct CompactLexicon<'a> {
    pub lex_id: u8,
    pub trie: Trie<'a>,
    pub params: CompactWordParams<'a>,
    pub infos: CompactWordInfos<'a>,
    pub num_total: u32,
}

impl<'a> CompactLexicon<'a> {
    pub fn from_gsd1(buf: &'a [u8], hdr: &Gsd1Header) -> SudachiResult<Self> {
        let ts = hdr.trie_off as usize;
        let te = ts + hdr.trie_len as usize;
        let trie_bytes = buf
            .get(ts..te)
            .ok_or_else(|| SudachiError::InvalidDataFormat(ts, "truncated GSD1 trie".into()))?;
        let trie = Trie::from_bytes(trie_bytes);
        let params = CompactWordParams::from_gsd1(buf, hdr)?;
        let infos = CompactWordInfos::from_gsd1(buf, hdr)?;
        Ok(Self {
            lex_id: 0,
            trie,
            params,
            infos,
            num_total: hdr.num_total,
        })
    }

    #[inline]
    pub fn lookup_each<F: FnMut(WordId, usize)>(&self, input: &[u8], offset: usize, mut emit: F) {
        let Some(slice) = input.get(offset..) else { return };
        let Ok(s) = std::str::from_utf8(slice) else { return };
        let mut node_pos = self.trie.root_pos();
        let mut enc = [0u8; 8];
        for (rel_idx, ch) in s.char_indices() {
            let n = jp_lex_encode_char_trie(ch, &mut enc);
            let mut matched_val: Option<u32> = None;
            for (bi, &k) in enc[..n].iter().enumerate() {
                match self.trie.step_byte(k, &mut node_pos) {
                    None => return,
                    Some(v) => {
                        if bi + 1 == n {
                            matched_val = v;
                        }
                    }
                }
            }
            if let Some(val) = matched_val {
                let end = offset + rel_idx + ch.len_utf8();
                let (start_eid, count) = decode_trie_range(val);
                for eid in start_eid..start_eid + count {
                    emit(WordId::new(self.lex_id, eid), end);
                }
            }
        }
    }

    #[inline]
    pub fn lookup_prefix_ends_vec(&self, input: &[u8], offset: usize) -> Vec<usize> {
        let mut ends = Vec::new();
        let Some(slice) = input.get(offset..) else { return ends };
        let Ok(s) = std::str::from_utf8(slice) else { return ends };
        let mut node_pos = self.trie.root_pos();
        let mut enc = [0u8; 8];
        for (rel_idx, ch) in s.char_indices() {
            let n = jp_lex_encode_char_trie(ch, &mut enc);
            let mut matched = false;
            for (bi, &k) in enc[..n].iter().enumerate() {
                match self.trie.step_byte(k, &mut node_pos) {
                    None => return ends,
                    Some(v) => {
                        if bi + 1 == n && v.is_some() {
                            matched = true;
                        }
                    }
                }
            }
            if matched {
                ends.push(offset + rel_idx + ch.len_utf8());
            }
        }
        ends
    }
}

// ============================================================================
// 5. POS Table Decoder (Zstd-compressed UTF-8 POS list)
// ============================================================================

pub fn load_gsd1_pos_list(buf: &[u8], hdr: &Gsd1Header) -> SudachiResult<PosList> {
    let s = hdr.pos_off as usize;
    let e = s + hdr.pos_len as usize;
    let comp = buf
        .get(s..e)
        .ok_or_else(|| SudachiError::InvalidDataFormat(s, "truncated GSD1 POS".into()))?;
    if comp.len() < 4 {
        return Err(SudachiError::InvalidDataFormat(s, "short GSD1 POS".into()));
    }
    let raw_len = read_u32_le(comp, 0) as usize;
    let mut raw = vec![0u8; raw_len];
    let mut dctx = ZstdDCtx::new()?;
    let n = dctx.decompress(&comp[4..], &mut raw, None)?;
    raw.truncate(n);

    let mut pos_list = PosList::default();
    let mut p = 0usize;
    let num_pos = hdr.num_pos as usize;
    for _ in 0..num_pos {
        let mut comps = Vec::with_capacity(POS_DEPTH);
        for _ in 0..POS_DEPTH {
            let slen = read_varint_u32(&raw, &mut p)? as usize;
            if p + slen > raw.len() {
                return Err(SudachiError::InvalidDataFormat(p, "truncated GSD1 POS string".into()));
            }
            let st = std::str::from_utf8(&raw[p..p + slen])
                .map_err(|_| SudachiError::InvalidDataFormat(p, "invalid UTF-8 in GSD1 POS".into()))?;
            comps.push(st.to_owned());
            p += slen;
        }
        pos_list.push(comps);
    }
    Ok(pos_list)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jp_lex_roundtrip_all_ranges() {
        let samples = [
            "食べさせられなかった",
            "コンピューターでインターネット",
            "田中さんと山田太郎は東京に住んでいる",
            "Hello 123 !? 〜ー・々〇",
            "𠮷野家😀",
            "一丁七万丈三上下不与",
        ];
        for s in samples {
            let mut buf = Vec::new();
            let mut tmp = [0u8; 4];
            for ch in s.chars() {
                let n = jp_lex_encode_char(ch, &mut tmp);
                buf.extend_from_slice(&tmp[..n]);
            }
            let dec = jp_lex_decode(&buf).unwrap();
            assert_eq!(dec, s);
        }
    }
}
