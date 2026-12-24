#pragma once

#include <cstddef>
#include <cstdint>

namespace gaku {
namespace gdict {

// =================================================================================================
// `.gdict` (`GDK1`) BINARY FORMAT SPECIFICATION — BYTE-FOR-BYTE CONTRACT
// =================================================================================================
// Endianness : Little-endian everywhere.
// Alignment  : All top-level sections are 64-byte aligned (pad with 0x00 bytes).
// Zero-copy  : Store uncompressed in APK (`noCompress += "gdict"`, 4 KB ZIP aligned) and `mmap()`.
//
// FILE LAYOUT:
//   [0x00 .. 0x3F]  GDictHeader (64 bytes)
//   [aux_off]       GDictAuxHeader (64 bytes; typically immediately at 0x40)
//   [zstd_dict_off] Trained Zstd dictionary blob (`zstd_dict_len` bytes, typically 32768; 0 = none)
//   [l1_dir_off]    L1DirEntry[l1_block_count] (8 bytes each; sorted by UTF-8 bytes of key 0)
//   [key_blocks_off] Front-coded 16-key UTF-8 key blocks + LEB128 posting lists (`key_blocks_len` B)
//   [entry_meta_off] EntryMeta[entry_count] (exact 8 bytes each; direct O(1) mmap index)
//   [frame_table_off] FrameDesc[frame_count] (8 bytes each: pool_off, comp_len)
//   [payload_pool_off] Zstd-19 compressed 16 KB entry payload frames (`payload_pool_len` B)
//   [kanji_index_off] KanjiIndexEntry[kanji_count] (8 bytes each; sorted ascending by UTF-32 cp)
//   [kanji_frame_table_off] FrameDesc[kanji_frame_count] (8 bytes each)
//   [kanji_pool_off] Zstd-19 compressed 16 KB KANJIDIC2 frames
//   [multipitch_off] MultiPitchEntry[multipitch_count] (12 bytes each; sorted ascending by entry_id)
//
// FRONT-CODED KEY BLOCK ENCODING (at `key_blocks_off + L1DirEntry.block_off`):
//   u8 key_count (1..16)
//   Repeated `key_count` times:
//     u8  shared_prefix_len  (MUST be 0 for key 0; <= prev_key_len for key i > 0)
//     u8  suffix_len         (0..255; shared_prefix_len + suffix_len <= 255)
//     u8  suffix[suffix_len] (UTF-8 bytes)
//     LEB128 posting_count   (number of entry_ids matching this surface form)
//     LEB128 entry_id[0..posting_count-1]  (ordered by frequency rank ascending, NOT delta-coded)
//   NOTE: L1DirEntry.first_key_off MUST point to `[u8 suffix_len][u8 suffix...]` of key 0 inside
//   key_blocks (i.e. `block_off + 2`, since key 0 has `shared_prefix_len == 0` at `block_off + 1`).
//
// ENTRY PAYLOAD RECORD (inside each uncompressed 16 KB frame at `EntryMeta.in_block_off`):
//   LEB128 payload_len       (byte length of the record body IMMEDIATELY FOLLOWING this varint)
//   Record body (`payload_len` bytes):
//     LEB128 seq_id          (JMdict ent_seq)
//     u8     kanji_count     -> repeated: [LEB128 byte_len][utf8 kanji form]
//     u8     reading_count   -> repeated: [LEB128 byte_len][utf8 reading]
//     u8     sense_count     -> repeated:
//                              u16 pos_bits (extended POS bitmask)
//                              u8  gloss_count -> repeated: [LEB128 byte_len][utf8 gloss]
//     [optional trailing extension bytes within payload_len: reading restrictions / misc tags]
//
// KANJIDIC2 PAYLOAD RECORD (inside each uncompressed 16 KB kanji frame at `in_frame_off`):
//   LEB128 payload_len       (byte length of the record body IMMEDIATELY FOLLOWING this varint)
//   Record body (`payload_len` bytes):
//     u8  stroke_count
//     u8  grade              (0=none, 1..6, 8=joyo, 9..10=jinmeiyo)
//     u8  jlpt               (0=none, 1=N5..5=N1)
//     u16 freq               (0=unranked, 1..2501)
//     u8  onyomi_count       -> repeated: [LEB128 len][utf8]
//     u8  kunyomi_count      -> repeated: [LEB128 len][utf8]
//     u8  meaning_count      -> repeated: [LEB128 len][utf8]
//
// FRAME COMPRESSION (`FrameDesc.comp_len`):
//   Bit 31 (`kFrameRawFlag = 0x80000000u`) clear -> Zstd frame (decompressed with embedded DDict
//     if `zstd_dict_len > 0`, else standard Zstd frame without dictionary).
//   Bit 31 set -> Uncompressed raw bytes of length `(comp_len & 0x7FFFFFFFu)`.
//
// CRC32:
//   Standard IEEE 802.3 CRC32 (poly 0xEDB88320, init 0xFFFFFFFF, final XOR 0xFFFFFFFF)
//   computed over GDictHeader bytes [0x00..0x3B] (60 bytes) concatenated with GDictAuxHeader (64 B).
// =================================================================================================

constexpr uint8_t  kMagic[4] = {'G', 'D', 'K', '1'};
constexpr uint32_t kMagicU32 = 0x314B4447u;  // "GDK1" little-endian
constexpr uint16_t kFormatVersion = 1;
constexpr uint32_t kSectionAlign = 64;
constexpr uint32_t kDefaultFrameSize = 16384;   // 16 KB uncompressed frames
constexpr uint32_t kMaxKeysPerBlock = 16;
constexpr uint32_t kMaxKeyBytes = 255;
constexpr uint32_t kFrameRawFlag = 0x80000000u;

// Header flags
constexpr uint16_t kFlagHasZstdDict   = 1u << 0;
constexpr uint16_t kFlagHasKanjiDic   = 1u << 1;
constexpr uint16_t kFlagHasMultiPitch = 1u << 2;
constexpr uint16_t kFlagYomitanTerm   = 1u << 3;  // User-imported Yomitan term dictionary payload (headword/reading/tags/rules/score/glosses)
constexpr uint16_t kFlagYomitanMeta   = 1u << 4;  // User-imported Yomitan term_meta frequency/pitch dictionary payload

// 11-bit POS mask bits in EntryMeta.word0 (bits 16..26)
constexpr uint16_t kPosV1    = 1u << 0;   // Ichidan verb
constexpr uint16_t kPosV5    = 1u << 1;   // Godan verb
constexpr uint16_t kPosAdjI  = 1u << 2;   // i-adjective
constexpr uint16_t kPosAdjNa = 1u << 3;   // na-adjective
constexpr uint16_t kPosVk    = 1u << 4;   // kuru verb
constexpr uint16_t kPosVs    = 1u << 5;   // suru verb
constexpr uint16_t kPosN     = 1u << 6;   // noun
constexpr uint16_t kPosAdv   = 1u << 7;   // adverb
constexpr uint16_t kPosPrt   = 1u << 8;   // particle
constexpr uint16_t kPosAux   = 1u << 9;   // auxiliary / copula
constexpr uint16_t kPosExp   = 1u << 10;  // expression / conj / int

constexpr uint16_t kFreqUnranked = 0xFFFFu;
constexpr uint8_t  kPitchNone    = 31u;

struct GDictHeader {
    uint8_t  magic[4];            // 0x00: "GDK1"
    uint16_t version;             // 0x04: 1
    uint16_t flags;               // 0x06: kFlagHas*
    uint32_t entry_count;         // 0x08
    uint32_t form_count;          // 0x0C
    uint32_t l1_block_count;      // 0x10
    uint32_t frame_count;         // 0x14
    uint32_t kanji_count;         // 0x18
    uint32_t multipitch_count;    // 0x1C
    uint32_t zstd_dict_off;       // 0x20
    uint32_t zstd_dict_len;       // 0x24
    uint32_t l1_dir_off;          // 0x28
    uint32_t key_blocks_off;      // 0x2C
    uint32_t entry_meta_off;      // 0x30
    uint32_t frame_table_off;     // 0x34
    uint32_t aux_off;             // 0x38: offset of GDictAuxHeader (typically 64)
    uint32_t crc32;               // 0x3C: IEEE CRC32(header[0..59] || aux[0..63])
};
static_assert(sizeof(GDictHeader) == 64, "GDictHeader must be 64 bytes");

struct GDictAuxHeader {
    uint32_t key_blocks_len;        // 0x00
    uint32_t payload_pool_off;      // 0x04
    uint32_t payload_pool_len;      // 0x08
    uint32_t kanji_index_off;       // 0x0C
    uint32_t kanji_frame_count;     // 0x10
    uint32_t kanji_frame_table_off; // 0x14
    uint32_t kanji_pool_off;        // 0x18
    uint32_t kanji_pool_len;        // 0x1C
    uint32_t multipitch_off;        // 0x20
    uint32_t file_size;             // 0x24
    uint32_t frame_uncomp_size;     // 0x28 (16384)
    uint32_t reserved[5];           // 0x2C..0x3F (must be 0)
};
static_assert(sizeof(GDictAuxHeader) == 64, "GDictAuxHeader must be 64 bytes");

struct L1DirEntry {
    uint32_t first_key_off;  // Offset inside key_blocks pointing to [u8 len][utf8 bytes]
    uint32_t block_off;      // Offset inside key_blocks pointing to [u8 key_count][keys...]
};
static_assert(sizeof(L1DirEntry) == 8, "L1DirEntry must be 8 bytes");

// Exact 8-byte EntryMeta (8 entries per 64-byte L1 cache line)
struct EntryMeta {
    uint32_t word0;  // [0..15] freq_rank | [16..26] pos_mask (11b) | [27] common | [28] kana_only | [29..31] jlpt (3b: 0=none,1=N5..5=N1)
    uint32_t word1;  // [0..10] block_id (11b) | [11..24] in_block_off (14b) | [25..29] pitch_downstep (5b, 31=none) | [30] multi_pitch | [31] has_restr

