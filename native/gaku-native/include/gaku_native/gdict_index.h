#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "gaku_native/gdict_format.h"
#include "gaku_native/yomitan_ast.h"

struct ZSTD_DCtx_s;
struct ZSTD_DDict_s;

namespace gaku {
namespace gdict {

constexpr uint32_t kLruCacheSlots     = 64;   // 64 * 16 KB = 1 MB decoded frame cache
constexpr uint32_t kLruHashSize       = 128;  // Power-of-2 open addressing table (> 2x slots)
constexpr uint32_t kStreamBCacheTag   = 0x20000000u;
constexpr uint32_t kKeyBucketCacheTag = 0x40000000u;
constexpr uint32_t kKanjiCacheTag     = 0x80000000u;

struct PrefixMatch {
    uint32_t byte_len = 0;
    std::vector<uint32_t> entry_ids;
};

struct GDictStats {
    uint32_t entry_count = 0;
    uint32_t form_count = 0;
    uint32_t l1_block_count = 0;
    uint32_t frame_count = 0;
    uint32_t kanji_count = 0;
    uint32_t multipitch_count = 0;
    uint64_t cache_hits = 0;
    uint64_t cache_misses = 0;
};

struct JmdictSchema {
    std::vector<std::string> pos_table;
    std::vector<std::string> misc_table;
    std::vector<std::string> pitch_table;
};

// Branchless CSEL lower/upper-bound binary search helpers (exposed for MCA + unit testing).
int32_t l1_branchless_find_block(
    const L1DirEntry* l1_dir,
    uint32_t l1_count,
    const uint8_t* key_blocks,
    uint32_t key_blocks_len,
    const uint8_t* query,
    uint32_t query_len);

int32_t kanji_branchless_find(
    const KanjiIndexEntry* entries,
    uint32_t count,
    uint32_t codepoint);

int32_t multipitch_branchless_find(
    const MultiPitchEntry* entries,
    uint32_t count,
    uint32_t entry_id);

class GDictIndex {
public:
    GDictIndex() = default;
    ~GDictIndex();

    GDictIndex(const GDictIndex&) = delete;
    GDictIndex& operator=(const GDictIndex&) = delete;

    // Zero-copy mmap from file descriptor + offset/length (Android AssetFileDescriptor).
    bool open_fd(int fd, uint64_t offset, uint64_t length);

    // Zero-copy mmap from filesystem path (e.g. filesDir/dicts/<id>.gdict).
    bool open_path(const char* path);

    // Non-owning view over an already-mapped memory buffer.
    bool open_memory(const uint8_t* data, size_t length);

    void close();
    bool is_open() const { return base_ != nullptr; }
    uint16_t format_version() const { return format_version_; }  // 1 (GDK1) or 2 (GDK2)
    uint16_t flags() const { return format_version_ == 2 ? hdr2_.flags : hdr_.flags; }

    GDictStats stats() const;

    // Exact UTF-8 surface form lookup (works transparently on both GDK1 UTF-8 and GDK2 JP-Lex).
    size_t lookup_exact(const char* utf8, size_t len, std::vector<uint32_t>& out_ids) const;

    // Longest-prefix walk from start of UTF-8 text (up to max_bytes), returning matching prefixes
    // in ascending UTF-8 byte length order.
    size_t lookup_prefixes(
        const char* utf8,
        size_t len,
        size_t max_bytes,
        std::vector<PrefixMatch>& out_matches) const;

    // O(1) zero-copy hot metadata lookup (zero Zstd decompression!).
    bool get_entry_meta(uint32_t entry_id, EntryMeta& out_meta) const;
    bool get_entry_meta2(uint32_t entry_id, EntryMeta2& out_meta) const;
    bool get_entry_meta_u64(uint32_t entry_id, uint64_t& out_u64) const;

    // Decompresses (via 64-slot 1 MB LRU cache) and extracts the entry payload.
    // On GDK1: raw entry payload record bytes.
    // On GDK2: reconstructed UTF-8 JSON bytes (JMdict Dual-Stream or Yomitan lossless Binary AST).
    bool get_entry_payload(uint32_t entry_id, std::vector<uint8_t>& out_payload) const;

    // Reconstructs structured JSON string for GDK2 JMdict Dual-Stream or Yomitan Binary AST entries.
    bool get_entry_json(uint32_t entry_id, std::string& out_json) const;

    // Returns per-dictionary schema metadata JSON (title, revision, tables summary).
    bool get_schema_json(std::string& out_json) const;

    // Binary search KANJIDIC2 by UTF-32 codepoint and extract payload (works on GDK1 and GDK2).
    bool get_kanji_payload(uint32_t codepoint, std::vector<uint8_t>& out_payload) const;

