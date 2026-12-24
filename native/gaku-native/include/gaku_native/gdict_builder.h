#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

#include "gaku_native/gdict_format.h"
#include "gaku_native/yomitan_ast.h"

namespace gaku {
namespace gdict {

// =================================================================================================
// Legacy GDK1 Streaming Builder (kept for 100% JNI backward compatibility)
// =================================================================================================

class GDictBuilder {
public:
    explicit GDictBuilder(
        uint16_t flags = 0,
        int32_t zstd_level = 9,
        bool train_zstd_dict = false,
        uint32_t frame_uncomp_size = kDefaultFrameSize);
    ~GDictBuilder();

    GDictBuilder(const GDictBuilder&) = delete;
    GDictBuilder& operator=(const GDictBuilder&) = delete;

    int32_t add_entry(
        const std::vector<std::string>& keys,
        uint16_t freq_rank,
        uint16_t pos_mask,
        bool common,
        bool kana_only,
        uint8_t jlpt,
        uint8_t pitch_downstep,
        bool has_restr,
        const uint8_t* payload,
        size_t payload_len);

    bool add_kanji(uint32_t codepoint, const uint8_t* payload, size_t payload_len);
    bool add_multi_pitch(uint32_t entry_id, const uint8_t* downsteps, uint8_t count);
    bool finish_to_memory(std::vector<uint8_t>& out_image);
    bool finish_to_file(const char* output_path);

    uint32_t entry_count() const { return static_cast<uint32_t>(entries_.size()); }
    uint32_t kanji_count() const { return static_cast<uint32_t>(kanji_items_.size()); }

private:
    struct PendingEntry {
        uint16_t freq_rank = kFreqUnranked;
        uint16_t pos_mask = 0;
        bool     common = false;
        bool     kana_only = false;
        uint8_t  jlpt = 0;
        uint8_t  pitch_downstep = kPitchNone;
        bool     multi_pitch = false;
        bool     has_restr = false;
        std::vector<uint8_t> payload;
    };

    struct PendingKanji {
        uint32_t codepoint = 0;
        std::vector<uint8_t> payload;
    };

    uint16_t flags_ = 0;
    int32_t  zstd_level_ = 9;
    bool     train_zstd_dict_ = false;
    uint32_t frame_uncomp_size_ = kDefaultFrameSize;

    std::vector<PendingEntry> entries_;
    std::vector<std::pair<std::string, uint32_t>> key_pairs_;
    std::vector<PendingKanji> kanji_items_;
    std::vector<MultiPitchEntry> multipitch_;
};

// =================================================================================================
// Unified `GDK2` Streaming Builder (JMdict Dual-Stream + Yomitan Binary AST + JP-Lex + fastCover)
// =================================================================================================

enum class Gdk2DictKind : int32_t {
    JMDICT_BUNDLED = 0,
    YOMITAN_AST = 1,
};

struct Gdk2JmdictSenseInput {
    std::string pos;
    std::vector<std::string> glosses;
};

struct Gdk2JmdictEntryInput {
    std::vector<std::string> keys;          // All indexed surface forms (kanji + readings)
    uint32_t seq_id = 0;
    uint16_t freq_rank = kFreqUnranked;
    uint16_t pos_mask = 0;                  // 12-bit hot POS mask
    bool     common = false;
    bool     kana_only = false;
    uint8_t  jlpt = 0;                      // 0=none, 1=N5..5=N1
    uint8_t  primary_pitch = kPitchNone;    // 0..30, 31=none
    bool     has_restr = false;
    std::string pitch_text;                 // Kanjium accent string (interned into pitch_table)
    std::vector<std::string> pos_tags;
    std::vector<std::string> misc_tags;
    std::vector<std::string> kanji_forms;
    std::vector<std::string> readings;
    std::vector<Gdk2JmdictSenseInput> senses;
};

class GDict2Builder {
public:
    explicit GDict2Builder(
        Gdk2DictKind kind,
        const std::string& title = "",
        const std::string& revision = "",
        bool monolingual = false,
        int32_t zstd_level = 6,
        bool compressed_key_buckets = false,
        bool use_jp_lex = true);
    ~GDict2Builder();

