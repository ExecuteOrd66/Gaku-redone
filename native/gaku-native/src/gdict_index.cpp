#include "gaku_native/gdict_index.h"
#include "gaku_native/jp_lex.h"
#include "gaku_native/mca_markers.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "zstd.h"

namespace gaku {
namespace gdict {

// =================================================================================================
// IEEE 802.3 CRC32
// =================================================================================================

uint32_t crc32_ieee(const uint8_t* data, size_t len, uint32_t init) {
    uint32_t crc = ~init;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
        for (int b = 0; b < 8; ++b) {
            uint32_t mask = -(crc & 1u);
            crc = (crc >> 1) ^ (0xEDB88320u & mask);
        }
    }
    return ~crc;
}

// =================================================================================================
// Helpers & Branchless CSEL Binary Searches
// =================================================================================================

namespace {

GAKU_ALWAYS_INLINE int compare_bytes(const uint8_t* a, uint32_t a_len,
                                     const uint8_t* b, uint32_t b_len) {
    const uint32_t n = a_len < b_len ? a_len : b_len;
    if (n > 0) {
        int c = std::memcmp(a, b, n);
        if (c != 0) return c;
    }
    if (a_len < b_len) return -1;
    if (a_len > b_len) return 1;
    return 0;
}

GAKU_ALWAYS_INLINE size_t utf8_next_char(const uint8_t* s, size_t len, size_t pos) {
    if (pos >= len) return len;
    uint8_t c = s[pos];
    size_t step = 1;
    if ((c & 0x80u) == 0x00u) step = 1;
    else if ((c & 0xE0u) == 0xC0u) step = 2;
    else if ((c & 0xF0u) == 0xE0u) step = 3;
    else if ((c & 0xF8u) == 0xF0u) step = 4;
    return (pos + step <= len) ? (pos + step) : len;
}

void append_json_escaped(std::string& out, const char* s, size_t len) {
    out.push_back('"');
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b";  break;
            case '\f': out += "\\f";  break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    out.push_back('"');
}

void append_json_escaped(std::string& out, const std::string& s) {
    append_json_escaped(out, s.data(), s.size());
}

void append_i64(std::string& out, int64_t v) {
    char buf[32];
    int n = std::snprintf(buf, sizeof(buf), "%lld", static_cast<long long>(v));
    if (n > 0) out.append(buf, static_cast<size_t>(n));
}

bool read_str_table(const uint8_t*& ptr, const uint8_t* end, std::vector<std::string>& tbl) {
    uint32_t cnt = 0;
    if (!read_uleb128(ptr, end, cnt)) return false;
    tbl.clear();
    tbl.resize(cnt);
    for (uint32_t i = 0; i < cnt; ++i) {
        uint32_t len = 0;
        if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
        tbl[i].assign(reinterpret_cast<const char*>(ptr), len);
        ptr += len;
    }
    return true;
}

}  // namespace

int32_t l1_branchless_find_block(
    const L1DirEntry* GAKU_RESTRICT l1_dir,
    uint32_t l1_count,
    const uint8_t* GAKU_RESTRICT key_blocks,
    uint32_t key_blocks_len,
    const uint8_t* GAKU_RESTRICT query,
    uint32_t query_len) {
    if (!l1_dir || l1_count == 0 || !key_blocks || !query) return -1;

    auto key_le_query = [&](uint32_t idx) -> bool {
        const uint32_t off = l1_dir[idx].first_key_off;
        if (GAKU_UNLIKELY(off >= key_blocks_len)) return false;
        const uint32_t klen = key_blocks[off];
        if (GAKU_UNLIKELY(off + 1 + klen > key_blocks_len)) return false;
        return compare_bytes(key_blocks + off + 1, klen, query, query_len) <= 0;
    };

    if (!key_le_query(0)) return -1;

    size_t base = 0;
    size_t len = l1_count;
    while (len > 1) {
        const size_t half = len >> 1;
        const size_t mid = base + half;
        const bool le = key_le_query(static_cast<uint32_t>(mid));
        base = le ? mid : base;
        len -= half;
    }
    return static_cast<int32_t>(base);
}

int32_t kanji_branchless_find(
    const KanjiIndexEntry* GAKU_RESTRICT entries,
    uint32_t count,
    uint32_t codepoint) {
    if (!entries || count == 0) return -1;

    const uint64_t* base = reinterpret_cast<const uint64_t*>(entries);
    size_t len = count;
    while (len > 1) {
        GAKU_MCA_BEGIN("gdict_kanji_bsearch_csel");
        const size_t half = len >> 1;
        const uint32_t mid_cp = static_cast<uint32_t>(base[half]);
        base += (mid_cp <= codepoint) ? half : 0;
        len -= half;
        GAKU_MCA_END("gdict_kanji_bsearch_csel");
    }
    const int32_t idx = static_cast<int32_t>(base - reinterpret_cast<const uint64_t*>(entries));
    return (entries[idx].codepoint == codepoint) ? idx : -1;
}

int32_t multipitch_branchless_find(
    const MultiPitchEntry* GAKU_RESTRICT entries,
    uint32_t count,
    uint32_t entry_id) {
    if (!entries || count == 0) return -1;

    const MultiPitchEntry* base = entries;
    size_t len = count;
    while (len > 1) {
        const size_t half = len >> 1;
        const MultiPitchEntry* mid = base + half;
        const size_t step = static_cast<size_t>(mid->entry_id <= entry_id) * half;
        base += step;
        len -= half;
    }
    const int32_t idx = static_cast<int32_t>(base - entries);
    return (entries[idx].entry_id == entry_id) ? idx : -1;
}

// =================================================================================================
// GDictIndex Lifecycle
// =================================================================================================

GDictIndex::~GDictIndex() {
    close();
}

void GDictIndex::close() {
    for (int i = 0; i < 2; ++i) {
        if (ddict_[i]) {
            ZSTD_freeDDict(ddict_[i]);
            ddict_[i] = nullptr;
        }
    }
    if (dctx_) {
        ZSTD_freeDCtx(dctx_);
        dctx_ = nullptr;
    }
    if (mmap_addr_ && mmap_addr_ != MAP_FAILED) {
        munmap(mmap_addr_, mmap_size_);
    }
    mmap_addr_ = nullptr;
    mmap_size_ = 0;
    base_ = nullptr;
    size_ = 0;
    format_version_ = 0;

    l1_dir_ = nullptr;
    key_blocks_ = nullptr;
    entry_meta_ = nullptr;
    entry_meta2_ = nullptr;
    frame_table_ = nullptr;
    dual_frame_dir_ = nullptr;
    payload_pool_ = nullptr;
    kanji_index_ = nullptr;
    kanji_frame_table_ = nullptr;
    kanji_pool_ = nullptr;
    multipitch_ = nullptr;
    gdk2_first_keys_ = nullptr;
    gdk2_key_blocks_ = nullptr;
    gdk2_extra_ = nullptr;

    jmdict_schema_ = JmdictSchema{};
    yomitan_schema_ = YomitanSchema{};

    cache_storage_.clear();
    lru_head_ = -1;
    lru_tail_ = -1;
    lru_used_ = 0;
    cache_hits_ = 0;
    cache_misses_ = 0;
}

bool GDictIndex::open_fd(int fd, uint64_t offset, uint64_t length) {
    close();
    if (fd < 0 || length < 64) return false;

    const long page_size = sysconf(_SC_PAGESIZE);
    const uint64_t ps = (page_size > 0) ? static_cast<uint64_t>(page_size) : 4096u;
    const uint64_t aligned_off = (offset / ps) * ps;
    const uint64_t delta = offset - aligned_off;
    const size_t map_len = static_cast<size_t>(length + delta);

    void* addr = mmap(nullptr, map_len, PROT_READ, MAP_PRIVATE, fd, static_cast<off_t>(aligned_off));
    if (addr == MAP_FAILED) return false;

    mmap_addr_ = static_cast<uint8_t*>(addr);
    mmap_size_ = map_len;
    if (!init_from_mapped(mmap_addr_ + delta, static_cast<size_t>(length))) {
        close();
        return false;
    }
    return true;
}

bool GDictIndex::open_path(const char* path) {
    if (!path) return false;
    int fd = ::open(path, O_RDONLY);
    if (fd < 0) return false;
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        ::close(fd);
        return false;
    }
    bool ok = open_fd(fd, 0, static_cast<uint64_t>(st.st_size));
    ::close(fd);
    return ok;
}