    static constexpr EntryMeta pack(
        uint16_t freq_rank,
        uint16_t pos_mask,
        bool common,
        bool kana_only,
        uint8_t jlpt,
        uint16_t block_id,
        uint16_t in_block_off,
        uint8_t pitch_downstep,
        bool multi_pitch,
        bool has_restr) {
        EntryMeta m{};
        m.word0 = static_cast<uint32_t>(freq_rank)
                | (static_cast<uint32_t>(pos_mask & 0x7FFu) << 16)
                | (static_cast<uint32_t>(common ? 1u : 0u) << 27)
                | (static_cast<uint32_t>(kana_only ? 1u : 0u) << 28)
                | (static_cast<uint32_t>(jlpt & 0x7u) << 29);
        m.word1 = static_cast<uint32_t>(block_id & 0x7FFu)
                | (static_cast<uint32_t>(in_block_off & 0x3FFFu) << 11)
                | (static_cast<uint32_t>(pitch_downstep & 0x1Fu) << 25)
                | (static_cast<uint32_t>(multi_pitch ? 1u : 0u) << 30)
                | (static_cast<uint32_t>(has_restr ? 1u : 0u) << 31);
        return m;
    }

    constexpr uint16_t freq_rank() const      { return static_cast<uint16_t>(word0 & 0xFFFFu); }
    constexpr uint16_t pos_mask() const       { return static_cast<uint16_t>((word0 >> 16) & 0x7FFu); }
    constexpr bool     common() const         { return ((word0 >> 27) & 1u) != 0; }
    constexpr bool     kana_only() const      { return ((word0 >> 28) & 1u) != 0; }
    constexpr uint8_t  jlpt() const           { return static_cast<uint8_t>((word0 >> 29) & 0x7u); }