    GDict2Builder(const GDict2Builder&) = delete;
    GDict2Builder& operator=(const GDict2Builder&) = delete;

    // For JMDICT_BUNDLED: adds a structured JMdict entry (Dual-Stream Columnar + JP-Lex + Schema).
    int32_t add_jmdict_entry(const Gdk2JmdictEntryInput& entry);

    // For YOMITAN_AST: single-pass interns tag/style/data/def_tag + encodes lossless Binary AST.
    int32_t add_yomitan_entry(
        const std::string& headword,
        const std::string& reading,
        const std::string& def_tags,
        const std::string& rules,
        int32_t score,
        uint32_t sequence,
        const std::string& term_tags,
        const std::string& definitions_json);

    // For YOMITAN_AST: adds a `term_meta` frequency or pitch record indexed by JP-Lex term.
    bool add_term_meta(
        const std::string& term,
        const std::string& mode,
        const std::string& data_json);

    // For JMDICT_BUNDLED (or Yomitan kanji): adds a KANJIDIC2 record by UTF-32 codepoint.
    bool add_kanji(uint32_t codepoint, const uint8_t* payload, size_t payload_len);

    // For JMDICT_BUNDLED: adds multi-pitch overflow downsteps (1..7 values) for an entry.
    bool add_multi_pitch(uint32_t entry_id, const uint8_t* downsteps, uint8_t count);

    bool finish_to_memory(std::vector<uint8_t>& out_image);
    bool finish_to_file(const char* output_path);

private:
    struct StoredJmdictEntry {
        uint32_t orig_id = 0;
        std::string sort_key;  // primary reading (for lexicographical reordering!)
        uint32_t seq_id = 0;
        uint16_t freq_rank = kFreqUnranked;
        uint16_t pos_mask = 0;
        bool     common = false;
        bool     kana_only = false;
        uint8_t  jlpt = 0;
        uint8_t  primary_pitch = kPitchNone;
        bool     multi_pitch = false;
        bool     has_restr = false;
        uint32_t pitch_id = 0;
        std::vector<uint32_t> pos_ids;
        std::vector<uint32_t> misc_ids;
        std::vector<std::string> keys;
        std::vector<std::string> kanji_forms;
        std::vector<std::string> readings;
        struct Sense {
            uint32_t pos_id = 0;
            std::vector<std::string> glosses;
        };
        std::vector<Sense> senses;
    };

    struct StoredYomitanEntry {
        std::string headword;
        std::string reading;
        uint32_t def_tag_id = 0;
        uint32_t rules_id = 0;
        uint32_t term_tag_id = 0;
        int32_t  score = 0;
        uint32_t sequence = 0;
        std::vector<uint8_t> ast_bytes;
    };

    struct StoredTermMeta {
        std::string term;
        std::string mode;
        std::string data_json;
    };

    struct StoredKanji {
        uint32_t codepoint = 0;
        std::vector<uint8_t> payload;
    };

    uint32_t intern_jmdict(std::vector<std::string>& tbl,
                           std::unordered_map<std::string, uint32_t>& mp,
                           const std::string& s);

    Gdk2DictKind kind_;
    int32_t  zstd_level_ = 6;
    bool     compressed_key_buckets_ = false;
    bool     use_jp_lex_ = true;

    // Schemas
    std::vector<std::string> pos_table_;
    std::vector<std::string> misc_table_;
    std::vector<std::string> pitch_table_;
    std::unordered_map<std::string, uint32_t> pos_map_;
    std::unordered_map<std::string, uint32_t> misc_map_;
    std::unordered_map<std::string, uint32_t> pitch_map_;

    YomitanSchema yomitan_schema_;

    std::vector<StoredJmdictEntry>  jmdict_entries_;
    std::vector<StoredYomitanEntry> yomitan_entries_;
    std::vector<StoredTermMeta>     term_metas_;
    std::vector<StoredKanji>        kanji_items_;
    std::vector<MultiPitchEntry>    multipitch_;
};

}  // namespace gdict
}  // namespace gaku