bool GDictIndex::open_memory(const uint8_t* data, size_t length) {
    close();
    if (!data || length < 64) return false;
    return init_from_mapped(data, length);
}

void GDictIndex::init_lru_cache(uint32_t slot_capacity) {
    cache_slot_size_ = slot_capacity;
    cache_storage_.resize(static_cast<size_t>(kLruCacheSlots) * cache_slot_size_);
    for (uint32_t i = 0; i < kLruCacheSlots; ++i) lru_slots_[i] = LruSlot{};
    for (uint32_t i = 0; i < kLruHashSize; ++i) {
        hash_keys_[i] = 0xFFFFFFFFu;
        hash_vals_[i] = -1;
    }
    lru_head_ = -1;
    lru_tail_ = -1;
    lru_used_ = 0;
    cache_hits_ = 0;
    cache_misses_ = 0;
}

bool GDictIndex::init_from_mapped(const uint8_t* data, size_t length) {
    if (length >= sizeof(GDict2Header) && std::memcmp(data, kMagic2, 4) == 0) {
        return init_gdk2(data, length);
    }
    if (length >= sizeof(GDictHeader) + sizeof(GDictAuxHeader) && std::memcmp(data, kMagic, 4) == 0) {
        return init_gdk1(data, length);
    }
    return false;
}

bool GDictIndex::init_gdk1(const uint8_t* data, size_t length) {
    std::memcpy(&hdr_, data, sizeof(GDictHeader));
    if (hdr_.version != kFormatVersion) return false;
    if (hdr_.aux_off < sizeof(GDictHeader) ||
        static_cast<uint64_t>(hdr_.aux_off) + sizeof(GDictAuxHeader) > length) {
        return false;
    }
    std::memcpy(&aux_, data + hdr_.aux_off, sizeof(GDictAuxHeader));
    if (hdr_.crc32 != compute_header_crc32(hdr_, aux_)) return false;

    auto check = [&](uint64_t off, uint64_t sz) -> bool {
        return off <= length && sz <= length - off;
    };
    if (hdr_.zstd_dict_len > 0 && !check(hdr_.zstd_dict_off, hdr_.zstd_dict_len)) return false;
    if (!check(hdr_.l1_dir_off, static_cast<uint64_t>(hdr_.l1_block_count) * sizeof(L1DirEntry))) return false;
    if (!check(hdr_.key_blocks_off, aux_.key_blocks_len)) return false;
    if (!check(hdr_.entry_meta_off, static_cast<uint64_t>(hdr_.entry_count) * sizeof(EntryMeta))) return false;
    if (!check(hdr_.frame_table_off, static_cast<uint64_t>(hdr_.frame_count) * sizeof(FrameDesc))) return false;
    if (!check(aux_.payload_pool_off, aux_.payload_pool_len)) return false;
    if (hdr_.kanji_count > 0) {
        if (!check(aux_.kanji_index_off, static_cast<uint64_t>(hdr_.kanji_count) * sizeof(KanjiIndexEntry))) return false;
        if (!check(aux_.kanji_frame_table_off, static_cast<uint64_t>(aux_.kanji_frame_count) * sizeof(FrameDesc))) return false;
        if (!check(aux_.kanji_pool_off, aux_.kanji_pool_len)) return false;
    }
    if (hdr_.multipitch_count > 0) {
        if (!check(aux_.multipitch_off, static_cast<uint64_t>(hdr_.multipitch_count) * sizeof(MultiPitchEntry))) return false;
    }
    if (aux_.frame_uncomp_size == 0 || aux_.frame_uncomp_size > 65536) return false;

    base_ = data;
    size_ = length;
    format_version_ = 1;

    l1_dir_ = reinterpret_cast<const L1DirEntry*>(base_ + hdr_.l1_dir_off);
    key_blocks_ = base_ + hdr_.key_blocks_off;
    entry_meta_ = reinterpret_cast<const EntryMeta*>(base_ + hdr_.entry_meta_off);
    frame_table_ = reinterpret_cast<const FrameDesc*>(base_ + hdr_.frame_table_off);
    payload_pool_ = base_ + aux_.payload_pool_off;
    if (hdr_.kanji_count > 0) {
        kanji_index_ = reinterpret_cast<const KanjiIndexEntry*>(base_ + aux_.kanji_index_off);
        kanji_frame_table_ = reinterpret_cast<const FrameDesc*>(base_ + aux_.kanji_frame_table_off);
        kanji_pool_ = base_ + aux_.kanji_pool_off;
    }
    if (hdr_.multipitch_count > 0) {
        multipitch_ = reinterpret_cast<const MultiPitchEntry*>(base_ + aux_.multipitch_off);
    }

    dctx_ = ZSTD_createDCtx();
    if (!dctx_) return false;
    if (hdr_.zstd_dict_len > 0) {
        ddict_[0] = ZSTD_createDDict(base_ + hdr_.zstd_dict_off, hdr_.zstd_dict_len);
        if (!ddict_[0]) return false;
    }

    init_lru_cache(aux_.frame_uncomp_size);
    return true;
}