    constexpr uint16_t block_id() const       { return static_cast<uint16_t>(word1 & 0x7FFu); }
    constexpr uint16_t in_block_off() const   { return static_cast<uint16_t>((word1 >> 11) & 0x3FFFu); }
    constexpr uint8_t  pitch_downstep() const { return static_cast<uint8_t>((word1 >> 25) & 0x1Fu); }
    constexpr bool     multi_pitch() const    { return ((word1 >> 30) & 1u) != 0; }
    constexpr bool     has_restr() const      { return ((word1 >> 31) & 1u) != 0; }

    constexpr uint64_t to_u64() const {
        return static_cast<uint64_t>(word0) | (static_cast<uint64_t>(word1) << 32);
    }
};
static_assert(sizeof(EntryMeta) == 8, "EntryMeta must be exactly 8 bytes");

struct FrameDesc {
    uint32_t pool_off;  // Byte offset relative to payload_pool_off (or kanji_pool_off)
    uint32_t comp_len;  // Compressed length; bit 31 = kFrameRawFlag if stored uncompressed
};
static_assert(sizeof(FrameDesc) == 8, "FrameDesc must be 8 bytes");

struct KanjiIndexEntry {
    uint32_t codepoint;     // UTF-32 Unicode scalar value
    uint16_t frame_id;      // Index into kanji_frame_table
    uint16_t in_frame_off;  // Byte offset inside uncompressed 16 KB frame
};
static_assert(sizeof(KanjiIndexEntry) == 8, "KanjiIndexEntry must be 8 bytes");

struct MultiPitchEntry {
    uint32_t entry_id;
    uint8_t  count;        // Number of valid downsteps (1..7)
    uint8_t  downsteps[7]; // Downstep values (0..30), 0xFF unused
};
static_assert(sizeof(MultiPitchEntry) == 12, "MultiPitchEntry must be 12 bytes");

// IEEE 802.3 CRC32 helper (used for header + aux validation)
uint32_t crc32_ieee(const uint8_t* data, size_t len, uint32_t init = 0u);

// Header + Aux CRC32 calculation matching GDictHeader.crc32
inline uint32_t compute_header_crc32(const GDictHeader& hdr, const GDictAuxHeader& aux) {
    uint32_t c = crc32_ieee(reinterpret_cast<const uint8_t*>(&hdr), offsetof(GDictHeader, crc32), 0u);
    return crc32_ieee(reinterpret_cast<const uint8_t*>(&aux), sizeof(GDictAuxHeader), c);
}

// Fast LEB128 varint decoder; advances *ptr and returns decoded uint32_t (bounds-checked).
inline bool read_uleb128(const uint8_t*& ptr, const uint8_t* end, uint32_t& out) {
    uint32_t result = 0;
    uint32_t shift = 0;
    while (ptr < end && shift <= 28) {
        uint8_t b = *ptr++;
        result |= static_cast<uint32_t>(b & 0x7Fu) << shift;
        if ((b & 0x80u) == 0) {
            out = result;
            return true;
        }
        shift += 7;
    }
    return false;
}

inline uint32_t zigzag_encode(int32_t v) {
    return (static_cast<uint32_t>(v) << 1) ^ static_cast<uint32_t>(v >> 31);
}

inline int32_t zigzag_decode(uint32_t u) {
    return static_cast<int32_t>((u >> 1) ^ -static_cast<int32_t>(u & 1u));
}

// =================================================================================================
// `.gdict` (`GDK2`) UNIFIED FORMAT SPECIFICATION — OPENZL-INSPIRED SCHEMA + JP-LEX + DUAL-STREAM
// =================================================================================================
// Endianness : Little-endian everywhere; 64-byte aligned top-level sections.
//
// FILE LAYOUT:
//   [0x00 .. 0x3F]   GDict2Header (exact 64 bytes; magic = "GDK2", version = 2)
//   [schema_off]     u32 schema_len + Per-Dictionary Schema:
//                      - JMDICT_BUNDLED: pos_table[], misc_table[], pitch_table[] (idx 0 = "")
//                      - YOMITAN_AST   : dict_meta + tag_table[], style_table[], data_table[], def_tag_table[]
//   [dicts_off]      u8 num_dicts (0..2), u8 pad[3], u32 dict_len[num_dicts], raw Zstd dict bytes
//                      (JMDICT Dual-Stream: dict[0] = 16KB JP Stream A, dict[1] = 32KB EN Stream B;
//                       YOMITAN_AST: dict[0] = 32KB fastCover dict or num_dicts = 0 for <500KB dicts)
//   [key_index_off]  Gdk2KeyIndexHeader (24 B) + L1DirEntry[l1_count] + first_keys pool +
//                    FC16 key blocks (fast mmap) OR 4 KB Zstd compressed key buckets (flag bit 2).
//                    Keys are JP-Lex encoded when flag bit 1 (kGdk2FlagJpLex) is set.
//                    Per key record inside block:
//                      u8 tag = (min(lcp,15)<<4) | (multi_post<<3) | min(suffix_len,7)
//                      [if lcp==15: LEB128 lcp_extra] [if suf==7: LEB128 suf_extra]
//                      u8 suffix[suffix_len]
//                      LEB128 zigzag(entry_id[0] - prev_key_entry_id)  (prev=0 at block start)
//                      [if multi_post: LEB128 extra_cnt, extra_cnt * LEB128 zigzag(id[k]-id[k-1])]
//   [entry_meta_off] EntryMeta2[entry_count] (exact 8 B/entry; O(1) mmap freq/POS/pitch/block_loc)
//   [frame_dir_off]  Dual-Stream (flag bit 3): Gdk2DualFrameDesc[frame_count] (16 B each)
//                    Single-Stream           : FrameDesc[frame_count] (8 B each)
//   [payload_off]    Compressed 16 KB Zstd frames (Stream A+B for JMdict; Binary AST for Yomitan)
//   [aux_off]        Gdk2AuxHeader (32 B) + KANJIDIC2 index/frames + PitchOverflow / Yomitan term_meta
// =================================================================================================

constexpr uint8_t  kMagic2[4] = {'G', 'D', 'K', '2'};
constexpr uint32_t kMagic2U32 = 0x324B4447u;  // "GDK2" little-endian
constexpr uint16_t kFormatVersion2 = 2;

constexpr uint16_t kGdk2FlagYomitanAst          = 1u << 0;  // 0 = JMDICT_BUNDLED, 1 = YOMITAN_AST
constexpr uint16_t kGdk2FlagJpLex               = 1u << 1;  // Keys & JP strings use JP-Lex (JPK1)
constexpr uint16_t kGdk2FlagCompressedKeyBuckets = 1u << 2; // Key blocks stored in 4 KB Zstd buckets
constexpr uint16_t kGdk2FlagDualStreamPayload   = 1u << 3;  // Dual-Stream Columnar (Stream A JP + Stream B EN)
constexpr uint16_t kGdk2FlagHasKanjiDic         = 1u << 4;  // KANJIDIC2 index/frames present in aux
constexpr uint16_t kGdk2FlagHasTermMeta         = 1u << 5;  // Yomitan term_meta or JMdict pitch overflow in aux

// Extra 12th POS bit in EntryMeta2 (word0 bits 16..27)
constexpr uint16_t kPosPn = 1u << 11;  // Pronoun / proper noun / other

struct GDict2Header {
    uint8_t  magic[4];       // 0x00: "GDK2"
    uint16_t version;        // 0x04: 2
    uint16_t flags;          // 0x06: kGdk2Flag*
    uint32_t entry_count;    // 0x08
    uint32_t key_count;      // 0x0C
    uint32_t frame_count;    // 0x10
    uint32_t kanji_count;    // 0x14
    uint32_t schema_off;     // 0x18
    uint32_t dicts_off;      // 0x1C
    uint32_t key_index_off;  // 0x20
    uint32_t entry_meta_off; // 0x24
    uint32_t frame_dir_off;  // 0x28
    uint32_t payload_off;    // 0x2C
    uint32_t aux_off;        // 0x30
    uint32_t payload_len;    // 0x34: byte length of payload_off section
    uint32_t file_size;      // 0x38: total file size in bytes
    uint32_t header_crc32;   // 0x3C: IEEE CRC32(bytes [0x00..0x3B])
};
static_assert(sizeof(GDict2Header) == 64, "GDict2Header must be 64 bytes");

inline uint32_t compute_gdk2_header_crc32(const GDict2Header& hdr) {
    return crc32_ieee(reinterpret_cast<const uint8_t*>(&hdr), offsetof(GDict2Header, header_crc32), 0u);
}

struct Gdk2KeyIndexHeader {
    uint32_t l1_count;           // Number of FC16 blocks (mmap) or compressed key buckets
    uint32_t first_keys_off;     // Relative to key_index_off
    uint32_t first_keys_len;     // Byte length of first_keys pool
    uint32_t blocks_off;         // Relative to key_index_off
    uint32_t blocks_len;         // Byte length of blocks / compressed bucket pool
    uint32_t bucket_uncomp_size; // 0 for fast mmap FC16; e.g. 4096 for compressed key buckets
};
static_assert(sizeof(Gdk2KeyIndexHeader) == 24, "Gdk2KeyIndexHeader must be 24 bytes");

// Exact 8-byte EntryMeta2 (supports up to 65,535 x 16 KB = 1 GB raw payloads!)
struct EntryMeta2 {
    uint32_t word0;  // [0..15] freq_rank | [16..27] pos_mask (12b) | [28] common | [29..31] jlpt (3b)
    uint32_t word1;  // [0..15] block_id (16b) | [16..23] in_block_idx (8b) | [24..28] primary_pitch (5b) | [29] multi_pitch | [30] kana_only | [31] has_restr

