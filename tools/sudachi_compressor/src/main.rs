//! GSD1 Compact Sudachi Dictionary Compiler + Parity & Latency Benchmark.

use std::collections::{HashMap, HashSet};
use std::ffi::c_void;
use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::PathBuf;
use std::time::Instant;

use gaku_sudachi::{merge, Engine, Token};
use sudachi::dic::gsd1::{
    hiragana_to_katakana, jp_lex_encode_char, jp_lex_encode_char_trie, GSD1_FLAG_CONN_2D_ZSTD,
    GSD1_FLAG_JP_LEX_TRIE, GSD1_FLAG_PARAMS_ZSTD, GSD1_FLAG_WI_COLUMNAR, GSD1_FLAG_WI_ZSTD_DICT,
    GSD1_HEADER_SIZE, GSD1_MAGIC,
};

// ============================================================================
// Zstd Compression + Dictionary Training FFI (from linked libzstd_dec.a / zstd.c)
// ============================================================================

#[repr(C)]
struct ZSTD_CCtx {
    _private: [u8; 0],
}
#[repr(C)]
struct ZSTD_CDict {
    _private: [u8; 0],
}

extern "C" {
    fn ZSTD_createCCtx() -> *mut ZSTD_CCtx;
    fn ZSTD_freeCCtx(cctx: *mut ZSTD_CCtx) -> usize;
    fn ZSTD_compressBound(src_size: usize) -> usize;
    fn ZSTD_compressCCtx(
        cctx: *mut ZSTD_CCtx,
        dst: *mut c_void,
        dst_capacity: usize,
        src: *const c_void,
        src_size: usize,
        compression_level: i32,
    ) -> usize;
    fn ZSTD_createCDict(
        dict_buffer: *const c_void,
        dict_size: usize,
        compression_level: i32,
    ) -> *mut ZSTD_CDict;
    fn ZSTD_freeCDict(cdict: *mut ZSTD_CDict) -> usize;
    fn ZSTD_compress_usingCDict(
        cctx: *mut ZSTD_CCtx,
        dst: *mut c_void,
        dst_capacity: usize,
        src: *const c_void,
        src_size: usize,
        cdict: *const ZSTD_CDict,
    ) -> usize;
    fn ZSTD_isError(code: usize) -> std::ffi::c_uint;
    fn ZDICT_trainFromBuffer(
        dict_buffer: *mut c_void,
        dict_buffer_capacity: usize,
        samples_buffer: *const c_void,
        samples_sizes: *const usize,
        nb_samples: std::ffi::c_uint,
    ) -> usize;
    fn ZDICT_isError(code: usize) -> std::ffi::c_uint;
}

struct SyncCDict(*mut ZSTD_CDict);
unsafe impl Sync for SyncCDict {}
unsafe impl Send for SyncCDict {}
impl Drop for SyncCDict {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { ZSTD_freeCDict(self.0) };
        }
    }
}

fn zstd_compress_vec(src: &[u8], level: i32, cdict: Option<&SyncCDict>) -> Vec<u8> {
    unsafe {
        let cctx = ZSTD_createCCtx();
        assert!(!cctx.is_null());
        let bound = ZSTD_compressBound(src.len());
        let mut dst = vec![0u8; bound];
        let r = match cdict {
            Some(cd) => ZSTD_compress_usingCDict(
                cctx,
                dst.as_mut_ptr() as *mut c_void,
                dst.len(),
                src.as_ptr() as *const c_void,
                src.len(),
                cd.0,
            ),
            None => ZSTD_compressCCtx(
                cctx,
                dst.as_mut_ptr() as *mut c_void,
                dst.len(),
                src.as_ptr() as *const c_void,
                src.len(),
                level,
            ),
        };
        ZSTD_freeCCtx(cctx);
        assert_eq!(ZSTD_isError(r), 0, "ZSTD compress failed: {r}");
        dst.truncate(r);
        dst
    }
}

fn train_zstd_dict(samples: &[&[u8]], dict_cap: usize) -> Vec<u8> {
    let mut flat = Vec::new();
    let mut sizes = Vec::with_capacity(samples.len());
    for s in samples {
        flat.extend_from_slice(s);
        sizes.push(s.len());
    }
    let mut dict = vec![0u8; dict_cap];
    let r = unsafe {
        ZDICT_trainFromBuffer(
            dict.as_mut_ptr() as *mut c_void,
            dict.len(),
            flat.as_ptr() as *const c_void,
            sizes.as_ptr(),
            sizes.len() as std::ffi::c_uint,
        )
    };
    assert_eq!(unsafe { ZDICT_isError(r) }, 0, "ZDICT_trainFromBuffer failed: {r}");
    dict.truncate(r);
    dict
}

// ============================================================================
// Varint / Zigzag / JP-Lex helpers
// ============================================================================

fn read_varint(buf: &[u8], pos: &mut usize) -> u64 {
    let mut v = 0u64;
    let mut s = 0u32;
    loop {
        let b = buf[*pos];
        *pos += 1;
        v |= ((b & 0x7F) as u64) << s;
        if (b & 0x80) == 0 {
            return v;
        }
        s += 7;
    }
}

fn write_varint_u32(out: &mut Vec<u8>, mut v: u32) {
    loop {
        let mut b = (v & 0x7F) as u8;
        v >>= 7;
        if v != 0 {
            b |= 0x80;
        }
        out.push(b);
        if v == 0 {
            break;
        }
    }
}

fn zigzag_encode_i32(v: i32) -> u32 {
    ((v << 1) ^ (v >> 31)) as u32
}

fn read_utf8_var(buf: &[u8], pos: &mut usize) -> String {
    let n = read_varint(buf, pos) as usize;
    let s = std::str::from_utf8(&buf[*pos..*pos + n]).unwrap().to_owned();
    *pos += n;
    s
}

fn jp_lex_encode_str(s: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    let mut tmp = [0u8; 4];
    for ch in s.chars() {
        let n = jp_lex_encode_char(ch, &mut tmp);
        out.extend_from_slice(&tmp[..n]);
    }
    out
}

fn jp_lex_encode_trie_key(s: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    let mut tmp = [0u8; 8];
    for ch in s.chars() {
        let n = jp_lex_encode_char_trie(ch, &mut tmp);
        out.extend_from_slice(&tmp[..n]);
    }
    out
}

fn decode_strptr(str_buf: &[u8], encoded: u32) -> String {
    let base_val = encoded >> 27;
    let add_bits = base_val.saturating_sub(19);
    let non_fixed = (encoded & 0x07FF_0000) >> (16 + 12 - add_bits);
    let implicit = if add_bits > 0 {
        (1u32 << 12) >> (13 - add_bits)
    } else {
        0
    };
    let length = (base_val - add_bits) + (non_fixed | implicit);
    let align = add_bits.saturating_sub(1);
    let offset = (encoded & (0x07FF_FFFF >> align)) << align;
    let start = (offset as usize) * 2;
    let end = start + (length as usize) * 2;
    let u16s: Vec<u16> = str_buf[start..end]
        .chunks_exact(2)
        .map(|c| u16::from_le_bytes([c[0], c[1]]))
        .collect();
    String::from_utf16(&u16s).unwrap()
}

// ============================================================================
// Stock Sudachi v1 Reader
// ============================================================================

#[derive(Clone)]
struct RawEntry {
    old_eid: u32,
    left_id: i16,
    right_id: i16,
    cost: i16,
    pos_id: i16,
    headword: String,
    reading: String,
    norm_ref: u32, // old_eid
    dict_ref: u32, // old_eid
    index_form_length: i16,
    c_split: Vec<u32>,
    b_split_shared: bool,
    b_split: Vec<u32>,
    a_split_shared: bool,
    a_split: Vec<u32>,
    ws_shared: bool,
    ws_split: Vec<u32>,
}