bool GDictIndex::init_gdk2(const uint8_t* data, size_t length) {
    std::memcpy(&hdr2_, data, sizeof(GDict2Header));
    if (hdr2_.version != kFormatVersion2) return false;
    if (hdr2_.header_crc32 != compute_gdk2_header_crc32(hdr2_)) return false;

    auto check = [&](uint64_t off, uint64_t sz) -> bool {
        return off <= length && sz <= length - off;
    };

    // 1. Parse Per-Dictionary Schema Section
    if (!check(hdr2_.schema_off, 4)) return false;
    uint32_t schema_len = 0;
    std::memcpy(&schema_len, data + hdr2_.schema_off, 4);
    if (!check(static_cast<uint64_t>(hdr2_.schema_off) + 4, schema_len)) return false;
    const uint8_t* s_ptr = data + hdr2_.schema_off + 4;
    const uint8_t* s_end = s_ptr + schema_len;

    if (hdr2_.flags & kGdk2FlagYomitanAst) {
        if (!yomitan_schema_.deserialize(s_ptr, schema_len)) return false;
    } else {
        if (!read_str_table(s_ptr, s_end, jmdict_schema_.pos_table)) return false;
        if (!read_str_table(s_ptr, s_end, jmdict_schema_.misc_table)) return false;
        if (!read_str_table(s_ptr, s_end, jmdict_schema_.pitch_table)) return false;
    }

    // 2. Parse Trained Zstd Dictionaries Section
    if (!check(hdr2_.dicts_off, 4)) return false;
    const uint8_t num_dicts = data[hdr2_.dicts_off];
    if (num_dicts > 2) return false;
    uint64_t dpos = static_cast<uint64_t>(hdr2_.dicts_off) + 4;
    if (!check(dpos, static_cast<uint64_t>(num_dicts) * 4)) return false;
    uint32_t dict_lens[2] = {0, 0};
    for (uint8_t i = 0; i < num_dicts; ++i) {
        std::memcpy(&dict_lens[i], data + dpos + i * 4, 4);
    }
    dpos += static_cast<uint64_t>(num_dicts) * 4;

    dctx_ = ZSTD_createDCtx();
    if (!dctx_) return false;
    for (uint8_t i = 0; i < num_dicts; ++i) {
        if (!check(dpos, dict_lens[i])) return false;
        if (dict_lens[i] > 0) {
            ddict_[i] = ZSTD_createDDict(data + dpos, dict_lens[i]);
            if (!ddict_[i]) return false;
        }
        dpos += dict_lens[i];
    }

    // 3. Key Index Section
    if (!check(hdr2_.key_index_off, sizeof(Gdk2KeyIndexHeader))) return false;
    std::memcpy(&gdk2_kidx_, data + hdr2_.key_index_off, sizeof(Gdk2KeyIndexHeader));
    const uint64_t l1_off = static_cast<uint64_t>(hdr2_.key_index_off) + sizeof(Gdk2KeyIndexHeader);
    if (!check(l1_off, static_cast<uint64_t>(gdk2_kidx_.l1_count) * sizeof(L1DirEntry))) return false;
    if (!check(static_cast<uint64_t>(hdr2_.key_index_off) + gdk2_kidx_.first_keys_off, gdk2_kidx_.first_keys_len)) return false;
    if (!check(static_cast<uint64_t>(hdr2_.key_index_off) + gdk2_kidx_.blocks_off, gdk2_kidx_.blocks_len)) return false;

    l1_dir_ = reinterpret_cast<const L1DirEntry*>(data + l1_off);
    gdk2_first_keys_ = data + hdr2_.key_index_off + gdk2_kidx_.first_keys_off;
    gdk2_key_blocks_ = data + hdr2_.key_index_off + gdk2_kidx_.blocks_off;

    // 4. EntryMeta2 + Frame Directory + Payload Pool
    if (!check(hdr2_.entry_meta_off, static_cast<uint64_t>(hdr2_.entry_count) * sizeof(EntryMeta2))) return false;
    entry_meta2_ = reinterpret_cast<const EntryMeta2*>(data + hdr2_.entry_meta_off);

    if (hdr2_.flags & kGdk2FlagDualStreamPayload) {
        if (!check(hdr2_.frame_dir_off, static_cast<uint64_t>(hdr2_.frame_count) * sizeof(Gdk2DualFrameDesc))) return false;
        dual_frame_dir_ = reinterpret_cast<const Gdk2DualFrameDesc*>(data + hdr2_.frame_dir_off);
    } else {
        if (!check(hdr2_.frame_dir_off, static_cast<uint64_t>(hdr2_.frame_count) * sizeof(FrameDesc))) return false;
        frame_table_ = reinterpret_cast<const FrameDesc*>(data + hdr2_.frame_dir_off);
    }
    if (!check(hdr2_.payload_off, hdr2_.payload_len)) return false;
    payload_pool_ = data + hdr2_.payload_off;

    // 5. Aux Section (KANJIDIC2 + PitchOverflow / Yomitan term_meta)
    if (!check(hdr2_.aux_off, sizeof(Gdk2AuxHeader))) return false;
    std::memcpy(&gdk2_aux_, data + hdr2_.aux_off, sizeof(Gdk2AuxHeader));

    if (hdr2_.kanji_count > 0) {
        if (!check(gdk2_aux_.kanji_index_off, static_cast<uint64_t>(hdr2_.kanji_count) * sizeof(KanjiIndexEntry))) return false;
        if (!check(gdk2_aux_.kanji_frame_table_off, static_cast<uint64_t>(gdk2_aux_.kanji_frame_count) * sizeof(FrameDesc))) return false;
        if (!check(gdk2_aux_.kanji_pool_off, gdk2_aux_.kanji_pool_len)) return false;
        kanji_index_ = reinterpret_cast<const KanjiIndexEntry*>(data + gdk2_aux_.kanji_index_off);
        kanji_frame_table_ = reinterpret_cast<const FrameDesc*>(data + gdk2_aux_.kanji_frame_table_off);
        kanji_pool_ = data + gdk2_aux_.kanji_pool_off;
    }
    if (gdk2_aux_.extra_len > 0) {
        if (!check(gdk2_aux_.extra_off, gdk2_aux_.extra_len)) return false;
        gdk2_extra_ = data + gdk2_aux_.extra_off;
        if (!(hdr2_.flags & kGdk2FlagYomitanAst) && gdk2_aux_.extra_count > 0) {
            if (gdk2_aux_.extra_len >= static_cast<uint64_t>(gdk2_aux_.extra_count) * sizeof(MultiPitchEntry)) {
                multipitch_ = reinterpret_cast<const MultiPitchEntry*>(gdk2_extra_);
            }
        }
    }

    base_ = data;
    size_ = length;
    format_version_ = 2;
    init_lru_cache(kDefaultFrameSize);
    return true;
}

GDictStats GDictIndex::stats() const {
    std::lock_guard<std::mutex> lk(cache_mu_);
    GDictStats s{};
    if (format_version_ == 2) {
        s.entry_count = hdr2_.entry_count;
        s.form_count = hdr2_.key_count;
        s.l1_block_count = gdk2_kidx_.l1_count;
        s.frame_count = hdr2_.frame_count;
        s.kanji_count = hdr2_.kanji_count;
        s.multipitch_count = (hdr2_.flags & kGdk2FlagYomitanAst) ? 0 : gdk2_aux_.extra_count;
    } else {
        s.entry_count = hdr_.entry_count;
        s.form_count = hdr_.form_count;
        s.l1_block_count = hdr_.l1_block_count;
        s.frame_count = hdr_.frame_count;
        s.kanji_count = hdr_.kanji_count;
        s.multipitch_count = hdr_.multipitch_count;
    }
    s.cache_hits = cache_hits_;
    s.cache_misses = cache_misses_;
    return s;
}

// =================================================================================================
// Key Index Lookup (GDK1 + GDK2 JP-Lex FC16 & 4 KB Zstd Buckets)
// =================================================================================================

bool GDictIndex::scan_gdk1_key_block(
    uint32_t block_idx,
    const uint8_t* query,
    uint32_t query_len,
    std::vector<uint32_t>& out_ids) const {
    if (block_idx >= hdr_.l1_block_count) return false;
    const uint32_t off = l1_dir_[block_idx].block_off;
    if (off >= aux_.key_blocks_len) return false;

    const uint8_t* ptr = key_blocks_ + off;
    const uint8_t* end = key_blocks_ + aux_.key_blocks_len;
    if (ptr >= end) return false;

    const uint8_t key_count = *ptr++;
    uint8_t cur_key[kMaxKeyBytes];
    uint32_t cur_len = 0;

    for (uint8_t i = 0; i < key_count; ++i) {
        if (ptr + 2 > end) return false;
        const uint8_t shared = *ptr++;
        const uint8_t suffix = *ptr++;
        if (shared > cur_len || static_cast<uint32_t>(shared) + suffix > kMaxKeyBytes || ptr + suffix > end) {
            return false;
        }
        std::memcpy(cur_key + shared, ptr, suffix);
        ptr += suffix;
        cur_len = static_cast<uint32_t>(shared) + suffix;

        uint32_t posting_count = 0;
        if (!read_uleb128(ptr, end, posting_count)) return false;

        const int cmp = compare_bytes(cur_key, cur_len, query, query_len);
        if (cmp == 0) {
            out_ids.reserve(out_ids.size() + posting_count);
            for (uint32_t p = 0; p < posting_count; ++p) {
                uint32_t eid = 0;
                if (!read_uleb128(ptr, end, eid)) return false;
                out_ids.push_back(eid);
            }
            return true;
        }
        if (cmp > 0) return false;
        for (uint32_t p = 0; p < posting_count; ++p) {
            uint32_t dummy = 0;
            if (!read_uleb128(ptr, end, dummy)) return false;
        }
    }
    return false;
}