    static constexpr EntryMeta2 pack(
        uint16_t freq_rank,
        uint16_t pos_mask,
        bool common,
        uint8_t jlpt,
        uint16_t block_id,
        uint8_t in_block_idx,
        uint8_t primary_pitch,
        bool multi_pitch,
        bool kana_only,
        bool has_restr) {
        EntryMeta2 m{};
        m.word0 = static_cast<uint32_t>(freq_rank)
                | (static_cast<uint32_t>(pos_mask & 0xFFFu) << 16)
                | (static_cast<uint32_t>(common ? 1u : 0u) << 28)
                | (static_cast<uint32_t>(jlpt & 0x7u) << 29);
        m.word1 = static_cast<uint32_t>(block_id)
                | (static_cast<uint32_t>(in_block_idx) << 16)
                | (static_cast<uint32_t>(primary_pitch & 0x1Fu) << 24)
                | (static_cast<uint32_t>(multi_pitch ? 1u : 0u) << 29)
                | (static_cast<uint32_t>(kana_only ? 1u : 0u) << 30)
                | (static_cast<uint32_t>(has_restr ? 1u : 0u) << 31);
        return m;
    }

    constexpr uint16_t freq_rank() const     { return static_cast<uint16_t>(word0 & 0xFFFFu); }
    constexpr uint16_t pos_mask() const      { return static_cast<uint16_t>((word0 >> 16) & 0xFFFu); }
    constexpr bool     common() const        { return ((word0 >> 28) & 1u) != 0; }
    constexpr uint8_t  jlpt() const          { return static_cast<uint8_t>((word0 >> 29) & 0x7u); }