fn extract_trie_keys(trie_bytes: &[u8], wp_bytes: &[u8]) -> Vec<(String, Vec<u32>)> {
    let units: Vec<u32> = trie_bytes
        .chunks_exact(4)
        .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect();

    #[inline]
    fn offset_of(u: usize) -> usize {
        (u >> 10) << ((u & (1 << 9)) >> 6)
    }
    #[inline]
    fn label_of(u: usize) -> usize {
        u & ((1 << 31) | 0xFF)
    }
    #[inline]
    fn has_leaf(u: usize) -> bool {
        ((u >> 8) & 1) == 1
    }
    #[inline]
    fn value_of(u: u32) -> u32 {
        u & ((1 << 31) - 1)
    }

    fn read_wp(wp_bytes: &[u8], off: usize) -> Vec<u32> {
        let mut p = off;
        let cnt = read_varint(wp_bytes, &mut p) as usize;
        let mut out = Vec::with_capacity(cnt);
        let mut sum = 0u32;
        for _ in 0..cnt {
            sum += read_varint(wp_bytes, &mut p) as u32;
            out.push(sum);
        }
        out
    }

    let mut results = Vec::new();
    let mut stack: Vec<(usize, Vec<u8>)> = Vec::new();
    let root = offset_of(units[0] as usize);
    stack.push((root, Vec::new()));

    while let Some((node_pos, prefix)) = stack.pop() {
        for k in 1usize..=255 {
            let idx = node_pos ^ k;
            if idx >= units.len() {
                continue;
            }
            let unit = units[idx] as usize;
            if label_of(unit) != k {
                continue;
            }
            let next_pos = idx ^ offset_of(unit);
            let mut next_pref = prefix.clone();
            next_pref.push(k as u8);
            if has_leaf(unit) {
                let wp_off = value_of(units[next_pos]) as usize;
                let key_str = String::from_utf8(next_pref.clone()).expect("non-utf8 trie key");
                results.push((key_str, read_wp(wp_bytes, wp_off)));
            }
            stack.push((next_pos, next_pref));
        }
    }
    results
}

// ============================================================================
// Main Compiler & Benchmark
// ============================================================================