int32_t GDictIndex::gdk2_find_l1_block(const uint8_t* query, uint32_t query_len) const {
    if (!l1_dir_ || gdk2_kidx_.l1_count == 0 || !gdk2_first_keys_) return -1;

    auto key_le_query = [&](uint32_t idx) -> bool {
        const uint32_t off = l1_dir_[idx].first_key_off;
        if (GAKU_UNLIKELY(off >= gdk2_kidx_.first_keys_len)) return false;
        const uint8_t* p = gdk2_first_keys_ + off;
        const uint8_t* e = gdk2_first_keys_ + gdk2_kidx_.first_keys_len;
        uint32_t klen = 0;
        if (!read_uleb128(p, e, klen) || static_cast<size_t>(e - p) < klen) return false;
        return compare_bytes(p, klen, query, query_len) <= 0;
    };

    if (!key_le_query(0)) return -1;

    size_t base = 0;
    size_t len = gdk2_kidx_.l1_count;
    while (len > 1) {
        const size_t half = len >> 1;
        const size_t mid = base + half;
        const bool le = key_le_query(static_cast<uint32_t>(mid));
        base = le ? mid : base;
        len -= half;
    }
    return static_cast<int32_t>(base);
}

bool GDictIndex::scan_gdk2_key_block(
    uint32_t block_idx,
    const uint8_t* query,
    uint32_t query_len,
    std::vector<uint32_t>& out_ids) const {
    if (block_idx >= gdk2_kidx_.l1_count) return false;

    const uint8_t* ptr = nullptr;
    const uint8_t* end = nullptr;
    uint32_t key_count = 0;
    std::unique_lock<std::mutex> lk(cache_mu_, std::defer_lock);

    if (hdr2_.flags & kGdk2FlagCompressedKeyBuckets) {
        const uint32_t boff = l1_dir_[block_idx].block_off;
        const uint32_t bend = (block_idx + 1 < gdk2_kidx_.l1_count)
            ? l1_dir_[block_idx + 1].block_off
            : gdk2_kidx_.blocks_len;
        if (boff >= bend || bend > gdk2_kidx_.blocks_len) return false;

        FrameDesc fd{boff, bend - boff};
        lk.lock();
        uint32_t frame_len = 0;
        const uint8_t* buf = get_or_decompress_frame_locked(
            kKeyBucketCacheTag | block_idx, fd, gdk2_key_blocks_, gdk2_kidx_.blocks_len, ddict_[0], frame_len);
        if (!buf || frame_len < 2) return false;
        uint16_t kc16 = 0;
        std::memcpy(&kc16, buf, 2);
        key_count = kc16;
        ptr = buf + 2;
        end = buf + frame_len;
    } else {
        const uint32_t boff = l1_dir_[block_idx].block_off;
        if (boff >= gdk2_kidx_.blocks_len) return false;
        ptr = gdk2_key_blocks_ + boff;
        end = gdk2_key_blocks_ + gdk2_kidx_.blocks_len;
        if (ptr >= end) return false;
        key_count = *ptr++;
    }

    uint8_t cur_key[kMaxKeyBytes * 3];
    uint32_t cur_len = 0;
    int32_t prev_eid = 0;

    for (uint32_t i = 0; i < key_count; ++i) {
        if (ptr >= end) return false;
        const uint8_t tag = *ptr++;
        uint32_t lcp = (tag >> 4) & 0x0Fu;
        const bool multi_post = ((tag >> 3) & 1u) != 0;
        uint32_t suf = tag & 0x07u;

        if (lcp == 15) {
            uint32_t extra = 0;
            if (!read_uleb128(ptr, end, extra)) return false;
            lcp += extra;
        }
        if (suf == 7) {
            uint32_t extra = 0;
            if (!read_uleb128(ptr, end, extra)) return false;
            suf += extra;
        }
        if (lcp > cur_len || lcp + suf > sizeof(cur_key) || static_cast<size_t>(end - ptr) < suf) {
            return false;
        }
        std::memcpy(cur_key + lcp, ptr, suf);
        ptr += suf;
        cur_len = lcp + suf;

        uint32_t z0 = 0;
        if (!read_uleb128(ptr, end, z0)) return false;
        const int32_t eid0 = prev_eid + zigzag_decode(z0);
        prev_eid = eid0;

        uint32_t extra_posts = 0;
        if (multi_post) {
            if (!read_uleb128(ptr, end, extra_posts)) return false;
        }

        const int cmp = compare_bytes(cur_key, cur_len, query, query_len);
        if (cmp == 0) {
            out_ids.push_back(static_cast<uint32_t>(eid0));
            int32_t last = eid0;
            for (uint32_t p = 0; p < extra_posts; ++p) {
                uint32_t zp = 0;
                if (!read_uleb128(ptr, end, zp)) return false;
                last += zigzag_decode(zp);
                out_ids.push_back(static_cast<uint32_t>(last));
            }
            return true;
        }
        if (cmp > 0) return false;
        for (uint32_t p = 0; p < extra_posts; ++p) {
            uint32_t dummy = 0;
            if (!read_uleb128(ptr, end, dummy)) return false;
        }
    }
    return false;
}

size_t GDictIndex::lookup_exact(const char* utf8, size_t len, std::vector<uint32_t>& out_ids) const {
    if (!base_ || !utf8 || len == 0 || len > kMaxKeyBytes) return 0;

    const size_t before = out_ids.size();
    if (format_version_ == 1) {
        if (hdr_.l1_block_count == 0) return 0;
        const auto* q = reinterpret_cast<const uint8_t*>(utf8);
        const int32_t blk = l1_branchless_find_block(
            l1_dir_, hdr_.l1_block_count, key_blocks_, aux_.key_blocks_len, q, static_cast<uint32_t>(len));
        if (blk >= 0) scan_gdk1_key_block(static_cast<uint32_t>(blk), q, static_cast<uint32_t>(len), out_ids);
        return out_ids.size() - before;
    }

    // GDK2 path (JP-Lex or UTF-8)
    uint8_t jplex_buf[kMaxKeyBytes * 3];
    const uint8_t* q = reinterpret_cast<const uint8_t*>(utf8);
    uint32_t qlen = static_cast<uint32_t>(len);
    if (hdr2_.flags & kGdk2FlagJpLex) {
        qlen = static_cast<uint32_t>(jp_lex_encode(q, len, jplex_buf));
        q = jplex_buf;
    }
    const int32_t blk = gdk2_find_l1_block(q, qlen);
    if (blk >= 0) scan_gdk2_key_block(static_cast<uint32_t>(blk), q, qlen, out_ids);
    return out_ids.size() - before;
}