    constexpr uint16_t block_id() const      { return static_cast<uint16_t>(word1 & 0xFFFFu); }
    constexpr uint8_t  in_block_idx() const  { return static_cast<uint8_t>((word1 >> 16) & 0xFFu); }
    constexpr uint8_t  primary_pitch() const { return static_cast<uint8_t>((word1 >> 24) & 0x1Fu); }
    constexpr bool     multi_pitch() const   { return ((word1 >> 29) & 1u) != 0; }
    constexpr bool     kana_only() const     { return ((word1 >> 30) & 1u) != 0; }
    constexpr bool     has_restr() const     { return ((word1 >> 31) & 1u) != 0; }

    constexpr uint64_t to_u64() const {
        return static_cast<uint64_t>(word0) | (static_cast<uint64_t>(word1) << 32);
    }
};
static_assert(sizeof(EntryMeta2) == 8, "EntryMeta2 must be exactly 8 bytes");

struct Gdk2DualFrameDesc {
    uint32_t off_a;  // Relative to payload_off (Stream A: JP + schema IDs)
    uint32_t len_a;  // Compressed length (bit 31 = kFrameRawFlag if raw)
    uint32_t off_b;  // Relative to payload_off (Stream B: English glosses)
    uint32_t len_b;  // Compressed length (bit 31 = kFrameRawFlag if raw)
};
static_assert(sizeof(Gdk2DualFrameDesc) == 16, "Gdk2DualFrameDesc must be 16 bytes");

struct Gdk2AuxHeader {
    uint32_t kanji_index_off;       // File offset of KanjiIndexEntry[kanji_count]
    uint32_t kanji_frame_count;     // Number of KANJIDIC2 frames
    uint32_t kanji_frame_table_off; // File offset of FrameDesc[kanji_frame_count]
    uint32_t kanji_pool_off;        // File offset of compressed KANJIDIC2 pool
    uint32_t kanji_pool_len;        // Byte length of KANJIDIC2 pool
    uint32_t extra_off;             // File offset of PitchOverflow (JMdict) or TermMeta table (Yomitan)
    uint32_t extra_len;             // Byte length of extra section
    uint32_t extra_count;           // Number of records in extra section
};
static_assert(sizeof(Gdk2AuxHeader) == 32, "Gdk2AuxHeader must be 32 bytes");

}  // namespace gdict
}  // namespace gaku