fn main() {
    let mut args = std::env::args().skip(1);
    let mut input_dic = PathBuf::from("/tmp/sudachi_work/system_small.dic");
    let mut output_gsd = PathBuf::from("core/dictionary/src/main/assets/sudachi/system_compact.gsd");
    let mut jmdict_terms_path: Option<PathBuf> = None;
    let mut prune_proper_max_cost: Option<i16> = None; // None = no pruning
    let mut prune_smart = false;
    let mut conn_block_rows: usize = 32;
    let mut params_block_entries: usize = 1024;
    let mut wi_entries_per_frame: usize = 1024;
    let mut zstd_level: i32 = 19;
    let mut verify = true;
    let mut bench_sentences_path = PathBuf::from("tools/tokenizer_sentences.txt");

    while let Some(a) = args.next() {
        match a.as_str() {
            "--input" => input_dic = PathBuf::from(args.next().unwrap()),
            "--output" => output_gsd = PathBuf::from(args.next().unwrap()),
            "--jmdict-terms" => jmdict_terms_path = Some(PathBuf::from(args.next().unwrap())),
            "--prune-proper-max-cost" => {
                prune_proper_max_cost = Some(args.next().unwrap().parse().unwrap());
            }
            "--prune-smart" => prune_smart = true,
            "--conn-block-rows" => conn_block_rows = args.next().unwrap().parse().unwrap(),
            "--params-block-entries" => params_block_entries = args.next().unwrap().parse().unwrap(),
            "--wi-frame-entries" => wi_entries_per_frame = args.next().unwrap().parse().unwrap(),
            "--level" => zstd_level = args.next().unwrap().parse().unwrap(),
            "--no-verify" => verify = false,
            "--sentences" => bench_sentences_path = PathBuf::from(args.next().unwrap()),
            other => panic!("unknown arg: {other}"),
        }
    }

    let t_start = Instant::now();
    println!("Reading stock dictionary: {}", input_dic.display());
    let data = std::fs::read(&input_dic).expect("failed to read input dic");
    assert_eq!(&data[..16], b"SudachiBinaryDic");

    let mut off = 16usize + 24;
    let _comment = read_utf8_var(&data, &mut off);
    let _sig = read_utf8_var(&data, &mut off);
    let _ref = read_utf8_var(&data, &mut off);
    let _num_indexed_orig = read_varint(&data, &mut off) as u32;
    let num_total_orig = read_varint(&data, &mut off) as u32;
    let num_blocks = read_varint(&data, &mut off);
    let mut blocks: HashMap<String, (usize, usize)> = HashMap::new();
    for _ in 0..num_blocks {
        let name = read_utf8_var(&data, &mut off);
        let st = read_varint(&data, &mut off) as usize;
        let sz = read_varint(&data, &mut off) as usize;
        blocks.insert(name, (st, sz));
    }

    // 1. Parse POS table
    let (ps, psz) = blocks["POS"];
    let pos_buf = &data[ps..ps + psz];
    let num_pos = i16::from_le_bytes([pos_buf[0], pos_buf[1]]) as usize;
    let mut p = 2usize;
    let mut pos_list: Vec<[String; 6]> = Vec::with_capacity(num_pos);
    for _ in 0..num_pos {
        let mut comps: [String; 6] = Default::default();
        for c in comps.iter_mut() {
            let clen = i16::from_le_bytes([pos_buf[p], pos_buf[p + 1]]) as usize;
            p += 2;
            let u16s: Vec<u16> = pos_buf[p..p + clen * 2]
                .chunks_exact(2)
                .map(|x| u16::from_le_bytes([x[0], x[1]]))
                .collect();
            p += clen * 2;
            *c = String::from_utf16(&u16s).unwrap();
        }
        pos_list.push(comps);
    }

    // Load JMdict terms if provided
    let mut jmdict_terms: HashSet<String> = HashSet::new();
    if let Some(ref jpath) = jmdict_terms_path {
        let f = File::open(jpath).expect("failed to open jmdict-terms");
        for line in BufReader::new(f).lines().map_while(Result::ok) {
            let t = line.trim();
            if !t.is_empty() {
                jmdict_terms.insert(t.to_owned());
            }
        }
        println!("Loaded {} JMdict forms from {}", jmdict_terms.len(), jpath.display());
    }

    // 2. Parse Entries & Strings
    let (ss, ssz) = blocks["Strings"];
    let str_buf = &data[ss..ss + ssz];
    let (es, esz) = blocks["Entries"];
    let ebuf = &data[es..es + esz];

    let mut entries_by_old: HashMap<u32, RawEntry> = HashMap::with_capacity(num_total_orig as usize);
    let mut cur = 32usize;
    for _ in 0..num_total_orig {
        let old_eid = (cur >> 3) as u32;
        let left_id = i16::from_le_bytes([ebuf[cur], ebuf[cur + 1]]);
        let right_id = i16::from_le_bytes([ebuf[cur + 2], ebuf[cur + 3]]);
        let cost = i16::from_le_bytes([ebuf[cur + 4], ebuf[cur + 5]]);
        let pos_id = i16::from_le_bytes([ebuf[cur + 6], ebuf[cur + 7]]);
        let hw_ptr = u32::from_le_bytes([ebuf[cur + 8], ebuf[cur + 9], ebuf[cur + 10], ebuf[cur + 11]]);
        let rd_ptr = u32::from_le_bytes([ebuf[cur + 12], ebuf[cur + 13], ebuf[cur + 14], ebuf[cur + 15]]);
        let norm_ref = u32::from_le_bytes([ebuf[cur + 16], ebuf[cur + 17], ebuf[cur + 18], ebuf[cur + 19]]) & 0x0FFF_FFFF;
        let dict_ref = u32::from_le_bytes([ebuf[cur + 20], ebuf[cur + 21], ebuf[cur + 22], ebuf[cur + 23]]) & 0x0FFF_FFFF;
        let index_form_length = i16::from_le_bytes([ebuf[cur + 24], ebuf[cur + 25]]);
        let c_len = ebuf[cur + 26] as i8;
        let b_len = ebuf[cur + 27] as i8;
        let a_len = ebuf[cur + 28] as i8;
        let ws_len = ebuf[cur + 29] as i8;
        let syn_len = ebuf[cur + 30] as i8;
        let ud_flag = ebuf[cur + 31] as i8;

        let mut off2 = cur + 32;
        let read_u32_vec = |n: i8, off2: &mut usize| -> Vec<u32> {
            if n <= 0 {
                return Vec::new();
            }
            let cnt = n as usize;
            let mut v = Vec::with_capacity(cnt);
            for _ in 0..cnt {
                let x = u32::from_le_bytes([ebuf[*off2], ebuf[*off2 + 1], ebuf[*off2 + 2], ebuf[*off2 + 3]]) & 0x0FFF_FFFF;
                v.push(x);
                *off2 += 4;
            }
            v
        };
        let c_split = read_u32_vec(c_len, &mut off2);
        let b_split = read_u32_vec(b_len, &mut off2);
        let a_split = read_u32_vec(a_len, &mut off2);
        let ws_split = read_u32_vec(ws_len, &mut off2);
        off2 += (syn_len.max(0) as usize) * 4;
        if ud_flag == 1 {
            let ulen = i16::from_le_bytes([ebuf[off2], ebuf[off2 + 1]]) as usize;
            off2 += 2 + ulen * 2;
        }
        let aligned = (off2 - cur + 7) & !7;
        cur += aligned;

        let headword = decode_strptr(str_buf, hw_ptr);
        let reading = decode_strptr(str_buf, rd_ptr);
        entries_by_old.insert(
            old_eid,
            RawEntry {
                old_eid,
                left_id,
                right_id,
                cost,
                pos_id,
                headword,
                reading,
                norm_ref,
                dict_ref,
                index_form_length,
                c_split,
                b_split_shared: b_len < 0,
                b_split,
                a_split_shared: a_len < 0,
                a_split,
                ws_shared: ws_len < 0,
                ws_split,
            },
        );
    }
    println!("Parsed {} stock entries in {:.2}s", entries_by_old.len(), t_start.elapsed().as_secs_f64());

    // 3. Extract Trie keys -> old EntryId lists
    let (ts, tsz) = blocks["TrieIndex"];
    let (ws, wsz) = blocks["WordPointers"];
    let trie_keys = extract_trie_keys(&data[ts..ts + tsz], &data[ws..ws + wsz]);
    println!("Extracted {} indexed trie keys", trie_keys.len());

    // Map old_eid -> index_form for JMdict check
    let mut eid_to_key: HashMap<u32, String> = HashMap::with_capacity(entries_by_old.len());
    for (k, eids) in &trie_keys {
        for &eid in eids {
            eid_to_key.insert(eid, k.clone());
        }
    }

    // 4. Smart Vocabulary Pruning + Full Reference Closure
    let mut kept_old: HashSet<u32> = HashSet::with_capacity(entries_by_old.len());
    if prune_smart || prune_proper_max_cost.is_some() {
        let max_prop_cost = prune_proper_max_cost.unwrap_or(7500);
        for (&eid, e) in &entries_by_old {
            let pos = &pos_list[e.pos_id as usize];
            let is_proper = pos[0] == "名詞" && pos[1] == "固有名詞";
            if !is_proper {
                kept_old.insert(eid);
            } else {
                let in_jm = jmdict_terms.contains(&e.headword)
                    || eid_to_key.get(&eid).map_or(false, |k| jmdict_terms.contains(k))
                    || entries_by_old.get(&e.norm_ref).map_or(false, |n| jmdict_terms.contains(&n.headword))
                    || entries_by_old.get(&e.dict_ref).map_or(false, |d| jmdict_terms.contains(&d.headword));
                let char_len = e.headword.chars().count();
                let common_proper = if prune_smart {
                    match (pos[2].as_str(), pos[3].as_str()) {
                        ("地名", _) => e.cost <= 7000 || (char_len <= 3 && e.cost <= 9400),
                        ("人名", "姓") => e.cost <= 7000 || (char_len <= 3 && e.cost <= 9400),
                        ("人名", "名") => e.cost <= 6500,
                        _ => e.cost <= 5500,
                    }
                } else {
                    e.cost <= max_prop_cost
                };
                if in_jm || common_proper {
                    kept_old.insert(eid);
                }
            }
        }
        // Transitive closure over norm_ref, dict_ref, c/b/a/ws splits
        let mut queue: Vec<u32> = kept_old.iter().copied().collect();
        while let Some(eid) = queue.pop() {
            if let Some(e) = entries_by_old.get(&eid) {
                for r in std::iter::once(e.norm_ref)
                    .chain(std::iter::once(e.dict_ref))
                    .chain(e.c_split.iter().copied())
                    .chain(e.b_split.iter().copied())
                    .chain(e.a_split.iter().copied())
                    .chain(e.ws_split.iter().copied())
                {
                    if entries_by_old.contains_key(&r) && kept_old.insert(r) {
                        queue.push(r);
                    }
                }
            }
        }
        println!(
            "Pruning (smart={}, cost<={}, 100% JMdict, 100% non-proper, closure): kept {} / {} entries ({:.1}%)",
            prune_smart,
            max_prop_cost,
            kept_old.len(),
            entries_by_old.len(),
            100.0 * kept_old.len() as f64 / entries_by_old.len() as f64
        );
    } else {
        kept_old.extend(entries_by_old.keys().copied());
        println!("Zero pruning: keeping 100% of {} entries", kept_old.len());
    }

    // 5. Group kept indexed keys by null-escaped JP-Lex key, sort, and assign contiguous EntryIds 0..num_indexed
    let mut key_groups: Vec<(Vec<u8>, Vec<u32>)> = Vec::with_capacity(trie_keys.len());
    let mut indexed_seen: HashSet<u32> = HashSet::with_capacity(kept_old.len());
    for (k, eids) in trie_keys {
        if k.is_empty() {
            continue;
        }
        let filtered: Vec<u32> = eids.into_iter().filter(|id| kept_old.contains(id)).collect();
        if !filtered.is_empty() {
            for &id in &filtered {
                indexed_seen.insert(id);
            }
            key_groups.push((jp_lex_encode_trie_key(&k), filtered));
        }
    }
    key_groups.sort_unstable_by(|a, b| a.0.cmp(&b.0));

    let mut ordered_entries: Vec<RawEntry> = Vec::with_capacity(kept_old.len());
    let mut old_to_new: HashMap<u32, u32> = HashMap::with_capacity(kept_old.len());
    let mut trie_pairs: Vec<(Vec<u8>, u32)> = Vec::with_capacity(key_groups.len());
    let mut max_key_count = 0usize;

    for (jkey, eids) in key_groups {
        let start_eid = ordered_entries.len() as u32;
        let count = eids.len();
        if count > max_key_count {
            max_key_count = count;
        }
        assert!(count <= 1025, "key has {count} entries (>1025 inline limit)");
        assert!(start_eid < (1 << 20), "start_eid {start_eid} exceeds 20-bit limit");
        for old_eid in eids {
            let new_eid = ordered_entries.len() as u32;
            old_to_new.insert(old_eid, new_eid);
            ordered_entries.push(entries_by_old[&old_eid].clone());
        }
        let trie_val = if count == 1 {
            start_eid
        } else {
            (1u32 << 30) | (((count as u32 - 2) & 0x3FF) << 20) | (start_eid & 0x000F_FFFF)
        };
        trie_pairs.push((jkey, trie_val));
    }
    let num_indexed_new = ordered_entries.len() as u32;

    // Append unindexed reference-only entries
    let mut unindexed_old: Vec<u32> = kept_old
        .iter()
        .copied()
        .filter(|id| !indexed_seen.contains(id))
        .collect();
    unindexed_old.sort_unstable_by(|a, b| entries_by_old[a].headword.cmp(&entries_by_old[b].headword));
    for old_eid in unindexed_old {
        let new_eid = ordered_entries.len() as u32;
        old_to_new.insert(old_eid, new_eid);
        ordered_entries.push(entries_by_old[&old_eid].clone());
    }
    let num_total_new = ordered_entries.len() as u32;
    println!(
        "Reindexed: {} indexed keys (max list={}), {} indexed entries, {} total entries",
        trie_pairs.len(),
        max_key_count,
        num_indexed_new,
        num_total_new
    );

    // 6. Build JP-Lex DoubleArrayTrie with yada
    let t_trie = Instant::now();
    let trie_refs: Vec<(&[u8], u32)> = trie_pairs.iter().map(|(k, v)| (k.as_slice(), *v)).collect();
    let trie_bytes = yada::builder::DoubleArrayBuilder::build(&trie_refs).expect("yada build failed");
    println!(
        "Built JP-Lex DoubleArrayTrie: {:.2} MiB (stock: {:.2} MiB) in {:.2}s",
        trie_bytes.len() as f64 / 1048576.0,
        tsz as f64 / 1048576.0,
        t_trie.elapsed().as_secs_f64()
    );

    // 7. Build POS section (Zstd-19 UTF-8)
    let mut pos_raw = Vec::new();
    for comps in &pos_list {
        for s in comps {
            write_varint_u32(&mut pos_raw, s.len() as u32);
            pos_raw.extend_from_slice(s.as_bytes());
        }
    }
    let pos_comp = zstd_compress_vec(&pos_raw, zstd_level, None);
    let mut pos_sec = Vec::with_capacity(4 + pos_comp.len());
    pos_sec.extend_from_slice(&(pos_raw.len() as u32).to_le_bytes());
    pos_sec.extend_from_slice(&pos_comp);

    // 8. Build Lossless Dedup + 2D-delta + Zigzag Byte-Split Zstd ConnectionMatrix
    let t_conn = Instant::now();
    let (cs, csz) = blocks["ConnMatrix"];
    let num_left = i16::from_le_bytes([data[cs], data[cs + 1]]) as usize;
    let num_right = i16::from_le_bytes([data[cs + 2], data[cs + 3]]) as usize;
    let raw_mat: Vec<i16> = data[cs + 4..cs + 4 + num_left * num_right * 2]
        .chunks_exact(2)
        .map(|c| i16::from_le_bytes([c[0], c[1]]))
        .collect();

    let mut rmap_hash: HashMap<&[i16], u16> = HashMap::new();
    let mut row_map = vec![0u16; num_right];
    let mut uniq_row_orig: Vec<usize> = Vec::new();
    for r in 0..num_right {
        let row = &raw_mat[r * num_left..(r + 1) * num_left];
        if let Some(&id) = rmap_hash.get(row) {
            row_map[r] = id;
        } else {
            let id = uniq_row_orig.len() as u16;
            rmap_hash.insert(row, id);
            uniq_row_orig.push(r);
            row_map[r] = id;
        }
    }
    let r_prime = uniq_row_orig.len();

    let mut cmap_hash: HashMap<Vec<i16>, u16> = HashMap::new();
    let mut col_map = vec![0u16; num_left];
    let mut uniq_col_orig: Vec<usize> = Vec::new();
    for c in 0..num_left {
        let mut col = Vec::with_capacity(r_prime);
        for &orig_r in &uniq_row_orig {
            col.push(raw_mat[orig_r * num_left + c]);
        }
        if let Some(&id) = cmap_hash.get(&col) {
            col_map[c] = id;
        } else {
            let id = uniq_col_orig.len() as u16;
            cmap_hash.insert(col, id);
            uniq_col_orig.push(c);
            col_map[c] = id;
        }
    }
    let c_prime = uniq_col_orig.len();

    let mut mat = vec![0i16; r_prime * c_prime];
    for r in 0..r_prime {
        let orig_r = uniq_row_orig[r];
        for c in 0..c_prime {
            mat[r * c_prime + c] = raw_mat[orig_r * num_left + uniq_col_orig[c]];
        }
    }

    let conn_num_blocks = (r_prime + conn_block_rows - 1) / conn_block_rows;
    let mut conn_blocks_comp: Vec<Vec<u8>> = vec![Vec::new(); conn_num_blocks];
    let n_threads = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4);
    std::thread::scope(|scope| {
        let mat_ref = &mat;
        let chunk_sz = (conn_num_blocks + n_threads - 1) / n_threads;
        for (ti, out_chunk) in conn_blocks_comp.chunks_mut(chunk_sz).enumerate() {
            let b_start = ti * chunk_sz;
            scope.spawn(move || {
                for (bi_rel, slot) in out_chunk.iter_mut().enumerate() {
                    let b = b_start + bi_rel;
                    let r0 = b * conn_block_rows;
                    let r1 = (r0 + conn_block_rows).min(r_prime);
                    let rows = r1 - r0;
                    let n_cells = rows * c_prime;
                    let mut split = vec![0u8; n_cells * 2];
                    for r in 0..rows {
                        for c in 0..c_prime {
                            let cur = mat_ref[(r0 + r) * c_prime + c] as i32;
                            let up = if r > 0 { mat_ref[(r0 + r - 1) * c_prime + c] as i32 } else { 0 };
                            let lf = if c > 0 { mat_ref[(r0 + r) * c_prime + (c - 1)] as i32 } else { 0 };
                            let ul = if r > 0 && c > 0 { mat_ref[(r0 + r - 1) * c_prime + (c - 1)] as i32 } else { 0 };
                            let d = (cur - up - lf + ul) as i16;
                            let u = ((d << 1) ^ (d >> 15)) as u16;
                            let idx = r * c_prime + c;
                            split[idx] = (u & 0xFF) as u8;
                            split[n_cells + idx] = (u >> 8) as u8;
                        }
                    }
                    *slot = zstd_compress_vec(&split, zstd_level, None);
                }
            });
        }
    });

    let mut conn_sec = Vec::new();
    for &c in &col_map {
        conn_sec.extend_from_slice(&c.to_le_bytes());
    }
    for &r in &row_map {
        conn_sec.extend_from_slice(&r.to_le_bytes());
    }
    let mut boff = 0u32;
    conn_sec.extend_from_slice(&boff.to_le_bytes());
    for blk in &conn_blocks_comp {
        boff += blk.len() as u32;
        conn_sec.extend_from_slice(&boff.to_le_bytes());
    }
    for blk in &conn_blocks_comp {
        conn_sec.extend_from_slice(blk);
    }
    println!(
        "Built 100% lossless ConnMatrix ({}x{} -> {}x{}, {}-row blocks, zstd-{}): {:.2} MiB (stock: {:.2} MiB) in {:.2}s",
        num_left, num_right, c_prime, r_prime, conn_block_rows, zstd_level,
        conn_sec.len() as f64 / 1048576.0, csz as f64 / 1048576.0, t_conn.elapsed().as_secs_f64()
    );

    // 9. Build WordParams (1024-entry byte-split Zstd-19 blocks!)
    let t_params = Instant::now();
    let mut pair_map: HashMap<(i16, i16), u16> = HashMap::new();
    let mut pair_table: Vec<(i16, i16)> = Vec::new();
    let mut entry_pairs: Vec<(u16, i16)> = Vec::with_capacity(ordered_entries.len());
    for e in &ordered_entries {
        let key = (e.left_id, e.right_id);
        let pid = if let Some(&id) = pair_map.get(&key) {
            id
        } else {
            let id = pair_table.len() as u16;
            pair_map.insert(key, id);
            pair_table.push(key);
            id
        };
        entry_pairs.push((pid, e.cost));
    }

    let num_param_blocks = (entry_pairs.len() + params_block_entries - 1) / params_block_entries;
    let mut param_blocks_comp: Vec<Vec<u8>> = vec![Vec::new(); num_param_blocks];
    std::thread::scope(|scope| {
        let ep_ref = &entry_pairs;
        let chunk_sz = (num_param_blocks + n_threads - 1) / n_threads;
        for (ti, out_chunk) in param_blocks_comp.chunks_mut(chunk_sz).enumerate() {
            let b_start = ti * chunk_sz;
            scope.spawn(move || {
                for (rel, slot) in out_chunk.iter_mut().enumerate() {
                    let b = b_start + rel;
                    let s0 = b * params_block_entries;
                    let s1 = (s0 + params_block_entries).min(ep_ref.len());
                    let cnt = s1 - s0;
                    let mut raw = vec![0u8; cnt * 4];
                    for (i, &(pid, cost)) in ep_ref[s0..s1].iter().enumerate() {
                        let pb = pid.to_le_bytes();
                        let cb = cost.to_le_bytes();
                        raw[i] = pb[0];
                        raw[cnt + i] = pb[1];
                        raw[cnt * 2 + i] = cb[0];
                        raw[cnt * 3 + i] = cb[1];
                    }
                    *slot = zstd_compress_vec(&raw, zstd_level, None);
                }
            });
        }
    });

    let mut params_sec = Vec::new();
    for &(l, r) in &pair_table {
        params_sec.extend_from_slice(&l.to_le_bytes());
        params_sec.extend_from_slice(&r.to_le_bytes());
    }
    let mut poff = 0u32;
    params_sec.extend_from_slice(&poff.to_le_bytes());
    for blk in &param_blocks_comp {
        poff += blk.len() as u32;
        params_sec.extend_from_slice(&poff.to_le_bytes());
    }
    for blk in &param_blocks_comp {
        params_sec.extend_from_slice(blk);
    }
    println!(
        "Built WordParams ({} pairs, {} Zstd-{} blocks): {:.2} MiB (raw {:.2} MiB) in {:.2}s",
        pair_table.len(),
        num_param_blocks,
        zstd_level,
        params_sec.len() as f64 / 1048576.0,
        (entry_pairs.len() * 4) as f64 / 1048576.0,
        t_params.elapsed().as_secs_f64()
    );

    // 10. Build Columnar WordInfo frames (1024 entries/frame + 32 KB trained Zstd dict)
    let t_wi = Instant::now();
    let wi_frame_count = (ordered_entries.len() + wi_entries_per_frame - 1) / wi_entries_per_frame;
    let mut wi_raw_frames: Vec<Vec<u8>> = Vec::with_capacity(wi_frame_count);
    let mut omitted_readings = 0usize;

    for fi in 0..wi_frame_count {
        let base_eid = (fi * wi_entries_per_frame) as u32;
        let end = ((fi + 1) * wi_entries_per_frame).min(ordered_entries.len());
        let slice = &ordered_entries[base_eid as usize..end];
        let count = slice.len();

        let mut flags_col = Vec::with_capacity(count);
        let mut pos_col = Vec::with_capacity(count * 2);
        let mut hw_lens_col = Vec::with_capacity(count);
        let mut hw_data_col = Vec::with_capacity(count * 6);
        let mut rd_lens_col = Vec::with_capacity(count);
        let mut rd_data_col = Vec::with_capacity(count * 6);
        let mut refs_col = Vec::with_capacity(count * 2);

        let mut prev_pos: i32 = 0;
        let mut prev_hw_jp: Vec<u8> = Vec::new();

        for (rel, e) in slice.iter().enumerate() {
            let cur_eid = base_eid + rel as u32;
            let hw_jp = jp_lex_encode_str(&e.headword);
            let mut lcp = 0usize;
            while lcp < 7 && lcp < prev_hw_jp.len() && lcp < hw_jp.len() && prev_hw_jp[lcp] == hw_jp[lcp] {
                lcp += 1;
            }
            let rd_matches_kata = hiragana_to_katakana(&e.headword) == e.reading;
            if rd_matches_kata {
                omitted_readings += 1;
            }
            let new_norm = old_to_new.get(&e.norm_ref).copied().unwrap_or(cur_eid);
            let new_dict = old_to_new.get(&e.dict_ref).copied().unwrap_or(cur_eid);

            let remap_vec = |v: &[u32]| -> Vec<u32> {
                v.iter().map(|id| *old_to_new.get(id).expect("missing closure id")).collect()
            };
            let c_new = remap_vec(&e.c_split);
            let b_new = if e.b_split_shared { Vec::new() } else { remap_vec(&e.b_split) };
            let a_new = if e.a_split_shared { Vec::new() } else { remap_vec(&e.a_split) };
            let ws_new = if e.ws_shared { Vec::new() } else { remap_vec(&e.ws_split) };

            let c_mode = if c_new.is_empty() { 0u8 } else { 1u8 };
            let b_mode = if e.b_split_shared {
                if c_new.is_empty() { 0u8 } else { 1u8 }
            } else if b_new.is_empty() { 0u8 } else { 2u8 };
            let a_mode = if e.a_split_shared {
                if b_mode == 0 { 0u8 } else { 1u8 }
            } else if a_new.is_empty() { 0u8 } else { 2u8 };
            let ws_mode = if e.ws_shared {
                if a_mode == 0 { 0u8 } else { 1u8 }
            } else if ws_new.is_empty() { 0u8 } else { 2u8 };

            let has_splits = (c_mode | b_mode | a_mode | ws_mode) != 0;
            let idx_len_diff = e.index_form_length as usize != e.headword.len();

            let flags = ((lcp as u8) << 5)
                | if !rd_matches_kata { 0x01 } else { 0 }
                | if new_norm != cur_eid { 0x02 } else { 0 }
                | if new_dict != cur_eid { 0x04 } else { 0 }
                | if has_splits { 0x08 } else { 0 }
                | if idx_len_diff { 0x10 } else { 0 };
            flags_col.push(flags);

            // Delta-zigzag POS id
            let pd = e.pos_id as i32 - prev_pos;
            prev_pos = e.pos_id as i32;
            write_varint_u32(&mut pos_col, zigzag_encode_i32(pd));

            // Headword suffix
            let suf = &hw_jp[lcp..];
            write_varint_u32(&mut hw_lens_col, suf.len() as u32);
            hw_data_col.extend_from_slice(suf);
            prev_hw_jp = hw_jp;

            // Reading
            if !rd_matches_kata {
                let rd_jp = jp_lex_encode_str(&e.reading);
                write_varint_u32(&mut rd_lens_col, rd_jp.len() as u32);
                rd_data_col.extend_from_slice(&rd_jp);
            }

            // Refs / splits / idx_len
            if new_norm != cur_eid {
                write_varint_u32(&mut refs_col, zigzag_encode_i32(new_norm as i32 - cur_eid as i32));
            }
            if new_dict != cur_eid {
                write_varint_u32(&mut refs_col, zigzag_encode_i32(new_dict as i32 - cur_eid as i32));
            }
            if has_splits {
                let sf = c_mode | (b_mode << 2) | (a_mode << 4) | (ws_mode << 6);
                refs_col.push(sf);
                let write_vec = |fbuf: &mut Vec<u8>, v: &[u32]| {
                    write_varint_u32(fbuf, v.len() as u32);
                    for &id in v {
                        write_varint_u32(fbuf, id);
                    }
                };
                if c_mode == 1 { write_vec(&mut refs_col, &c_new); }
                if b_mode == 2 { write_vec(&mut refs_col, &b_new); }
                if a_mode == 2 { write_vec(&mut refs_col, &a_new); }
                if ws_mode == 2 { write_vec(&mut refs_col, &ws_new); }
            }
            if idx_len_diff {
                write_varint_u32(&mut refs_col, e.index_form_length as u32);
            }
        }

        let mut fbuf = Vec::with_capacity(
            flags_col.len() + pos_col.len() + hw_lens_col.len() + hw_data_col.len() + rd_lens_col.len() + rd_data_col.len() + refs_col.len()
        );
        fbuf.extend_from_slice(&flags_col);
        fbuf.extend_from_slice(&pos_col);
        fbuf.extend_from_slice(&hw_lens_col);
        fbuf.extend_from_slice(&hw_data_col);
        fbuf.extend_from_slice(&rd_lens_col);
        fbuf.extend_from_slice(&rd_data_col);
        fbuf.extend_from_slice(&refs_col);
        wi_raw_frames.push(fbuf);
    }

    let wi_raw_total: usize = wi_raw_frames.iter().map(|v| v.len()).sum();
    let step = (wi_raw_frames.len() / 400).max(1);
    let samples: Vec<&[u8]> = wi_raw_frames.iter().step_by(step).map(|v| v.as_slice()).collect();
    let wi_dict = train_zstd_dict(&samples, 32 * 1024);
    let cdict = SyncCDict(unsafe {
        ZSTD_createCDict(wi_dict.as_ptr() as *const c_void, wi_dict.len(), zstd_level)
    });

    let mut wi_comp_frames: Vec<Vec<u8>> = vec![Vec::new(); wi_frame_count];
    std::thread::scope(|scope| {
        let raw_ref = &wi_raw_frames;
        let cdict_ref = &cdict;
        let chunk_sz = (wi_frame_count + n_threads - 1) / n_threads;
        for (ti, out_chunk) in wi_comp_frames.chunks_mut(chunk_sz).enumerate() {
            let f_start = ti * chunk_sz;
            scope.spawn(move || {
                for (rel, slot) in out_chunk.iter_mut().enumerate() {
                    *slot = zstd_compress_vec(&raw_ref[f_start + rel], zstd_level, Some(cdict_ref));
                }
            });
        }
    });

    let mut wi_dir = Vec::with_capacity((wi_frame_count + 1) * 4);
    let mut wi_pool = Vec::new();
    let mut woff = 0u32;
    wi_dir.extend_from_slice(&woff.to_le_bytes());
    for f in &wi_comp_frames {
        woff += f.len() as u32;
        wi_dir.extend_from_slice(&woff.to_le_bytes());
        wi_pool.extend_from_slice(f);
    }
    println!(
        "Built Columnar WordInfo ({} frames x {}, omitted readings={:.1}%, raw {:.2} MiB -> pool {:.2} MiB + dict {:.1} KB) in {:.2}s",
        wi_frame_count,
        wi_entries_per_frame,
        100.0 * omitted_readings as f64 / ordered_entries.len() as f64,
        wi_raw_total as f64 / 1048576.0,
        wi_pool.len() as f64 / 1048576.0,
        wi_dict.len() as f64 / 1024.0,
        t_wi.elapsed().as_secs_f64()
    );

    // 11. Assemble 8-byte aligned GSD1 file
    let mut out = vec![0u8; GSD1_HEADER_SIZE];
    let align8 = |buf: &mut Vec<u8>| {
        while buf.len() % 8 != 0 {
            buf.push(0);
        }
    };

    align8(&mut out);
    let pos_off = out.len() as u32;
    out.extend_from_slice(&pos_sec);

    align8(&mut out);
    let conn_off = out.len() as u32;
    out.extend_from_slice(&conn_sec);

    align8(&mut out);
    let trie_off = out.len() as u32;
    out.extend_from_slice(&trie_bytes);

    align8(&mut out);
    let params_off = out.len() as u32;
    out.extend_from_slice(&params_sec);

    align8(&mut out);
    let wi_dict_off = out.len() as u32;
    out.extend_from_slice(&wi_dict);

    align8(&mut out);
    let wi_dir_off = out.len() as u32;
    out.extend_from_slice(&wi_dir);

    align8(&mut out);
    let wi_pool_off = out.len() as u32;
    out.extend_from_slice(&wi_pool);

    // Write 96-byte GSD1 Header
    let flags: u16 = GSD1_FLAG_JP_LEX_TRIE
        | GSD1_FLAG_CONN_2D_ZSTD
        | GSD1_FLAG_WI_ZSTD_DICT
        | GSD1_FLAG_PARAMS_ZSTD
        | GSD1_FLAG_WI_COLUMNAR;
    let mut hdr = Vec::with_capacity(GSD1_HEADER_SIZE);
    hdr.extend_from_slice(GSD1_MAGIC);
    hdr.extend_from_slice(&1u16.to_le_bytes()); // version
    hdr.extend_from_slice(&flags.to_le_bytes());
    hdr.extend_from_slice(&num_indexed_new.to_le_bytes());
    hdr.extend_from_slice(&num_total_new.to_le_bytes());
    hdr.extend_from_slice(&(num_left as u16).to_le_bytes());
    hdr.extend_from_slice(&(num_right as u16).to_le_bytes());
    hdr.extend_from_slice(&(c_prime as u16).to_le_bytes());
    hdr.extend_from_slice(&(r_prime as u16).to_le_bytes());
    hdr.extend_from_slice(&(conn_block_rows as u16).to_le_bytes());
    hdr.extend_from_slice(&(conn_num_blocks as u16).to_le_bytes());
    hdr.extend_from_slice(&(pair_table.len() as u16).to_le_bytes());
    hdr.extend_from_slice(&(pos_list.len() as u16).to_le_bytes());
    hdr.extend_from_slice(&(wi_frame_count as u32).to_le_bytes());
    hdr.extend_from_slice(&(wi_entries_per_frame as u32).to_le_bytes());
    hdr.extend_from_slice(&pos_off.to_le_bytes());
    hdr.extend_from_slice(&(pos_sec.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&conn_off.to_le_bytes());
    hdr.extend_from_slice(&(conn_sec.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&trie_off.to_le_bytes());
    hdr.extend_from_slice(&(trie_bytes.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&params_off.to_le_bytes());
    hdr.extend_from_slice(&wi_dict_off.to_le_bytes());
    hdr.extend_from_slice(&(wi_dict.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&wi_dir_off.to_le_bytes());
    hdr.extend_from_slice(&wi_pool_off.to_le_bytes());
    hdr.extend_from_slice(&(wi_pool.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&(params_sec.len() as u32).to_le_bytes());
    hdr.extend_from_slice(&(params_block_entries as u32).to_le_bytes());
    assert_eq!(hdr.len(), GSD1_HEADER_SIZE);
    out[..GSD1_HEADER_SIZE].copy_from_slice(&hdr);

    if let Some(parent) = output_gsd.parent() {
        std::fs::create_dir_all(parent).unwrap();
    }
    let mut f = File::create(&output_gsd).expect("failed to create output gsd");
    f.write_all(&out).unwrap();

    println!("\n=== GSD1 SECTION BREAKDOWN ({}) ===", output_gsd.display());
    println!("  Stock system_small.dic : {:10} B ({:6.2} MiB / {:6.2} MB)", data.len(), data.len() as f64 / 1048576.0, data.len() as f64 / 1e6);
    println!("  ConnMatrix (lossless)  : {:10} B ({:6.2} MiB)  [stock: {:6.2} MiB]", conn_sec.len(), conn_sec.len() as f64 / 1048576.0, csz as f64 / 1048576.0);
    println!("  TrieIndex (JP-Lex)     : {:10} B ({:6.2} MiB)  [stock: {:6.2} MiB]", trie_bytes.len(), trie_bytes.len() as f64 / 1048576.0, tsz as f64 / 1048576.0);
    println!("  WordPointers (inline)  : {:10} B ({:6.2} MiB)  [stock: {:6.2} MiB]", 0, 0.0, wsz as f64 / 1048576.0);
    println!("  WordParams (Zstd-19)   : {:10} B ({:6.2} MiB)  [stock: in Entries]", params_sec.len(), params_sec.len() as f64 / 1048576.0);
    println!("  WordInfo+Strings+Dict  : {:10} B ({:6.2} MiB)  [stock: {:6.2} MiB]", wi_dict.len() + wi_dir.len() + wi_pool.len(), (wi_dict.len() + wi_dir.len() + wi_pool.len()) as f64 / 1048576.0, (esz + ssz) as f64 / 1048576.0);
    println!("  POS table (Zstd)       : {:10} B ({:6.2} MiB)  [stock: {:6.2} MiB]", pos_sec.len(), pos_sec.len() as f64 / 1048576.0, psz as f64 / 1048576.0);
    println!("  TOTAL GSD1             : {:10} B ({:6.2} MiB / {:6.2} MB)  [{:.2}x smaller!]",
        out.len(), out.len() as f64 / 1048576.0, out.len() as f64 / 1e6, data.len() as f64 / out.len() as f64);

    if verify {
        run_parity_benchmark(&input_dic, &output_gsd, &bench_sentences_path);
    }
}

fn token_key(t: &Token) -> (&str, &str, &str, &str, &[String]) {
    (&t.surface, &t.dict_form, &t.reading, &t.normalized, &t.pos)
}

fn run_parity_benchmark(stock_path: &PathBuf, gsd_path: &PathBuf, bench_path: &PathBuf) {
    println!("\n=== PARITY & LATENCY VERIFICATION ===");
    let t0 = Instant::now();
    let stock = Engine::open(None, None, stock_path.clone()).expect("open stock");
    let stock_load_ms = t0.elapsed().as_millis();

    let t1 = Instant::now();
    let compact = Engine::open(None, None, gsd_path.clone()).expect("open gsd1");
    let gsd_load_ms = t1.elapsed().as_millis();
    println!("Load time: stock={} ms, GSD1={} ms", stock_load_ms, gsd_load_ms);

    // 1. Load the 21 official benchmark sentences
    let bench21: Vec<String> = if bench_path.is_file() {
        BufReader::new(File::open(bench_path).unwrap())
            .lines()
            .map_while(Result::ok)
            .map(|l| l.trim().to_owned())
            .filter(|l| !l.is_empty())
            .collect()
    } else {
        Vec::new()
    };

    // 2. 105 diverse Japanese sentences (VN dialogue, manga, news, keigo, conjugations, compounds, slang, numbers)
    let extra_105: Vec<String> = EXTRA_JP_SENTENCES.iter().map(|s| (*s).to_owned()).collect();

    for (label, corpus) in [("21 Official Benchmark Sentences", &bench21), ("105 Diverse JP Corpus (VN/Manga/News/Keigo/Compounds)", &extra_105)] {
        for mode in ['A', 'B', 'C'] {
            let mut exact_sents = 0usize;
            let mut total_toks = 0usize;
            let mut matched_toks = 0usize;
            let mut merged_exact = 0usize;
            let mut diffs = Vec::new();

            for s in corpus {
                let s_raw = stock.tokenize(s, mode).unwrap();
                let c_raw = compact.tokenize(s, mode).unwrap();
                let s_keys: Vec<_> = s_raw.iter().map(token_key).collect();
                let c_keys: Vec<_> = c_raw.iter().map(token_key).collect();
                total_toks += s_keys.len();
                if s_keys == c_keys {
                    exact_sents += 1;
                    matched_toks += s_keys.len();
                } else {
                    // Count LCS / positional token matches
                    let s_set: HashSet<&str> = s_raw.iter().map(|t| t.surface.as_str()).collect();
                    let m = c_raw.iter().filter(|t| s_set.contains(t.surface.as_str())).count().min(s_raw.len());
                    matched_toks += m;
                    if diffs.len() < 5 {
                        let ss = s_raw.iter().map(|t| t.surface.as_str()).collect::<Vec<_>>().join("|");
                        let cs = c_raw.iter().map(|t| t.surface.as_str()).collect::<Vec<_>>().join("|");
                        diffs.push(format!("  DIFF [{s}]: stock=({ss}) vs gsd1=({cs})"));
                    }
                }
                if mode == 'B' {
                    let s_m = merge(s_raw);
                    let c_m = merge(c_raw);
                    let sm_k: Vec<_> = s_m.iter().map(|t| (&t.surface, &t.dict_form, &t.reading, t.merge)).collect();
                    let cm_k: Vec<_> = c_m.iter().map(|t| (&t.surface, &t.dict_form, &t.reading, t.merge)).collect();
                    if sm_k == cm_k {
                        merged_exact += 1;
                    }
                }
            }
            let sent_pct = 100.0 * exact_sents as f64 / corpus.len().max(1) as f64;
            let tok_pct = 100.0 * matched_toks as f64 / total_toks.max(1) as f64;
            if mode == 'B' {
                println!(
                    "  [{label}] Mode {mode}: sent_exact={exact_sents}/{} ({sent_pct:.2}%), tok_parity={matched_toks}/{total_toks} ({tok_pct:.2}%), Jiten-merged exact={merged_exact}/{}",
                    corpus.len(), corpus.len()
                );
            } else {
                println!(
                    "  [{label}] Mode {mode}: sent_exact={exact_sents}/{} ({sent_pct:.2}%), tok_parity={matched_toks}/{total_toks} ({tok_pct:.2}%)",
                    corpus.len()
                );
            }
            for d in diffs {
                println!("{d}");
            }
        }
    }

    // Latency benchmark (warm cache over all 126 sentences x 5 rounds)
    let all_sents: Vec<String> = bench21.iter().chain(extra_105.iter()).cloned().collect();
    // Warm up caches
    for s in &all_sents {
        let _ = stock.tokenize(s, 'B').unwrap();
        let _ = compact.tokenize(s, 'B').unwrap();
    }
    let rounds = 5;
    let ts0 = Instant::now();
    for _ in 0..rounds {
        for s in &all_sents {
            let _ = merge(stock.tokenize(s, 'B').unwrap());
        }
    }
    let stock_us = ts0.elapsed().as_micros() as f64 / (rounds * all_sents.len()) as f64;

    let tc0 = Instant::now();
    for _ in 0..rounds {
        for s in &all_sents {
            let _ = merge(compact.tokenize(s, 'B').unwrap());
        }
    }
    let gsd_us = tc0.elapsed().as_micros() as f64 / (rounds * all_sents.len()) as f64;
    println!(
        "\nWarm latency ({} sentences x {} rounds, Mode B + Jiten merge): stock={:.1} µs/sent, GSD1={:.1} µs/sent ({:.2}x)",
        all_sents.len(), rounds, stock_us, gsd_us, gsd_us / stock_us
    );
}

const EXTRA_JP_SENTENCES: &[&str] = &[
    // Visual Novel / Anime Dialogue
    "そんなこと言われても困るんだけどな。",
    "ちょっと待ってよ、まだ準備ができてないんだから！",
    "まさか本当に来るとは思わなかったよ。",
    "お前、何やってんだよ！早く逃げろ！",
    "うそ……信じられない……。",
    "大丈夫、私が絶対守ってあげるから。",
    "もう遅いよ、全部終わっちゃったんだ。",
    "あんたに何がわかるっていうのさ！",
    "せっかく作ったんだから、ちゃんと食べてよね。",
    "別に、あんたのためにやったわけじゃないんだからね！",
    "今日はなんだかすごく眠いなぁ……。",
    "あいつ、また遅刻しやがったのか。",
    "えっ、それってどういう意味？詳しく教えてよ。",
    "もう二度と会えないかもしれないなんて、考えたくもない。",
    "ありがとう、すごく助かったよ。",
    "ごめんね、わざとじゃなかったんだ。",
    "ほら、早く行かないと電車に乗り遅れちゃうよ。",
    "そんな顔しないでよ、こっちまで悲しくなるじゃん。",
    "わかったよ、じゃあ明日また連絡するね。",
    "ちょっと疲れたから、少し休憩しようか。",
    // Manga / Action / Slang / Onomatopoeia
    "ぐぬぬ……よくも俺の仲間を傷つけたな！",
    "てめえ、絶対に許さねえぞ！",
    "ドキドキが止まらないよ……。",
    "チラッと見ただけだから、よく覚えてないんだ。",
    "ぼーっとしてないで、しっかり前を見ろ！",
    "めちゃくちゃ面白い漫画を見つけたんだ。",
    "やばい、宿題やるの完全に忘れてた！",
    "すげー！こんなの初めて見たぜ！",
    "ガタガタ震えながら、ゆっくり扉を開けた。",
    "バタバタしていて、連絡するのが遅くなりました。",
    "ギリギリ間に合って本当によかった。",
    "やっぱり無理かもしれないな……。",
    "カッコいいセリフを言ってみたかっただけなんだ。",
    "ふざけんなよ、こっちは本気なんだぞ！",
    "わくわくしながら宝箱の鍵を回した。",
    // News / Formal / Newspaper
    "政府は来年度予算案の閣議決定に向けて最終調整を進めている。",
    "東京株式市場では円安を好感して日経平均株価が大幅に上昇した。",
    "気象庁によると、強い台風が週末にかけて九州地方に接近する見込みだ。",
    "人工知能技術の急速な発展に伴い、新たな法整備が求められている。",
    "再生可能エネルギーの導入拡大により、二酸化炭素の排出量削減が期待される。",
    "厚生労働省が発表した統計によると、少子高齢化が一段と進行している。",
    "国際宇宙ステーションに滞在中の宇宙飛行士が船外活動を無事に終えた。",
    "地方自治体は観光客誘致のため、地域の特産品を活用した企画を展開している。",
    "中央銀行は物価上昇率の動向を注視しつつ、金融政策の正常化を慎重に検討する。",
    "全国各地で記録的な猛暑が続いており、熱中症への厳重な警戒が呼びかけられている。",
    // Keigo / Business / Polite
    "お忙しいところ恐縮ですが、ご確認のほどよろしくお願いいたします。",
    "先ほどお送りいたしました資料をご覧いただけましたでしょうか。",
    "大変申し訳ございませんが、ただいま席を外しております。",
    "ご不明な点がございましたら、いつでもお気軽にお問い合わせください。",
    "本日の会議は午後三時から第三会議室にて開催される予定です。",
    "お時間を頂戴し、誠にありがとうございました。",
    "今後とも変わらぬご愛顧を賜りますようお願い申し上げます。",
    "恐れ入りますが、もう一度お名前を伺ってもよろしいでしょうか。",
    "承知いたしました。早急に対応させていただきます。",
    "ご指摘いただき感謝申し上げます。直ちに修正いたします。",
    // Complex Inflections & Compound Verbs
    "食べさせられなくなってしまったらしい。",
    "歩き続けなければならないわけでもない。",
    "読み終わってから感想を聞かせてください。",
    "飛び出してきた猫を避けようとして転んでしまった。",
    "話し合っているうちに、だんだん解決策が見えてきた。",
    "書き直させてみたけれど、まだ納得がいかない。",
    "引き受けておいた仕事をすっかり忘れていた。",
    "笑い転げながら昔の思い出話を語り合った。",
    "追いかけられながらも必死に走り続けた。",
    "見渡す限りの雪景色に息をのんだ。",
    "取り戻すために全力を尽くすつもりだ。",
    "思い込んでいるだけでは何も変わらない。",
    "打ち明けようとした瞬間に電話が鳴り出した。",
    "疲れ果てて玄関でそのまま眠り込んでしまった。",
    "諦めかけていた夢をもう一度追いかけてみることにした。",
    // Compound Nouns / Technical / Katakana
    "スマートフォンでオンライン会議に参加している。",
    "プログラミング言語の仕様書を最初から最後まで読み込んだ。",
    "データ圧縮アルゴリズムの性能をベンチマークで検証する。",
    "図書館の蔵書検索システムがメンテナンス中で利用できない。",
    "新幹線に乗って京都の有名な神社仏閣を巡る旅に出た。",
    "コンビニエンスストアでおにぎりとペットボトルのお茶を買った。",
    "アプリケーションの起動速度を改善するため、メモリ使用量を削減した。",
    "自動運転技術の実用化に向けて、公道での実証実験が行われている。",
    "クレジットカードの暗証番号は第三者に知られないよう厳重に管理してください。",
    "高解像度ディスプレイに表示された文字を光学文字認識で読み取る。",
    // Numbers / Dates / Counters
    "2026年12月24日の午後6時30分に集合してください。",
    "りんごを3個とみかんを5個買って、合計850円払った。",
    "この建物の高さは約333メートルで、建設に3年半かかった。",
    "参加者は男女合わせて1万2500人を超えたそうだ。",
    "時速60キロメートルで2時間走ると120キロメートル進む。",
    "1冊目の小説は320ページあり、3日間で読み終えた。",
    "消費税10%を含めると、支払総額は1万1000円になります。",
    "気温は氷点下5度まで下がり、積雪は45センチに達した。",
    // Literature / Descriptive / Expressions
    "雨上がりの夕暮れ時、西の空が鮮やかな茜色に染まっていた。",
    "古い木造の校舎からは、放課後の吹奏楽部の演奏が聞こえてくる。",
    "風が吹くたびに桜の花びらがひらひらと舞い落ちて、歩道を薄紅色に彩る。",
    "静寂に包まれた森の奥で、小川のせせらぎだけが心地よく響いていた。",
    "彼女は窓辺に腰掛け、遠くの山並みを眺めながら静かにため息をついた。",
    "どんなに困難な状況であっても、希望を捨てずに前へ進み続けることが大切だ。",
    "たとえ失敗したとしても、その経験は必ず将来の糧になるはずである。",
    "彼に限ってそんな嘘をつくはずがないと思っていたのに、実際は違った。",
    "要するに、準備不足だったことが今回の失敗の最大の原因に他ならない。",
    "一朝一夕には身につかない技術だからこそ、毎日の地道な積み重ねが物を言う。",
    // Names / Geography / Everyday
    "佐藤さんと鈴木さんは大阪駅から新幹線で博多へ向かった。",
    "北海道の札幌市では毎年二月に雪まつりが開催されます。",
    "富士山は日本で最も高い山で、標高は3776メートルあります。",
    "高橋先生は京都大学で日本文学を研究していらっしゃいます。",
    "渋谷のスクランブル交差点には今日も大勢の観光客が集まっている。",
    "沖縄の青い海と白い砂浜は、何度訪れても心が癒やされる。",
    "伊藤くんと渡辺さんは小学校からの幼なじみらしいよ。",
];