size_t GDictIndex::lookup_prefixes(
    const char* utf8,
    size_t len,
    size_t max_bytes,
    std::vector<PrefixMatch>& out_matches) const {
    if (!base_ || !utf8 || len == 0) return 0;
    const size_t lim = std::min({len, max_bytes, static_cast<size_t>(kMaxKeyBytes)});
    const auto* text = reinterpret_cast<const uint8_t*>(utf8);
    const size_t before = out_matches.size();

    if (format_version_ == 1) {
        if (hdr_.l1_block_count == 0) return 0;
        size_t pos = 0;
        int32_t hint_blk = -1;
        while (pos < lim) {
            pos = utf8_next_char(text, lim, pos);
            const uint32_t plen = static_cast<uint32_t>(pos);
            int32_t blk = -1;
            if (hint_blk >= 0) {
                uint32_t next_b = static_cast<uint32_t>(hint_blk) + 1;
                bool in_same = (next_b >= hdr_.l1_block_count);
                if (!in_same) {
                    const uint32_t noff = l1_dir_[next_b].first_key_off;
                    if (noff < aux_.key_blocks_len) {
                        const uint32_t nlen = key_blocks_[noff];
                        if (noff + 1 + nlen <= aux_.key_blocks_len &&
                            compare_bytes(text, plen, key_blocks_ + noff + 1, nlen) < 0) {
                            in_same = true;
                        }
                    }
                }
                if (in_same) blk = hint_blk;
            }
            if (blk < 0) {
                blk = l1_branchless_find_block(
                    l1_dir_, hdr_.l1_block_count, key_blocks_, aux_.key_blocks_len, text, plen);
                hint_blk = blk;
            }
            if (blk < 0) continue;
            std::vector<uint32_t> ids;
            if (scan_gdk1_key_block(static_cast<uint32_t>(blk), text, plen, ids) && !ids.empty()) {
                out_matches.push_back(PrefixMatch{plen, std::move(ids)});
            }
        }
        return out_matches.size() - before;
    }

    // GDK2: monotonically increasing JP-Lex prefixes!
    uint8_t jplex_buf[kMaxKeyBytes * 3];
    size_t pos = 0;
    size_t jpos = 0;
    int32_t hint_blk = -1;
    const bool use_jplex = (hdr2_.flags & kGdk2FlagJpLex) != 0;

    while (pos < lim) {
        const size_t next_pos = utf8_next_char(text, lim, pos);
        if (use_jplex) {
            jpos += jp_lex_encode(text + pos, next_pos - pos, jplex_buf + jpos);
        }
        pos = next_pos;

        const uint8_t* q = use_jplex ? jplex_buf : text;
        const uint32_t qlen = static_cast<uint32_t>(use_jplex ? jpos : pos);

        int32_t blk = -1;
        if (hint_blk >= 0) {
            uint32_t next_b = static_cast<uint32_t>(hint_blk) + 1;
            bool in_same = (next_b >= gdk2_kidx_.l1_count);
            if (!in_same) {
                const uint32_t noff = l1_dir_[next_b].first_key_off;
                if (noff < gdk2_kidx_.first_keys_len) {
                    const uint8_t* p = gdk2_first_keys_ + noff;
                    const uint8_t* e = gdk2_first_keys_ + gdk2_kidx_.first_keys_len;
                    uint32_t nlen = 0;
                    if (read_uleb128(p, e, nlen) && static_cast<size_t>(e - p) >= nlen &&
                        compare_bytes(q, qlen, p, nlen) < 0) {
                        in_same = true;
                    }
                }
            }
            if (in_same) blk = hint_blk;
        }
        if (blk < 0) {
            blk = gdk2_find_l1_block(q, qlen);
            hint_blk = blk;
        }
        if (blk < 0) continue;

        std::vector<uint32_t> ids;
        if (scan_gdk2_key_block(static_cast<uint32_t>(blk), q, qlen, ids) && !ids.empty()) {
            out_matches.push_back(PrefixMatch{static_cast<uint32_t>(pos), std::move(ids)});
        }
    }
    return out_matches.size() - before;
}

bool GDictIndex::get_entry_meta(uint32_t entry_id, EntryMeta& out_meta) const {
    if (!base_ || format_version_ != 1 || entry_id >= hdr_.entry_count) return false;
    out_meta = entry_meta_[entry_id];
    return true;
}

bool GDictIndex::get_entry_meta2(uint32_t entry_id, EntryMeta2& out_meta) const {
    if (!base_ || format_version_ != 2 || entry_id >= hdr2_.entry_count) return false;
    out_meta = entry_meta2_[entry_id];
    return true;
}

bool GDictIndex::get_entry_meta_u64(uint32_t entry_id, uint64_t& out_u64) const {
    if (!base_) return false;
    if (format_version_ == 2) {
        if (entry_id >= hdr2_.entry_count) return false;
        out_u64 = entry_meta2_[entry_id].to_u64();
        return true;
    }
    if (entry_id >= hdr_.entry_count) return false;
    out_u64 = entry_meta_[entry_id].to_u64();
    return true;
}

// =================================================================================================
// 64-Slot (1 MB) LRU Decoded Frame Cache
// =================================================================================================

int16_t GDictIndex::lru_find_locked(uint32_t key) const {
    uint32_t h = (key * 2654435761u) & (kLruHashSize - 1);
    for (uint32_t probe = 0; probe < kLruHashSize; ++probe) {
        uint32_t slot_h = (h + probe) & (kLruHashSize - 1);
        int16_t v = hash_vals_[slot_h];
        if (v == -1) return -1;
        if (v >= 0 && hash_keys_[slot_h] == key) return v;
    }
    return -1;
}

void GDictIndex::lru_hash_insert_locked(uint32_t key, int16_t slot) const {
    uint32_t h = (key * 2654435761u) & (kLruHashSize - 1);
    for (uint32_t probe = 0; probe < kLruHashSize; ++probe) {
        uint32_t slot_h = (h + probe) & (kLruHashSize - 1);
        if (hash_vals_[slot_h] < 0) {
            hash_keys_[slot_h] = key;
            hash_vals_[slot_h] = slot;
            return;
        }
    }
}

void GDictIndex::lru_hash_remove_locked(uint32_t key) const {
    uint32_t h = (key * 2654435761u) & (kLruHashSize - 1);
    for (uint32_t probe = 0; probe < kLruHashSize; ++probe) {
        uint32_t slot_h = (h + probe) & (kLruHashSize - 1);
        int16_t v = hash_vals_[slot_h];
        if (v == -1) return;
        if (v >= 0 && hash_keys_[slot_h] == key) {
            hash_vals_[slot_h] = -2;
            return;
        }
    }
}

void GDictIndex::lru_move_to_front_locked(int16_t slot) const {
    if (slot == lru_head_) return;
    LruSlot& s = lru_slots_[slot];
    if (s.prev >= 0) lru_slots_[s.prev].next = s.next;
    if (s.next >= 0) lru_slots_[s.next].prev = s.prev;
    if (slot == lru_tail_) lru_tail_ = s.prev;

    s.prev = -1;
    s.next = lru_head_;
    if (lru_head_ >= 0) lru_slots_[lru_head_].prev = slot;
    lru_head_ = slot;
    if (lru_tail_ < 0) lru_tail_ = slot;
}

const uint8_t* GDictIndex::get_or_decompress_frame_locked(
    uint32_t cache_key,
    const FrameDesc& desc,
    const uint8_t* pool_base,
    uint32_t pool_len,
    ZSTD_DDict_s* ddict,
    uint32_t& out_frame_len) const {
    const bool is_raw = (desc.comp_len & kFrameRawFlag) != 0;
    const uint32_t byte_len = desc.comp_len & ~kFrameRawFlag;
    if (desc.pool_off > pool_len || byte_len > pool_len - desc.pool_off) return nullptr;

    if (is_raw) {
        out_frame_len = byte_len;
        return pool_base + desc.pool_off;
    }

    int16_t slot = lru_find_locked(cache_key);
    if (slot >= 0) {
        cache_hits_++;
        lru_move_to_front_locked(slot);
        out_frame_len = lru_slots_[slot].valid_len;
        return cache_storage_.data() + static_cast<size_t>(slot) * cache_slot_size_;
    }

    cache_misses_++;
    if (lru_used_ < kLruCacheSlots) {
        slot = static_cast<int16_t>(lru_used_++);
        lru_slots_[slot].occupied = true;
        lru_slots_[slot].prev = -1;
        lru_slots_[slot].next = lru_head_;
        if (lru_head_ >= 0) lru_slots_[lru_head_].prev = slot;
        lru_head_ = slot;
        if (lru_tail_ < 0) lru_tail_ = slot;
    } else {
        slot = lru_tail_;
        lru_hash_remove_locked(lru_slots_[slot].key);
        lru_move_to_front_locked(slot);
    }

    uint8_t* dst = cache_storage_.data() + static_cast<size_t>(slot) * cache_slot_size_;
    const uint8_t* src = pool_base + desc.pool_off;

    size_t res = ddict
        ? ZSTD_decompress_usingDDict(dctx_, dst, cache_slot_size_, src, byte_len, ddict)
        : ZSTD_decompressDCtx(dctx_, dst, cache_slot_size_, src, byte_len);
    if (ZSTD_isError(res)) {
        lru_slots_[slot].key = 0xFFFFFFFFu;
        lru_slots_[slot].valid_len = 0;
        return nullptr;
    }

    lru_slots_[slot].key = cache_key;
    lru_slots_[slot].valid_len = static_cast<uint32_t>(res);
    lru_hash_insert_locked(cache_key, slot);

    out_frame_len = static_cast<uint32_t>(res);
    return dst;
}