    // Lookup multi-pitch overflow entry (GDK1 or GDK2 JMdict).
    bool get_multi_pitch(uint32_t entry_id, MultiPitchEntry& out_pitch) const;

    // Lookup Yomitan `term_meta` entries (frequency / pitch JSON array) for a UTF-8 term in GDK2.
    bool lookup_term_meta(const char* utf8, size_t len, std::string& out_json) const;

    const GDictHeader& header() const { return hdr_; }
    const GDictAuxHeader& aux() const { return aux_; }
    const GDict2Header& header2() const { return hdr2_; }

private:
    struct LruSlot {
        uint32_t key = 0xFFFFFFFFu;
        uint32_t valid_len = 0;
        int16_t  prev = -1;
        int16_t  next = -1;
        bool     occupied = false;
    };

    bool init_from_mapped(const uint8_t* data, size_t length);
    bool init_gdk1(const uint8_t* data, size_t length);
    bool init_gdk2(const uint8_t* data, size_t length);
    void init_lru_cache(uint32_t slot_capacity);

    // GDK1 key block scanner
    bool scan_gdk1_key_block(
        uint32_t block_idx,
        const uint8_t* query,
        uint32_t query_len,
        std::vector<uint32_t>& out_ids) const;

    // GDK2 JP-Lex L1 binary search + FC16/compressed-bucket scanner
    int32_t gdk2_find_l1_block(const uint8_t* query, uint32_t query_len) const;
    bool scan_gdk2_key_block(
        uint32_t block_idx,
        const uint8_t* query,
        uint32_t query_len,
        std::vector<uint32_t>& out_ids) const;

    // GDK2 payload decoders
    bool decode_gdk2_jmdict_entry_json(uint32_t entry_id, std::string& out_json) const;
    bool decode_gdk2_yomitan_entry_json(uint32_t entry_id, std::string& out_json) const;

    const uint8_t* get_or_decompress_frame_locked(
        uint32_t cache_key,
        const FrameDesc& desc,
        const uint8_t* pool_base,
        uint32_t pool_len,
        ZSTD_DDict_s* ddict,
        uint32_t& out_frame_len) const;

    void lru_move_to_front_locked(int16_t slot) const;
    int16_t lru_find_locked(uint32_t key) const;
    void lru_hash_insert_locked(uint32_t key, int16_t slot) const;
    void lru_hash_remove_locked(uint32_t key) const;

    uint8_t* mmap_addr_ = nullptr;
    size_t   mmap_size_ = 0;
    const uint8_t* base_ = nullptr;
    size_t   size_ = 0;
    uint16_t format_version_ = 0;

    // GDK1 state
    GDictHeader    hdr_{};
    GDictAuxHeader aux_{};

    // GDK2 state
    GDict2Header       hdr2_{};
    Gdk2KeyIndexHeader gdk2_kidx_{};
    Gdk2AuxHeader      gdk2_aux_{};
    const uint8_t*     gdk2_first_keys_ = nullptr;
    const uint8_t*     gdk2_key_blocks_ = nullptr;
    const EntryMeta2*  entry_meta2_ = nullptr;
    const Gdk2DualFrameDesc* dual_frame_dir_ = nullptr;
    const uint8_t*     gdk2_extra_ = nullptr;
    JmdictSchema       jmdict_schema_{};
    YomitanSchema      yomitan_schema_{};

    // Shared section pointers
    const L1DirEntry*      l1_dir_ = nullptr;
    const uint8_t*         key_blocks_ = nullptr;
    const EntryMeta*       entry_meta_ = nullptr;
    const FrameDesc*       frame_table_ = nullptr;
    const uint8_t*         payload_pool_ = nullptr;
    const KanjiIndexEntry* kanji_index_ = nullptr;
    const FrameDesc*       kanji_frame_table_ = nullptr;
    const uint8_t*         kanji_pool_ = nullptr;
    const MultiPitchEntry* multipitch_ = nullptr;

    ZSTD_DCtx_s*  dctx_ = nullptr;
    ZSTD_DDict_s* ddict_[2] = {nullptr, nullptr};

    // 64-slot (1 MB) LRU decoded frame cache
    mutable std::mutex           cache_mu_;
    uint32_t                     cache_slot_size_ = kDefaultFrameSize;
    mutable std::vector<uint8_t> cache_storage_;
    mutable LruSlot              lru_slots_[kLruCacheSlots]{};
    mutable uint32_t             hash_keys_[kLruHashSize]{};
    mutable int16_t              hash_vals_[kLruHashSize]{};
    mutable int16_t              lru_head_ = -1;
    mutable int16_t              lru_tail_ = -1;
    mutable uint32_t             lru_used_ = 0;
    mutable uint64_t             cache_hits_ = 0;
    mutable uint64_t             cache_misses_ = 0;
};

}  // namespace gdict
}  // namespace gaku