// =================================================================================================
// GDK2 Entry Decoders (Dual-Stream JMdict + Single-Stream Yomitan Binary AST)
// =================================================================================================

bool GDictIndex::decode_gdk2_jmdict_entry_json(uint32_t entry_id, std::string& out_json) const {
    if (entry_id >= hdr2_.entry_count || !dual_frame_dir_) return false;
    const EntryMeta2 m = entry_meta2_[entry_id];
    const uint32_t bid = m.block_id();
    const uint32_t idx = m.in_block_idx();
    if (bid >= hdr2_.frame_count) return false;

    const Gdk2DualFrameDesc& fd = dual_frame_dir_[bid];
    std::vector<uint8_t> buf_a, buf_b;
    {
        std::lock_guard<std::mutex> lk(cache_mu_);
        uint32_t len_a = 0, len_b = 0;
        const uint8_t* fa = get_or_decompress_frame_locked(
            bid, FrameDesc{fd.off_a, fd.len_a}, payload_pool_, hdr2_.payload_len, ddict_[0], len_a);
        if (!fa) return false;
        buf_a.assign(fa, fa + len_a);

        const uint8_t* fb = get_or_decompress_frame_locked(
            kStreamBCacheTag | bid, FrameDesc{fd.off_b, fd.len_b}, payload_pool_, hdr2_.payload_len,
            ddict_[1] ? ddict_[1] : ddict_[0], len_b);
        if (!fb) return false;
        buf_b.assign(fb, fb + len_b);
    }

    const bool use_jplex = (hdr2_.flags & kGdk2FlagJpLex) != 0;

    // Parse Stream A (columnar):
    // [u8 N][seq_id_delta x N][pitch_id x N][pos_cnt + pos_ids x N][misc_cnt + misc_ids x N]
    // [kanji_cnt x N][kanji_lens...][kanji_bytes...][reading_cnt x N][reading_lens...][reading_bytes...]
    const uint8_t* pa = buf_a.data();
    const uint8_t* ea = pa + buf_a.size();
    if (pa >= ea) return false;
    const uint32_t N = *pa++;
    if (idx >= N) return false;

    uint32_t seq_id = 0;
    uint32_t target_seq = 0;
    for (uint32_t i = 0; i < N; ++i) {
        uint32_t dz = 0;
        if (!read_uleb128(pa, ea, dz)) return false;
        seq_id = static_cast<uint32_t>(static_cast<int32_t>(seq_id) + zigzag_decode(dz));
        if (i == idx) target_seq = seq_id;
    }

    uint32_t target_pitch_id = 0;
    for (uint32_t i = 0; i < N; ++i) {
        uint32_t pid = 0;
        if (!read_uleb128(pa, ea, pid)) return false;
        if (i == idx) target_pitch_id = pid;
    }

    std::vector<uint32_t> target_pos, target_misc;
    for (uint32_t i = 0; i < N; ++i) {
        uint32_t cnt = 0;
        if (!read_uleb128(pa, ea, cnt)) return false;
        for (uint32_t k = 0; k < cnt; ++k) {
            uint32_t id = 0;
            if (!read_uleb128(pa, ea, id)) return false;
            if (i == idx) target_pos.push_back(id);
        }
    }
    for (uint32_t i = 0; i < N; ++i) {
        uint32_t cnt = 0;
        if (!read_uleb128(pa, ea, cnt)) return false;
        for (uint32_t k = 0; k < cnt; ++k) {
            uint32_t id = 0;
            if (!read_uleb128(pa, ea, id)) return false;
            if (i == idx) target_misc.push_back(id);
        }
    }

    auto read_column_strings = [&](std::vector<std::string>& target_out) -> bool {
        if (static_cast<size_t>(ea - pa) < N) return false;
        std::vector<uint8_t> cnts(pa, pa + N);
        pa += N;
        uint32_t skip_bytes = 0;
        std::vector<uint32_t> target_lens;
        for (uint32_t i = 0; i < N; ++i) {
            for (uint8_t k = 0; k < cnts[i]; ++k) {
                uint32_t slen = 0;
                if (!read_uleb128(pa, ea, slen)) return false;
                if (i < idx) skip_bytes += slen;
                else if (i == idx) target_lens.push_back(slen);
            }
        }
        uint32_t total_after = 0;
        for (uint32_t l : target_lens) total_after += l;
        if (static_cast<size_t>(ea - pa) < skip_bytes + total_after) return false;
        const uint8_t* sp = pa + skip_bytes;
        for (uint32_t l : target_lens) {
            if (use_jplex) target_out.push_back(jp_lex_decode_str(sp, l));
            else target_out.emplace_back(reinterpret_cast<const char*>(sp), l);
            sp += l;
        }
        // Advance pa past ALL strings in this column
        // Recompute remaining bytes after idx
        // (For second column we need exact end of first column: store total_col_bytes or scan all lens!)
        return true;
    };

    // Read kanji column with exact column-end tracking
    std::vector<std::string> kanji_forms, readings;
    auto read_column_exact = [&](std::vector<std::string>& target_out) -> bool {
        if (static_cast<size_t>(ea - pa) < N) return false;
        std::vector<uint8_t> cnts(pa, pa + N);
        pa += N;
        uint32_t skip_bytes = 0, total_bytes = 0;
        std::vector<uint32_t> target_lens;
        for (uint32_t i = 0; i < N; ++i) {
            for (uint8_t k = 0; k < cnts[i]; ++k) {
                uint32_t slen = 0;
                if (!read_uleb128(pa, ea, slen)) return false;
                if (i < idx) skip_bytes += slen;
                else if (i == idx) target_lens.push_back(slen);
                total_bytes += slen;
            }
        }
        if (static_cast<size_t>(ea - pa) < total_bytes) return false;
        const uint8_t* sp = pa + skip_bytes;
        for (uint32_t l : target_lens) {
            if (use_jplex) target_out.push_back(jp_lex_decode_str(sp, l));
            else target_out.emplace_back(reinterpret_cast<const char*>(sp), l);
            sp += l;
        }
        pa += total_bytes;
        return true;
    };
    (void)read_column_strings;
    if (!read_column_exact(kanji_forms) || !read_column_exact(readings)) return false;

    // Parse Stream B (English glosses):
    // [u8 N][sense_cnt x N][per sense: pos_id, gloss_cnt, gloss_lens...][concat gloss UTF-8 bytes]
    const uint8_t* pb = buf_b.data();
    const uint8_t* eb = pb + buf_b.size();
    if (pb >= eb) return false;
    const uint32_t Nb = *pb++;
    if (Nb != N || static_cast<size_t>(eb - pb) < N) return false;
    std::vector<uint8_t> scnts(pb, pb + N);
    pb += N;

    struct DecSense { uint32_t pos_id; std::vector<uint32_t> glens; };
    std::vector<DecSense> target_senses;
    uint32_t skip_gloss_bytes = 0, total_gloss_bytes = 0;
    for (uint32_t i = 0; i < N; ++i) {
        for (uint8_t s = 0; s < scnts[i]; ++s) {
            uint32_t spos = 0;
            if (!read_uleb128(pb, eb, spos) || pb >= eb) return false;
            uint8_t gcnt = *pb++;
            DecSense ds{spos, {}};
            for (uint8_t g = 0; g < gcnt; ++g) {
                uint32_t gl = 0;
                if (!read_uleb128(pb, eb, gl)) return false;
                if (i < idx) skip_gloss_bytes += gl;
                else if (i == idx) ds.glens.push_back(gl);
                total_gloss_bytes += gl;
            }
            if (i == idx) target_senses.push_back(std::move(ds));
        }
    }
    if (static_cast<size_t>(eb - pb) < total_gloss_bytes) return false;
    const uint8_t* gp = pb + skip_gloss_bytes;

    // Emit clean JSON
    out_json.clear();
    out_json.reserve(256);
    out_json += "{\"seq\":";
    append_i64(out_json, target_seq);
    out_json += ",\"kanji\":[";
    for (size_t i = 0; i < kanji_forms.size(); ++i) {
        if (i) out_json.push_back(',');
        append_json_escaped(out_json, kanji_forms[i]);
    }
    out_json += "],\"readings\":[";
    for (size_t i = 0; i < readings.size(); ++i) {
        if (i) out_json.push_back(',');
        append_json_escaped(out_json, readings[i]);
    }
    out_json += "],\"pitch\":";
    const std::string pitch_s = (target_pitch_id < jmdict_schema_.pitch_table.size())
        ? jmdict_schema_.pitch_table[target_pitch_id] : std::string();
    append_json_escaped(out_json, pitch_s);

    out_json += ",\"pos\":[";
    for (size_t i = 0; i < target_pos.size(); ++i) {
        if (i) out_json.push_back(',');
        const std::string& s = (target_pos[i] < jmdict_schema_.pos_table.size())
            ? jmdict_schema_.pos_table[target_pos[i]] : std::string();
        append_json_escaped(out_json, s);
    }
    out_json += "],\"misc\":[";
    for (size_t i = 0; i < target_misc.size(); ++i) {
        if (i) out_json.push_back(',');
        const std::string& s = (target_misc[i] < jmdict_schema_.misc_table.size())
            ? jmdict_schema_.misc_table[target_misc[i]] : std::string();
        append_json_escaped(out_json, s);
    }
    out_json += "],\"senses\":[";
    for (size_t s = 0; s < target_senses.size(); ++s) {
        if (s) out_json.push_back(',');
        out_json += "{\"pos\":";
        const std::string& ps = (target_senses[s].pos_id < jmdict_schema_.pos_table.size())
            ? jmdict_schema_.pos_table[target_senses[s].pos_id] : std::string();
        append_json_escaped(out_json, ps);
        out_json += ",\"glosses\":[";
        for (size_t g = 0; g < target_senses[s].glens.size(); ++g) {
            if (g) out_json.push_back(',');
            uint32_t gl = target_senses[s].glens[g];
            append_json_escaped(out_json, reinterpret_cast<const char*>(gp), gl);
            gp += gl;
        }
        out_json += "]}";
    }
    out_json += "]}";
    return true;
}

bool GDictIndex::decode_gdk2_yomitan_entry_json(uint32_t entry_id, std::string& out_json) const {
    if (entry_id >= hdr2_.entry_count || !frame_table_) return false;
    const EntryMeta2 m = entry_meta2_[entry_id];
    const uint32_t bid = m.block_id();
    const uint32_t idx = m.in_block_idx();
    if (bid >= hdr2_.frame_count) return false;

    std::vector<uint8_t> rec;
    {
        std::lock_guard<std::mutex> lk(cache_mu_);
        uint32_t frame_len = 0;
        const uint8_t* frame = get_or_decompress_frame_locked(
            bid, frame_table_[bid], payload_pool_, hdr2_.payload_len, ddict_[0], frame_len);
        if (!frame || frame_len < 3) return false;
        const uint32_t N = frame[0];
        if (idx >= N || frame_len < 1 + (N + 1) * 2) return false;
        uint16_t off0 = 0, off1 = 0;
        std::memcpy(&off0, frame + 1 + idx * 2, 2);
        std::memcpy(&off1, frame + 1 + (idx + 1) * 2, 2);
        if (off0 > off1 || off1 > frame_len) return false;
        rec.assign(frame + off0, frame + off1);
    }

    const uint8_t* ptr = rec.data();
    const uint8_t* end = ptr + rec.size();
    const bool use_jplex = (hdr2_.flags & kGdk2FlagJpLex) != 0;

    auto read_jp = [&](std::string& out) -> bool {
        uint32_t len = 0;
        if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
        if (use_jplex) out = jp_lex_decode_str(ptr, len);
        else out.assign(reinterpret_cast<const char*>(ptr), len);
        ptr += len;
        return true;
    };

    std::string hw, rd;
    uint32_t def_tag_id = 0, rules_id = 0, score_z = 0, seq = 0, term_tag_id = 0;
    if (!read_jp(hw) || !read_jp(rd)) return false;
    if (!read_uleb128(ptr, end, def_tag_id) ||
        !read_uleb128(ptr, end, rules_id) ||
        !read_uleb128(ptr, end, score_z) ||
        !read_uleb128(ptr, end, seq) ||
        !read_uleb128(ptr, end, term_tag_id)) {
        return false;
    }

    auto tbl_str = [&](uint32_t id) -> const std::string& {
        static const std::string kEmpty;
        return (id < yomitan_schema_.def_tag_table.size()) ? yomitan_schema_.def_tag_table[id] : kEmpty;
    };

    out_json.clear();
    out_json.reserve(256);
    out_json += "{\"term\":";
    append_json_escaped(out_json, hw);
    out_json += ",\"reading\":";
    append_json_escaped(out_json, rd);
    out_json += ",\"defTags\":";
    append_json_escaped(out_json, tbl_str(def_tag_id));
    out_json += ",\"rules\":";
    append_json_escaped(out_json, tbl_str(rules_id));
    out_json += ",\"score\":";
    append_i64(out_json, zigzag_decode(score_z));
    out_json += ",\"sequence\":";
    append_i64(out_json, seq);
    out_json += ",\"termTags\":";
    append_json_escaped(out_json, tbl_str(term_tag_id));
    out_json += ",\"definitions\":";
    if (!yomitan_ast_decode_to_json(ptr, end, yomitan_schema_, out_json)) return false;
    out_json.push_back('}');
    return true;
}

bool GDictIndex::get_entry_json(uint32_t entry_id, std::string& out_json) const {
    if (!base_ || format_version_ != 2) return false;
    if (hdr2_.flags & kGdk2FlagYomitanAst) {
        return decode_gdk2_yomitan_entry_json(entry_id, out_json);
    }
    return decode_gdk2_jmdict_entry_json(entry_id, out_json);
}

bool GDictIndex::get_schema_json(std::string& out_json) const {
    if (!base_) return false;
    out_json.clear();
    if (format_version_ == 1) {
        out_json = "{\"version\":1,\"kind\":\"GDK1\"}";
        return true;
    }
    out_json += "{\"version\":2,\"kind\":\"";
    out_json += (hdr2_.flags & kGdk2FlagYomitanAst) ? "YOMITAN_AST" : "JMDICT_BUNDLED";
    out_json += "\",\"flags\":";
    append_i64(out_json, hdr2_.flags);
    if (hdr2_.flags & kGdk2FlagYomitanAst) {
        out_json += ",\"title\":";
        append_json_escaped(out_json, yomitan_schema_.title);
        out_json += ",\"revision\":";
        append_json_escaped(out_json, yomitan_schema_.revision);
        out_json += ",\"monolingual\":";
        out_json += yomitan_schema_.monolingual ? "true" : "false";
        out_json += ",\"tagCount\":";
        append_i64(out_json, static_cast<int64_t>(yomitan_schema_.tag_table.size()));
        out_json += ",\"styleCount\":";
        append_i64(out_json, static_cast<int64_t>(yomitan_schema_.style_table.size()));
        out_json += ",\"dataCount\":";
        append_i64(out_json, static_cast<int64_t>(yomitan_schema_.data_table.size()));
    } else {
        out_json += ",\"posCount\":";
        append_i64(out_json, static_cast<int64_t>(jmdict_schema_.pos_table.size()));
        out_json += ",\"miscCount\":";
        append_i64(out_json, static_cast<int64_t>(jmdict_schema_.misc_table.size()));
        out_json += ",\"pitchCount\":";
        append_i64(out_json, static_cast<int64_t>(jmdict_schema_.pitch_table.size()));
    }
    out_json.push_back('}');
    return true;
}

bool GDictIndex::get_entry_payload(uint32_t entry_id, std::vector<uint8_t>& out_payload) const {
    if (!base_) return false;
    if (format_version_ == 2) {
        std::string json;
        if (!get_entry_json(entry_id, json)) return false;
        out_payload.assign(json.begin(), json.end());
        return true;
    }

    if (entry_id >= hdr_.entry_count) return false;
    const EntryMeta m = entry_meta_[entry_id];
    const uint32_t block_id = m.block_id();
    const uint32_t in_off = m.in_block_off();
    if (block_id >= hdr_.frame_count) return false;

    std::lock_guard<std::mutex> lk(cache_mu_);
    uint32_t frame_len = 0;
    const uint8_t* frame = get_or_decompress_frame_locked(
        block_id, frame_table_[block_id], payload_pool_, aux_.payload_pool_len, ddict_[0], frame_len);
    if (!frame || in_off >= frame_len) return false;

    const uint8_t* ptr = frame + in_off;
    const uint8_t* end = frame + frame_len;
    uint32_t rec_len = 0;
    if (!read_uleb128(ptr, end, rec_len) || static_cast<size_t>(end - ptr) < rec_len) return false;
    out_payload.assign(ptr, ptr + rec_len);
    return true;
}

bool GDictIndex::get_kanji_payload(uint32_t codepoint, std::vector<uint8_t>& out_payload) const {
    const uint32_t kcnt = (format_version_ == 2) ? hdr2_.kanji_count : hdr_.kanji_count;
    const uint32_t kfcnt = (format_version_ == 2) ? gdk2_aux_.kanji_frame_count : aux_.kanji_frame_count;
    const uint32_t kplen = (format_version_ == 2) ? gdk2_aux_.kanji_pool_len : aux_.kanji_pool_len;
    if (!base_ || !kanji_index_ || kcnt == 0) return false;

    const int32_t idx = kanji_branchless_find(kanji_index_, kcnt, codepoint);
    if (idx < 0) return false;

    const KanjiIndexEntry& ke = kanji_index_[idx];
    if (ke.frame_id >= kfcnt) return false;

    std::lock_guard<std::mutex> lk(cache_mu_);
    uint32_t frame_len = 0;
    const uint8_t* frame = get_or_decompress_frame_locked(
        kKanjiCacheTag | static_cast<uint32_t>(ke.frame_id),
        kanji_frame_table_[ke.frame_id],
        kanji_pool_,
        kplen,
        ddict_[0],
        frame_len);
    if (!frame || ke.in_frame_off >= frame_len) return false;

    const uint8_t* ptr = frame + ke.in_frame_off;
    const uint8_t* end = frame + frame_len;
    uint32_t rec_len = 0;
    if (!read_uleb128(ptr, end, rec_len) || static_cast<size_t>(end - ptr) < rec_len) return false;
    out_payload.assign(ptr, ptr + rec_len);
    return true;
}

bool GDictIndex::get_multi_pitch(uint32_t entry_id, MultiPitchEntry& out_pitch) const {
    const uint32_t mcnt = (format_version_ == 2)
        ? ((hdr2_.flags & kGdk2FlagYomitanAst) ? 0u : gdk2_aux_.extra_count)
        : hdr_.multipitch_count;
    if (!base_ || !multipitch_ || mcnt == 0) return false;
    const int32_t idx = multipitch_branchless_find(multipitch_, mcnt, entry_id);
    if (idx < 0) return false;
    out_pitch = multipitch_[idx];
    return true;
}

bool GDictIndex::lookup_term_meta(const char* utf8, size_t len, std::string& out_json) const {
    if (!base_ || format_version_ != 2 || !(hdr2_.flags & kGdk2FlagYomitanAst) ||
        !gdk2_extra_ || gdk2_aux_.extra_len < 20 || gdk2_aux_.extra_count == 0 || !utf8 || len == 0) {
        return false;
    }

    // Extra layout for YOMITAN_AST term_meta:
    // [u32 count][u32 keys_off][u32 keys_len][u32 vals_off][u32 vals_len]
    // [L1DirEntry dir[count]] (first_key_off = offset in keys pool, block_off = offset in vals pool)
    uint32_t hdr_vals[5];
    std::memcpy(hdr_vals, gdk2_extra_, 20);
    const uint32_t count    = hdr_vals[0];
    const uint32_t keys_off = hdr_vals[1];
    const uint32_t keys_len = hdr_vals[2];
    const uint32_t vals_off = hdr_vals[3];
    const uint32_t vals_len = hdr_vals[4];
    if (count == 0 || 20u + static_cast<uint64_t>(count) * 8 > gdk2_aux_.extra_len ||
        static_cast<uint64_t>(keys_off) + keys_len > gdk2_aux_.extra_len ||
        static_cast<uint64_t>(vals_off) + vals_len > gdk2_aux_.extra_len) {
        return false;
    }

    const auto* dir = reinterpret_cast<const L1DirEntry*>(gdk2_extra_ + 20);
    const uint8_t* kpool = gdk2_extra_ + keys_off;
    const uint8_t* vpool = gdk2_extra_ + vals_off;

    uint8_t jplex_buf[kMaxKeyBytes * 3];
    const uint8_t* q = reinterpret_cast<const uint8_t*>(utf8);
    uint32_t qlen = static_cast<uint32_t>(len);
    if (hdr2_.flags & kGdk2FlagJpLex) {
        qlen = static_cast<uint32_t>(jp_lex_encode(q, len, jplex_buf));
        q = jplex_buf;
    }

    auto cmp_at = [&](uint32_t idx) -> int {
        const uint8_t* p = kpool + dir[idx].first_key_off;
        const uint8_t* e = kpool + keys_len;
        uint32_t klen = 0;
        if (!read_uleb128(p, e, klen) || static_cast<size_t>(e - p) < klen) return 1;
        return compare_bytes(p, klen, q, qlen);
    };

    size_t base = 0;
    size_t n = count;
    while (n > 1) {
        size_t half = n >> 1;
        size_t mid = base + half;
        base = (cmp_at(static_cast<uint32_t>(mid)) <= 0) ? mid : base;
        n -= half;
    }
    if (cmp_at(static_cast<uint32_t>(base)) != 0) return false;

    const uint8_t* vp = vpool + dir[base].block_off;
    const uint8_t* ve = vpool + vals_len;
    uint32_t vlen = 0;
    if (!read_uleb128(vp, ve, vlen) || static_cast<size_t>(ve - vp) < vlen) return false;
    out_json.assign(reinterpret_cast<const char*>(vp), vlen);
    return true;
}

}  // namespace gdict
}  // namespace gaku
