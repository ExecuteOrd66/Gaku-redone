#include "gaku_native/gdict_builder.h"
#include "gaku_native/jp_lex.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <map>
#include <string>
#include <vector>

#include "zstd.h"

// Compiled directly into vendored third_party/zstd/zstd.c
extern "C" {
typedef struct {
    int compressionLevel;
    unsigned notificationLevel;
    unsigned dictID;
} ZDICT_params_t;

typedef struct {
    unsigned k;
    unsigned d;
    unsigned f;
    unsigned steps;
    unsigned nbThreads;
    double splitPoint;
    unsigned accel;
    unsigned shrinkDict;
    unsigned shrinkDictMaxRegression;
    ZDICT_params_t zParams;
} ZDICT_fastCover_params_t;

size_t ZDICT_trainFromBuffer(
    void* dictBuffer, size_t dictBufferCapacity,
    const void* samplesBuffer, const size_t* samplesSizes, unsigned nbSamples);

size_t ZDICT_trainFromBuffer_fastCover(
    void* dictBuffer, size_t dictBufferCapacity,
    const void* samplesBuffer, const size_t* samplesSizes, unsigned nbSamples,
    ZDICT_fastCover_params_t parameters);
}

namespace gaku {
namespace gdict {

namespace {

inline void append_uleb128(std::vector<uint8_t>& out, uint32_t v) {
    do {
        uint8_t b = static_cast<uint8_t>(v & 0x7Fu);
        v >>= 7;
        if (v != 0) b |= 0x80u;
        out.push_back(b);
    } while (v != 0);
}

inline void append_str(std::vector<uint8_t>& out, const std::string& s) {
    append_uleb128(out, static_cast<uint32_t>(s.size()));
    out.insert(out.end(), s.begin(), s.end());
}

inline void append_str_table(std::vector<uint8_t>& out, const std::vector<std::string>& tbl) {
    append_uleb128(out, static_cast<uint32_t>(tbl.size()));
    for (const auto& s : tbl) append_str(out, s);
}

inline void pad_align(std::vector<uint8_t>& out, size_t align) {
    while ((out.size() % align) != 0) out.push_back(0);
}

inline size_t uleb128_size(uint32_t v) {
    size_t n = 1;
    while (v >= 0x80u) { v >>= 7; ++n; }
    return n;
}

bool write_atomic_file(const char* output_path, const std::vector<uint8_t>& img) {
    if (!output_path || output_path[0] == '\0') return false;
    const std::string tmp_path = std::string(output_path) + ".tmp";
    FILE* fp = std::fopen(tmp_path.c_str(), "wb");
    if (!fp) return false;
    const size_t written = std::fwrite(img.data(), 1, img.size(), fp);
    const int flush_rc = std::fflush(fp);
    const int close_rc = std::fclose(fp);
    if (written != img.size() || flush_rc != 0 || close_rc != 0) {
        std::remove(tmp_path.c_str());
        return false;
    }
    if (std::rename(tmp_path.c_str(), output_path) != 0) {
        std::remove(tmp_path.c_str());
        return false;
    }
    return true;
}

std::vector<uint8_t> train_fastcover_dict(
    const std::vector<std::vector<uint8_t>>& frames,
    size_t dict_cap) {
    std::vector<uint8_t> dict;
    if (dict_cap < 1024 || frames.size() < 4) return dict;

    std::vector<uint8_t> sbuf;
    std::vector<size_t> slens;
    const size_t step = std::max<size_t>(1, frames.size() / 400);
    for (size_t i = 0; i < frames.size(); i += step) {
        if (frames[i].size() < 16) continue;
        // Split each frame into ~512B samples so fastCover has >= 16 samples even on small dicts!
        const auto& f = frames[i];
        for (size_t off = 0; off < f.size(); off += 512) {
            size_t n = std::min<size_t>(512, f.size() - off);
            if (n < 16) continue;
            sbuf.insert(sbuf.end(), f.begin() + off, f.begin() + off + n);
            slens.push_back(n);
            if (sbuf.size() >= 1024 * 1024) break;
        }
        if (sbuf.size() >= 1024 * 1024) break;
    }
    if (slens.size() < 16 || sbuf.size() < 4096) return dict;

    const size_t eff_cap = std::min(dict_cap, sbuf.size() / 4);
    if (eff_cap < 1024) return dict;
    dict.resize(eff_cap);
    ZDICT_fastCover_params_t p{};
    p.d = 8;
    p.steps = 4;
    p.zParams.compressionLevel = 3;
    size_t sz = ZDICT_trainFromBuffer_fastCover(
        dict.data(), dict.size(), sbuf.data(), slens.data(), static_cast<unsigned>(slens.size()), p);
    if (ZSTD_isError(sz)) {
        sz = ZDICT_trainFromBuffer(
            dict.data(), dict.size(), sbuf.data(), slens.data(), static_cast<unsigned>(slens.size()));
    }
    if (ZSTD_isError(sz) || sz == 0) {
        dict.clear();
    } else {
        dict.resize(sz);
    }
    return dict;
}

bool zstd_compress_frame(
    ZSTD_CCtx* cctx,
    ZSTD_CDict* cdict,
    int32_t level,
    const std::vector<uint8_t>& raw,
    std::vector<uint8_t>& pool,
    uint32_t& out_off,
    uint32_t& out_len) {
    out_off = static_cast<uint32_t>(pool.size());
    if (raw.empty()) {
        out_len = kFrameRawFlag;
        return true;
    }
    std::vector<uint8_t> comp(ZSTD_compressBound(raw.size()));
    size_t cs = cdict
        ? ZSTD_compress_usingCDict(cctx, comp.data(), comp.size(), raw.data(), raw.size(), cdict)
        : ZSTD_compressCCtx(cctx, comp.data(), comp.size(), raw.data(), raw.size(), level);
    if (ZSTD_isError(cs)) return false;

    if (cs < raw.size()) {
        out_len = static_cast<uint32_t>(cs);
        pool.insert(pool.end(), comp.begin(), comp.begin() + cs);
    } else {
        out_len = static_cast<uint32_t>(raw.size()) | kFrameRawFlag;
        pool.insert(pool.end(), raw.begin(), raw.end());
    }
    return true;
}

}  // namespace

// =================================================================================================
// Legacy GDK1 Streaming Builder
// =================================================================================================

GDictBuilder::GDictBuilder(
    uint16_t flags, int32_t zstd_level, bool train_zstd_dict, uint32_t frame_uncomp_size)
    : flags_(flags),
      zstd_level_(std::clamp(zstd_level, 1, 19)),
      train_zstd_dict_(train_zstd_dict),
      frame_uncomp_size_(std::clamp(frame_uncomp_size, 4096u, 65536u)) {}

GDictBuilder::~GDictBuilder() = default;

int32_t GDictBuilder::add_entry(
    const std::vector<std::string>& keys,
    uint16_t freq_rank, uint16_t pos_mask, bool common, bool kana_only,
    uint8_t jlpt, uint8_t pitch_downstep, bool has_restr,
    const uint8_t* payload, size_t payload_len) {
    if (!payload && payload_len > 0) return -1;
    if (payload_len + uleb128_size(static_cast<uint32_t>(payload_len)) > frame_uncomp_size_) return -1;

    const uint32_t eid = static_cast<uint32_t>(entries_.size());
    PendingEntry pe{};
    pe.freq_rank = freq_rank;
    pe.pos_mask = pos_mask;
    pe.common = common;
    pe.kana_only = kana_only;
    pe.jlpt = jlpt & 0x7u;
    pe.pitch_downstep = pitch_downstep & 0x1Fu;
    pe.has_restr = has_restr;
    if (payload_len > 0) pe.payload.assign(payload, payload + payload_len);
    entries_.push_back(std::move(pe));

    for (const std::string& k : keys) {
        if (!k.empty() && k.size() <= kMaxKeyBytes) key_pairs_.emplace_back(k, eid);
    }
    return static_cast<int32_t>(eid);
}

bool GDictBuilder::add_kanji(uint32_t codepoint, const uint8_t* payload, size_t payload_len) {
    if (!payload && payload_len > 0) return false;
    if (payload_len + uleb128_size(static_cast<uint32_t>(payload_len)) > frame_uncomp_size_) return false;
    PendingKanji pk{codepoint, {}};
    if (payload_len > 0) pk.payload.assign(payload, payload + payload_len);
    kanji_items_.push_back(std::move(pk));
    return true;
}

bool GDictBuilder::add_multi_pitch(uint32_t entry_id, const uint8_t* downsteps, uint8_t count) {
    if (entry_id >= entries_.size() || !downsteps || count == 0) return false;
    MultiPitchEntry mp{};
    mp.entry_id = entry_id;
    mp.count = count > 7 ? 7 : count;
    std::memset(mp.downsteps, 0xFF, sizeof(mp.downsteps));
    for (uint8_t i = 0; i < mp.count; ++i) mp.downsteps[i] = downsteps[i];
    multipitch_.push_back(mp);
    entries_[entry_id].multi_pitch = true;
    return true;
}

bool GDictBuilder::finish_to_memory(std::vector<uint8_t>& out_image) {
    out_image.clear();
    const uint32_t entry_count = static_cast<uint32_t>(entries_.size());

    std::vector<EntryMeta> metas(entry_count);
    std::vector<std::vector<uint8_t>> raw_frames;
    if (entry_count > 0) {
        raw_frames.emplace_back();
        raw_frames.back().reserve(frame_uncomp_size_);
    }

    for (uint32_t eid = 0; eid < entry_count; ++eid) {
        const auto& pe = entries_[eid];
        const uint32_t plen = static_cast<uint32_t>(pe.payload.size());
        const size_t rec_total = uleb128_size(plen) + plen;
        if (raw_frames.back().size() + rec_total > frame_uncomp_size_) {
            raw_frames.emplace_back();
            raw_frames.back().reserve(frame_uncomp_size_);
        }
        const uint32_t block_id = static_cast<uint32_t>(raw_frames.size() - 1);
        if (block_id >= 2048u) return false;
        const uint16_t in_off = static_cast<uint16_t>(raw_frames.back().size());
        append_uleb128(raw_frames.back(), plen);
        raw_frames.back().insert(raw_frames.back().end(), pe.payload.begin(), pe.payload.end());

        metas[eid] = EntryMeta::pack(
            pe.freq_rank, pe.pos_mask, pe.common, pe.kana_only, pe.jlpt,
            static_cast<uint16_t>(block_id), in_off,
            pe.pitch_downstep, pe.multi_pitch, pe.has_restr);
    }

    std::vector<uint8_t> zstd_dict;
    if (train_zstd_dict_) zstd_dict = train_fastcover_dict(raw_frames, 32768u);

    ZSTD_CCtx* cctx = ZSTD_createCCtx();
    if (!cctx) return false;
    ZSTD_CDict* cdict = !zstd_dict.empty()
        ? ZSTD_createCDict(zstd_dict.data(), zstd_dict.size(), zstd_level_) : nullptr;

    std::vector<FrameDesc> frame_table(raw_frames.size());
    std::vector<uint8_t> payload_pool;
    for (size_t f = 0; f < raw_frames.size(); ++f) {
        if (!zstd_compress_frame(cctx, cdict, zstd_level_, raw_frames[f], payload_pool,
                                 frame_table[f].pool_off, frame_table[f].comp_len)) {
            if (cdict) ZSTD_freeCDict(cdict);
            ZSTD_freeCCtx(cctx);
            return false;
        }
    }

    std::sort(key_pairs_.begin(), key_pairs_.end(),
              [&](const auto& a, const auto& b) {
                  if (a.first != b.first) return a.first < b.first;
                  if (entries_[a.second].freq_rank != entries_[b.second].freq_rank)
                      return entries_[a.second].freq_rank < entries_[b.second].freq_rank;
                  return a.second < b.second;
              });

    struct KeyGroup { std::string key; std::vector<uint32_t> ids; };
    std::vector<KeyGroup> groups;
    for (const auto& kp : key_pairs_) {
        if (groups.empty() || groups.back().key != kp.first) {
            groups.push_back(KeyGroup{kp.first, {kp.second}});
        } else if (groups.back().ids.back() != kp.second) {
            groups.back().ids.push_back(kp.second);
        }
    }

    std::vector<L1DirEntry> l1_dir;
    std::vector<uint8_t> key_blocks;
    for (size_t i = 0; i < groups.size(); i += kMaxKeysPerBlock) {
        const size_t cnt = std::min<size_t>(kMaxKeysPerBlock, groups.size() - i);
        const uint32_t blk_off = static_cast<uint32_t>(key_blocks.size());
        l1_dir.push_back(L1DirEntry{blk_off + 2, blk_off});
        key_blocks.push_back(static_cast<uint8_t>(cnt));
        std::string prev;
        for (size_t k = 0; k < cnt; ++k) {
            const std::string& cur = groups[i + k].key;
            size_t shared = 0;
            if (k > 0) {
                size_t m = std::min(prev.size(), cur.size());
                while (shared < m && prev[shared] == cur[shared]) ++shared;
            }
            key_blocks.push_back(static_cast<uint8_t>(shared));
            key_blocks.push_back(static_cast<uint8_t>(cur.size() - shared));
            key_blocks.insert(key_blocks.end(), cur.begin() + shared, cur.end());
            append_uleb128(key_blocks, static_cast<uint32_t>(groups[i + k].ids.size()));
            for (uint32_t eid : groups[i + k].ids) append_uleb128(key_blocks, eid);
            prev = cur;
        }
    }

    std::sort(kanji_items_.begin(), kanji_items_.end(),
              [](const PendingKanji& a, const PendingKanji& b) { return a.codepoint < b.codepoint; });
    std::vector<KanjiIndexEntry> kanji_index;
    std::vector<std::vector<uint8_t>> raw_kanji_frames;
    if (!kanji_items_.empty()) raw_kanji_frames.emplace_back();
    for (const auto& ki : kanji_items_) {
        const uint32_t plen = static_cast<uint32_t>(ki.payload.size());
        if (raw_kanji_frames.back().size() + uleb128_size(plen) + plen > frame_uncomp_size_)
            raw_kanji_frames.emplace_back();
        const uint16_t fid = static_cast<uint16_t>(raw_kanji_frames.size() - 1);
        const uint16_t off = static_cast<uint16_t>(raw_kanji_frames.back().size());
        append_uleb128(raw_kanji_frames.back(), plen);
        raw_kanji_frames.back().insert(raw_kanji_frames.back().end(), ki.payload.begin(), ki.payload.end());
        kanji_index.push_back(KanjiIndexEntry{ki.codepoint, fid, off});
    }
    std::vector<FrameDesc> kanji_ft(raw_kanji_frames.size());
    std::vector<uint8_t> kanji_pool;
    for (size_t f = 0; f < raw_kanji_frames.size(); ++f) {
        if (!zstd_compress_frame(cctx, cdict, zstd_level_, raw_kanji_frames[f], kanji_pool,
                                 kanji_ft[f].pool_off, kanji_ft[f].comp_len)) {
            if (cdict) ZSTD_freeCDict(cdict);
            ZSTD_freeCCtx(cctx);
            return false;
        }
    }
    if (cdict) ZSTD_freeCDict(cdict);
    ZSTD_freeCCtx(cctx);

    std::sort(multipitch_.begin(), multipitch_.end(),
              [](const MultiPitchEntry& a, const MultiPitchEntry& b) { return a.entry_id < b.entry_id; });

    out_image.assign(sizeof(GDictHeader) + sizeof(GDictAuxHeader), 0);
    GDictHeader hdr{};
    GDictAuxHeader aux{};
    std::memcpy(hdr.magic, kMagic, 4);
    hdr.version = kFormatVersion;
    hdr.flags = flags_ | (!zstd_dict.empty() ? kFlagHasZstdDict : 0) |
                (!kanji_index.empty() ? kFlagHasKanjiDic : 0) |
                (!multipitch_.empty() ? kFlagHasMultiPitch : 0);
    hdr.entry_count = entry_count;
    hdr.form_count = static_cast<uint32_t>(groups.size());
    hdr.l1_block_count = static_cast<uint32_t>(l1_dir.size());
    hdr.frame_count = static_cast<uint32_t>(frame_table.size());
    hdr.kanji_count = static_cast<uint32_t>(kanji_index.size());
    hdr.multipitch_count = static_cast<uint32_t>(multipitch_.size());
    hdr.aux_off = sizeof(GDictHeader);

    auto append_sec = [&](const void* p, size_t n) -> uint32_t {
        pad_align(out_image, kSectionAlign);
        uint32_t off = static_cast<uint32_t>(out_image.size());
        if (n > 0 && p) {
            const auto* b = static_cast<const uint8_t*>(p);
            out_image.insert(out_image.end(), b, b + n);
        }
        return off;
    };

    hdr.zstd_dict_off = append_sec(zstd_dict.data(), zstd_dict.size());
    hdr.zstd_dict_len = static_cast<uint32_t>(zstd_dict.size());
    hdr.l1_dir_off = append_sec(l1_dir.data(), l1_dir.size() * sizeof(L1DirEntry));
    hdr.key_blocks_off = append_sec(key_blocks.data(), key_blocks.size());
    aux.key_blocks_len = static_cast<uint32_t>(key_blocks.size());
    hdr.entry_meta_off = append_sec(metas.data(), metas.size() * sizeof(EntryMeta));
    hdr.frame_table_off = append_sec(frame_table.data(), frame_table.size() * sizeof(FrameDesc));
    aux.payload_pool_off = append_sec(payload_pool.data(), payload_pool.size());
    aux.payload_pool_len = static_cast<uint32_t>(payload_pool.size());
    aux.kanji_index_off = append_sec(kanji_index.data(), kanji_index.size() * sizeof(KanjiIndexEntry));
    aux.kanji_frame_count = static_cast<uint32_t>(kanji_ft.size());
    aux.kanji_frame_table_off = append_sec(kanji_ft.data(), kanji_ft.size() * sizeof(FrameDesc));
    aux.kanji_pool_off = append_sec(kanji_pool.data(), kanji_pool.size());
    aux.kanji_pool_len = static_cast<uint32_t>(kanji_pool.size());
    aux.multipitch_off = append_sec(multipitch_.data(), multipitch_.size() * sizeof(MultiPitchEntry));
    aux.frame_uncomp_size = frame_uncomp_size_;
    aux.file_size = static_cast<uint32_t>(out_image.size());
    hdr.crc32 = compute_header_crc32(hdr, aux);

    std::memcpy(out_image.data(), &hdr, sizeof(hdr));
    std::memcpy(out_image.data() + hdr.aux_off, &aux, sizeof(aux));
    return true;
}

bool GDictBuilder::finish_to_file(const char* output_path) {
    std::vector<uint8_t> img;
    return finish_to_memory(img) && write_atomic_file(output_path, img);
}

// =================================================================================================
// Unified `GDK2` Builder (OpenZL-Inspired Schema + JP-Lex + Dual-Stream Columnar + Yomitan AST)
// =================================================================================================

GDict2Builder::GDict2Builder(
    Gdk2DictKind kind,
    const std::string& title,
    const std::string& revision,
    bool monolingual,
    int32_t zstd_level,
    bool compressed_key_buckets,
    bool use_jp_lex)
    : kind_(kind),
      zstd_level_(std::clamp(zstd_level, 1, 19)),
      compressed_key_buckets_(compressed_key_buckets),
      use_jp_lex_(use_jp_lex) {
    // Seed empty string at index 0 for clean default/no-tag IDs
    intern_jmdict(pos_table_, pos_map_, "");
    intern_jmdict(misc_table_, misc_map_, "");
    intern_jmdict(pitch_table_, pitch_map_, "");

    yomitan_schema_.title = title;
    yomitan_schema_.revision = revision;
    yomitan_schema_.monolingual = monolingual;
    yomitan_schema_.format = 3;
    yomitan_schema_.intern_def_tag("");
}

GDict2Builder::~GDict2Builder() = default;

uint32_t GDict2Builder::intern_jmdict(
    std::vector<std::string>& tbl,
    std::unordered_map<std::string, uint32_t>& mp,
    const std::string& s) {
    auto it = mp.find(s);
    if (it != mp.end()) return it->second;
    uint32_t id = static_cast<uint32_t>(tbl.size());
    tbl.push_back(s);
    mp.emplace(s, id);
    return id;
}

int32_t GDict2Builder::add_jmdict_entry(const Gdk2JmdictEntryInput& in) {
    if (kind_ != Gdk2DictKind::JMDICT_BUNDLED) return -1;
    const uint32_t id = static_cast<uint32_t>(jmdict_entries_.size());
    StoredJmdictEntry e{};
    e.orig_id = id;
    e.sort_key = !in.readings.empty() ? in.readings[0]
               : (!in.kanji_forms.empty() ? in.kanji_forms[0]
               : (!in.keys.empty() ? in.keys[0] : std::string()));
    e.seq_id = in.seq_id;
    e.freq_rank = in.freq_rank;
    e.pos_mask = in.pos_mask;
    e.common = in.common;
    e.kana_only = in.kana_only;
    e.jlpt = in.jlpt & 0x7u;
    e.primary_pitch = in.primary_pitch & 0x1Fu;
    e.has_restr = in.has_restr;
    e.pitch_id = intern_jmdict(pitch_table_, pitch_map_, in.pitch_text);
    for (const auto& p : in.pos_tags) e.pos_ids.push_back(intern_jmdict(pos_table_, pos_map_, p));
    for (const auto& m : in.misc_tags) e.misc_ids.push_back(intern_jmdict(misc_table_, misc_map_, m));
    e.keys = in.keys;
    e.kanji_forms = in.kanji_forms;
    e.readings = in.readings;
    for (const auto& s : in.senses) {
        StoredJmdictEntry::Sense ss{};
        ss.pos_id = intern_jmdict(pos_table_, pos_map_, s.pos);
        ss.glosses = s.glosses;
        e.senses.push_back(std::move(ss));
    }
    jmdict_entries_.push_back(std::move(e));
    return static_cast<int32_t>(id);
}

int32_t GDict2Builder::add_yomitan_entry(
    const std::string& headword,
    const std::string& reading,
    const std::string& def_tags,
    const std::string& rules,
    int32_t score,
    uint32_t sequence,
    const std::string& term_tags,
    const std::string& definitions_json) {
    if (kind_ != Gdk2DictKind::YOMITAN_AST) return -1;
    const uint32_t id = static_cast<uint32_t>(yomitan_entries_.size());
    StoredYomitanEntry e{};
    e.headword = headword;
    e.reading = reading;
    e.def_tag_id = yomitan_schema_.intern_def_tag(def_tags);
    e.rules_id = yomitan_schema_.intern_def_tag(rules);
    e.term_tag_id = yomitan_schema_.intern_def_tag(term_tags);
    e.score = score;
    e.sequence = sequence;
    yomitan_ast_encode_json(
        definitions_json.data(), definitions_json.size(),
        yomitan_schema_, use_jp_lex_, e.ast_bytes);
    yomitan_entries_.push_back(std::move(e));
    return static_cast<int32_t>(id);
}

bool GDict2Builder::add_term_meta(
    const std::string& term, const std::string& mode, const std::string& data_json) {
    if (term.empty()) return false;
    term_metas_.push_back(StoredTermMeta{term, mode, data_json});
    return true;
}

bool GDict2Builder::add_kanji(uint32_t codepoint, const uint8_t* payload, size_t payload_len) {
    if (!payload && payload_len > 0) return false;
    StoredKanji k{codepoint, {}};
    if (payload_len > 0) k.payload.assign(payload, payload + payload_len);
    kanji_items_.push_back(std::move(k));
    return true;
}

bool GDict2Builder::add_multi_pitch(uint32_t entry_id, const uint8_t* downsteps, uint8_t count) {
    if (kind_ != Gdk2DictKind::JMDICT_BUNDLED || entry_id >= jmdict_entries_.size() || !downsteps || count == 0) {
        return false;
    }
    MultiPitchEntry mp{};
    mp.entry_id = entry_id;
    mp.count = count > 7 ? 7 : count;
    std::memset(mp.downsteps, 0xFF, sizeof(mp.downsteps));
    for (uint8_t i = 0; i < mp.count; ++i) mp.downsteps[i] = downsteps[i];
    multipitch_.push_back(mp);
    jmdict_entries_[entry_id].multi_pitch = true;
    return true;
}

bool GDict2Builder::finish_to_memory(std::vector<uint8_t>& out_image) {
    out_image.clear();

    const bool is_yomitan = (kind_ == Gdk2DictKind::YOMITAN_AST);
    const uint32_t entry_count = is_yomitan
        ? static_cast<uint32_t>(yomitan_entries_.size())
        : static_cast<uint32_t>(jmdict_entries_.size());

    // ---------------------------------------------------------------------------------------------
    // 1. Lexicographical Entry Reordering (maximizes delta locality & Zstd cross-entry similarity)
    // ---------------------------------------------------------------------------------------------
    std::vector<uint32_t> order(entry_count);
    for (uint32_t i = 0; i < entry_count; ++i) order[i] = i;

    if (!is_yomitan) {
        std::sort(order.begin(), order.end(), [&](uint32_t a, uint32_t b) {
            if (jmdict_entries_[a].sort_key != jmdict_entries_[b].sort_key)
                return jmdict_entries_[a].sort_key < jmdict_entries_[b].sort_key;
            return jmdict_entries_[a].freq_rank < jmdict_entries_[b].freq_rank;
        });
    } else {
        std::sort(order.begin(), order.end(), [&](uint32_t a, uint32_t b) {
            if (yomitan_entries_[a].reading != yomitan_entries_[b].reading)
                return yomitan_entries_[a].reading < yomitan_entries_[b].reading;
            if (yomitan_entries_[a].headword != yomitan_entries_[b].headword)
                return yomitan_entries_[a].headword < yomitan_entries_[b].headword;
            return yomitan_entries_[a].score > yomitan_entries_[b].score;
        });
    }

    // Map old_id -> new_id so multi_pitch entries remap cleanly
    std::vector<uint32_t> old_to_new(entry_count);
    for (uint32_t new_id = 0; new_id < entry_count; ++new_id) {
        old_to_new[order[new_id]] = new_id;
    }
    for (auto& mp : multipitch_) {
        if (mp.entry_id < entry_count) mp.entry_id = old_to_new[mp.entry_id];
    }
    std::sort(multipitch_.begin(), multipitch_.end(),
              [](const MultiPitchEntry& a, const MultiPitchEntry& b) { return a.entry_id < b.entry_id; });

    // ---------------------------------------------------------------------------------------------
    // 2. Pack Entry Frames + EntryMeta2 + Key Pairs
    // ---------------------------------------------------------------------------------------------
    std::vector<EntryMeta2> metas(entry_count);
    std::vector<std::pair<std::vector<uint8_t>, uint32_t>> encoded_key_pairs;

    auto encode_key = [&](const std::string& utf8) -> std::vector<uint8_t> {
        if (use_jp_lex_) return jp_lex_encode_vec(utf8.data(), utf8.size());
        return std::vector<uint8_t>(utf8.begin(), utf8.end());
    };

    std::vector<std::vector<uint8_t>> raw_frames_a, raw_frames_b;
    size_t total_raw_ast_bytes = 0;

    if (!is_yomitan) {
        // Dual-Stream Columnar 16 KB batching for JMDICT_BUNDLED
        std::vector<uint32_t> batch;
        batch.reserve(255);
        size_t est_a = 0, est_b = 0;

        auto flush_jmdict_batch = [&]() {
            if (batch.empty()) return;
            const uint16_t bid = static_cast<uint16_t>(raw_frames_a.size());
            std::vector<uint8_t> fa, fb;
            fa.reserve(8192);
            fb.reserve(12288);

            const uint8_t N = static_cast<uint8_t>(batch.size());
            fa.push_back(N);
            fb.push_back(N);

            int32_t prev_seq = 0;
            for (uint8_t bi = 0; bi < N; ++bi) {
                const uint32_t new_id = batch[bi];
                const auto& e = jmdict_entries_[order[new_id]];
                metas[new_id] = EntryMeta2::pack(
                    e.freq_rank, e.pos_mask, e.common, e.jlpt,
                    bid, bi, e.primary_pitch, e.multi_pitch, e.kana_only, e.has_restr);

                append_uleb128(fa, zigzag_encode(static_cast<int32_t>(e.seq_id) - prev_seq));
                prev_seq = static_cast<int32_t>(e.seq_id);
            }
            for (uint32_t new_id : batch) append_uleb128(fa, jmdict_entries_[order[new_id]].pitch_id);
            for (uint32_t new_id : batch) {
                const auto& p = jmdict_entries_[order[new_id]].pos_ids;
                append_uleb128(fa, static_cast<uint32_t>(p.size()));
                for (uint32_t id : p) append_uleb128(fa, id);
            }
            for (uint32_t new_id : batch) {
                const auto& m = jmdict_entries_[order[new_id]].misc_ids;
                append_uleb128(fa, static_cast<uint32_t>(m.size()));
                for (uint32_t id : m) append_uleb128(fa, id);
            }

            // Columnar JP-Lex Kanji Forms
            std::vector<uint8_t> k_bytes;
            for (uint32_t new_id : batch) {
                fa.push_back(static_cast<uint8_t>(std::min<size_t>(255, jmdict_entries_[order[new_id]].kanji_forms.size())));
            }
            for (uint32_t new_id : batch) {
                const auto& kf = jmdict_entries_[order[new_id]].kanji_forms;
                size_t cnt = std::min<size_t>(255, kf.size());
                for (size_t k = 0; k < cnt; ++k) {
                    auto enc = encode_key(kf[k]);
                    append_uleb128(fa, static_cast<uint32_t>(enc.size()));
                    k_bytes.insert(k_bytes.end(), enc.begin(), enc.end());
                }
            }
            fa.insert(fa.end(), k_bytes.begin(), k_bytes.end());

            // Columnar JP-Lex Readings
            std::vector<uint8_t> r_bytes;
            for (uint32_t new_id : batch) {
                fa.push_back(static_cast<uint8_t>(std::min<size_t>(255, jmdict_entries_[order[new_id]].readings.size())));
            }
            for (uint32_t new_id : batch) {
                const auto& rf = jmdict_entries_[order[new_id]].readings;
                size_t cnt = std::min<size_t>(255, rf.size());
                for (size_t k = 0; k < cnt; ++k) {
                    auto enc = encode_key(rf[k]);
                    append_uleb128(fa, static_cast<uint32_t>(enc.size()));
                    r_bytes.insert(r_bytes.end(), enc.begin(), enc.end());
                }
            }
            fa.insert(fa.end(), r_bytes.begin(), r_bytes.end());

            // Stream B: English Glosses
            std::vector<uint8_t> g_bytes;
            for (uint32_t new_id : batch) {
                fb.push_back(static_cast<uint8_t>(std::min<size_t>(255, jmdict_entries_[order[new_id]].senses.size())));
            }
            for (uint32_t new_id : batch) {
                const auto& ss = jmdict_entries_[order[new_id]].senses;
                size_t sc = std::min<size_t>(255, ss.size());
                for (size_t s = 0; s < sc; ++s) {
                    append_uleb128(fb, ss[s].pos_id);
                    size_t gc = std::min<size_t>(255, ss[s].glosses.size());
                    fb.push_back(static_cast<uint8_t>(gc));
                    for (size_t g = 0; g < gc; ++g) {
                        const auto& gs = ss[s].glosses[g];
                        append_uleb128(fb, static_cast<uint32_t>(gs.size()));
                        g_bytes.insert(g_bytes.end(), gs.begin(), gs.end());
                    }
                }
            }
            fb.insert(fb.end(), g_bytes.begin(), g_bytes.end());

            raw_frames_a.push_back(std::move(fa));
            raw_frames_b.push_back(std::move(fb));
            batch.clear();
            est_a = 0;
            est_b = 0;
        };

        for (uint32_t new_id = 0; new_id < entry_count; ++new_id) {
            const auto& e = jmdict_entries_[order[new_id]];
            for (const auto& k : e.keys) {
                if (!k.empty() && k.size() <= kMaxKeyBytes) {
                    encoded_key_pairs.emplace_back(encode_key(k), new_id);
                }
            }
            size_t ea = 32;
            for (const auto& s : e.kanji_forms) ea += s.size() + 2;
            for (const auto& s : e.readings) ea += s.size() + 2;
            size_t eb = 16;
            for (const auto& s : e.senses) {
                eb += 4;
                for (const auto& g : s.glosses) eb += g.size() + 2;
            }
            if (!batch.empty() && (batch.size() >= 250 || est_a + ea > 14000 || est_b + eb > 14000)) {
                flush_jmdict_batch();
            }
            batch.push_back(new_id);
            est_a += ea;
            est_b += eb;
        }
        flush_jmdict_batch();
    } else {
        // Single-Stream Binary AST 16 KB frames for YOMITAN_AST
        std::vector<std::vector<uint8_t>> cur_recs;
        std::vector<uint32_t> cur_ids;
        size_t cur_bytes = 3;

        auto flush_yomitan_batch = [&]() {
            if (cur_recs.empty()) return;
            const uint16_t bid = static_cast<uint16_t>(raw_frames_a.size());
            const uint8_t N = static_cast<uint8_t>(cur_recs.size());
            std::vector<uint8_t> frame;
            frame.reserve(cur_bytes + N * 2 + 4);
            frame.push_back(N);
            const size_t table_off = frame.size();
            frame.resize(table_off + (N + 1) * 2, 0);

            for (uint8_t bi = 0; bi < N; ++bi) {
                const uint16_t off = static_cast<uint16_t>(frame.size());
                std::memcpy(frame.data() + table_off + bi * 2, &off, 2);
                frame.insert(frame.end(), cur_recs[bi].begin(), cur_recs[bi].end());

                const uint32_t new_id = cur_ids[bi];
                const auto& e = yomitan_entries_[order[new_id]];
                uint16_t rank = e.score > 0 ? static_cast<uint16_t>(std::max(1, 65535 - e.score)) : kFreqUnranked;
                metas[new_id] = EntryMeta2::pack(
                    rank, 0, e.score > 0, 0, bid, bi, kPitchNone, false, e.reading.empty(), false);
            }
            const uint16_t end_off = static_cast<uint16_t>(frame.size());
            std::memcpy(frame.data() + table_off + N * 2, &end_off, 2);

            total_raw_ast_bytes += frame.size();
            raw_frames_a.push_back(std::move(frame));
            cur_recs.clear();
            cur_ids.clear();
            cur_bytes = 3;
        };

        for (uint32_t new_id = 0; new_id < entry_count; ++new_id) {
            const auto& e = yomitan_entries_[order[new_id]];
            if (!e.headword.empty() && e.headword.size() <= kMaxKeyBytes) {
                encoded_key_pairs.emplace_back(encode_key(e.headword), new_id);
            }
            if (!e.reading.empty() && e.reading != e.headword && e.reading.size() <= kMaxKeyBytes) {
                encoded_key_pairs.emplace_back(encode_key(e.reading), new_id);
            }

            std::vector<uint8_t> rec;
            auto hw_enc = encode_key(e.headword);
            auto rd_enc = encode_key(e.reading);
            append_uleb128(rec, static_cast<uint32_t>(hw_enc.size()));
            rec.insert(rec.end(), hw_enc.begin(), hw_enc.end());
            append_uleb128(rec, static_cast<uint32_t>(rd_enc.size()));
            rec.insert(rec.end(), rd_enc.begin(), rd_enc.end());
            append_uleb128(rec, e.def_tag_id);
            append_uleb128(rec, e.rules_id);
            append_uleb128(rec, zigzag_encode(e.score));
            append_uleb128(rec, e.sequence);
            append_uleb128(rec, e.term_tag_id);
            rec.insert(rec.end(), e.ast_bytes.begin(), e.ast_bytes.end());

            if (rec.size() + 8 > kDefaultFrameSize) return false;
            if (!cur_recs.empty() && (cur_recs.size() >= 250 || cur_bytes + rec.size() + 2 > kDefaultFrameSize)) {
                flush_yomitan_batch();
            }
            cur_bytes += rec.size() + 2;
            cur_recs.push_back(std::move(rec));
            cur_ids.push_back(new_id);
        }
        flush_yomitan_batch();
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Train Per-Dictionary Zstd Dictionaries (fastCover) & Compress Payload Frames
    // ---------------------------------------------------------------------------------------------
    std::vector<uint8_t> dict0, dict1;
    int32_t eff_level = zstd_level_;
    if (!is_yomitan) {
        dict0 = train_fastcover_dict(raw_frames_a, 16384u);
        dict1 = train_fastcover_dict(raw_frames_b, 32768u);
    } else {
        // Per #37: train 32 KB fastCover dict for >=500 KB Yomitan dicts; fast Zstd-3 no-dict for tiny ones
        if (total_raw_ast_bytes >= 500 * 1024) {
            dict0 = train_fastcover_dict(raw_frames_a, 32768u);
        } else {
            eff_level = std::min(zstd_level_, 3);
        }
    }

    ZSTD_CCtx* cctx = ZSTD_createCCtx();
    if (!cctx) return false;
    ZSTD_CDict* cdict0 = !dict0.empty() ? ZSTD_createCDict(dict0.data(), dict0.size(), eff_level) : nullptr;
    ZSTD_CDict* cdict1 = !dict1.empty() ? ZSTD_createCDict(dict1.data(), dict1.size(), eff_level) : nullptr;

    std::vector<uint8_t> payload_pool;
    std::vector<Gdk2DualFrameDesc> dual_dir;
    std::vector<FrameDesc> single_dir;

    if (!is_yomitan) {
        dual_dir.resize(raw_frames_a.size());
        for (size_t f = 0; f < raw_frames_a.size(); ++f) {
            if (!zstd_compress_frame(cctx, cdict0, eff_level, raw_frames_a[f], payload_pool,
                                     dual_dir[f].off_a, dual_dir[f].len_a) ||
                !zstd_compress_frame(cctx, cdict1 ? cdict1 : cdict0, eff_level, raw_frames_b[f], payload_pool,
                                     dual_dir[f].off_b, dual_dir[f].len_b)) {
                if (cdict0) ZSTD_freeCDict(cdict0);
                if (cdict1) ZSTD_freeCDict(cdict1);
                ZSTD_freeCCtx(cctx);
                return false;
            }
        }
    } else {
        single_dir.resize(raw_frames_a.size());
        for (size_t f = 0; f < raw_frames_a.size(); ++f) {
            if (!zstd_compress_frame(cctx, cdict0, eff_level, raw_frames_a[f], payload_pool,
                                     single_dir[f].pool_off, single_dir[f].comp_len)) {
                if (cdict0) ZSTD_freeCDict(cdict0);
                ZSTD_freeCCtx(cctx);
                return false;
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Build JP-Lex Front-Coded Key Index (Fast mmap FC16 OR 4 KB Zstd Compressed Buckets)
    // ---------------------------------------------------------------------------------------------
    std::sort(encoded_key_pairs.begin(), encoded_key_pairs.end(),
              [&](const auto& a, const auto& b) {
                  if (a.first != b.first) return a.first < b.first;
                  if (metas[a.second].freq_rank() != metas[b.second].freq_rank())
                      return metas[a.second].freq_rank() < metas[b.second].freq_rank();
                  return a.second < b.second;
              });

    struct KeyGrp { std::vector<uint8_t> key; std::vector<uint32_t> ids; };
    std::vector<KeyGrp> kgroups;
    for (const auto& kp : encoded_key_pairs) {
        if (kgroups.empty() || kgroups.back().key != kp.first) {
            kgroups.push_back(KeyGrp{kp.first, {kp.second}});
        } else if (kgroups.back().ids.back() != kp.second) {
            kgroups.back().ids.push_back(kp.second);
        }
    }

    auto append_fc_key = [](std::vector<uint8_t>& out,
                            const std::vector<uint8_t>& prev_k,
                            const std::vector<uint8_t>& cur_k,
                            const std::vector<uint32_t>& ids,
                            int32_t& prev_eid) {
        size_t lcp = 0;
        const size_t m = std::min(prev_k.size(), cur_k.size());
        while (lcp < m && prev_k[lcp] == cur_k[lcp]) ++lcp;
        const size_t suf = cur_k.size() - lcp;
        const bool multi = ids.size() > 1;
        uint8_t tag = static_cast<uint8_t>((std::min<size_t>(lcp, 15) << 4) |
                                           (multi ? 8u : 0u) |
                                           std::min<size_t>(suf, 7));
        out.push_back(tag);
        if (lcp >= 15) append_uleb128(out, static_cast<uint32_t>(lcp - 15));
        if (suf >= 7) append_uleb128(out, static_cast<uint32_t>(suf - 7));
        out.insert(out.end(), cur_k.begin() + lcp, cur_k.end());

        const int32_t eid0 = static_cast<int32_t>(ids[0]);
        append_uleb128(out, zigzag_encode(eid0 - prev_eid));
        prev_eid = eid0;
        if (multi) {
            append_uleb128(out, static_cast<uint32_t>(ids.size() - 1));
            int32_t last = eid0;
            for (size_t p = 1; p < ids.size(); ++p) {
                int32_t cur = static_cast<int32_t>(ids[p]);
                append_uleb128(out, zigzag_encode(cur - last));
                last = cur;
            }
        }
    };

    std::vector<L1DirEntry> l1_dir;
    std::vector<uint8_t> first_keys_pool;
    std::vector<uint8_t> blocks_pool;
    uint32_t bucket_uncomp = 0;

    if (!compressed_key_buckets_) {
        for (size_t i = 0; i < kgroups.size(); i += kMaxKeysPerBlock) {
            const size_t cnt = std::min<size_t>(kMaxKeysPerBlock, kgroups.size() - i);
            const uint32_t fk_off = static_cast<uint32_t>(first_keys_pool.size());
            append_uleb128(first_keys_pool, static_cast<uint32_t>(kgroups[i].key.size()));
            first_keys_pool.insert(first_keys_pool.end(), kgroups[i].key.begin(), kgroups[i].key.end());

            const uint32_t blk_off = static_cast<uint32_t>(blocks_pool.size());
            l1_dir.push_back(L1DirEntry{fk_off, blk_off});
            blocks_pool.push_back(static_cast<uint8_t>(cnt));

            std::vector<uint8_t> prev_k;
            int32_t prev_eid = 0;
            for (size_t k = 0; k < cnt; ++k) {
                append_fc_key(blocks_pool, prev_k, kgroups[i + k].key, kgroups[i + k].ids, prev_eid);
                prev_k = kgroups[i + k].key;
            }
        }
    } else {
        bucket_uncomp = 4096;
        size_t i = 0;
        while (i < kgroups.size()) {
            const uint32_t fk_off = static_cast<uint32_t>(first_keys_pool.size());
            append_uleb128(first_keys_pool, static_cast<uint32_t>(kgroups[i].key.size()));
            first_keys_pool.insert(first_keys_pool.end(), kgroups[i].key.begin(), kgroups[i].key.end());

            std::vector<uint8_t> raw_b;
            raw_b.reserve(4096);
            raw_b.resize(2, 0);  // u16 key_count placeholder
            std::vector<uint8_t> prev_k;
            int32_t prev_eid = 0;
            uint16_t cnt = 0;
            while (i < kgroups.size() && cnt < 65535) {
                const size_t before = raw_b.size();
                append_fc_key(raw_b, prev_k, kgroups[i].key, kgroups[i].ids, prev_eid);
                if (cnt > 0 && raw_b.size() > 4096) {
                    raw_b.resize(before);
                    break;
                }
                prev_k = kgroups[i].key;
                ++cnt;
                ++i;
            }
            std::memcpy(raw_b.data(), &cnt, 2);

            const uint32_t blk_off = static_cast<uint32_t>(blocks_pool.size());
            l1_dir.push_back(L1DirEntry{fk_off, blk_off});

            std::vector<uint8_t> comp(ZSTD_compressBound(raw_b.size()));
            size_t cs = cdict0
                ? ZSTD_compress_usingCDict(cctx, comp.data(), comp.size(), raw_b.data(), raw_b.size(), cdict0)
                : ZSTD_compressCCtx(cctx, comp.data(), comp.size(), raw_b.data(), raw_b.size(), eff_level);
            if (ZSTD_isError(cs)) {
                if (cdict0) ZSTD_freeCDict(cdict0);
                if (cdict1) ZSTD_freeCDict(cdict1);
                ZSTD_freeCCtx(cctx);
                return false;
            }
            blocks_pool.insert(blocks_pool.end(), comp.begin(), comp.begin() + cs);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Pack KANJIDIC2 & Aux Extra (PitchOverflow or Yomitan term_meta)
    // ---------------------------------------------------------------------------------------------
    std::sort(kanji_items_.begin(), kanji_items_.end(),
              [](const StoredKanji& a, const StoredKanji& b) { return a.codepoint < b.codepoint; });
    std::vector<KanjiIndexEntry> kanji_index;
    std::vector<std::vector<uint8_t>> raw_kframes;
    if (!kanji_items_.empty()) raw_kframes.emplace_back();
    for (const auto& ki : kanji_items_) {
        const uint32_t plen = static_cast<uint32_t>(ki.payload.size());
        if (raw_kframes.back().size() + uleb128_size(plen) + plen > kDefaultFrameSize) raw_kframes.emplace_back();
        const uint16_t fid = static_cast<uint16_t>(raw_kframes.size() - 1);
        const uint16_t off = static_cast<uint16_t>(raw_kframes.back().size());
        append_uleb128(raw_kframes.back(), plen);
        raw_kframes.back().insert(raw_kframes.back().end(), ki.payload.begin(), ki.payload.end());
        kanji_index.push_back(KanjiIndexEntry{ki.codepoint, fid, off});
    }
    std::vector<FrameDesc> kanji_ft(raw_kframes.size());
    std::vector<uint8_t> kanji_pool;
    for (size_t f = 0; f < raw_kframes.size(); ++f) {
        if (!zstd_compress_frame(cctx, cdict0, eff_level, raw_kframes[f], kanji_pool,
                                 kanji_ft[f].pool_off, kanji_ft[f].comp_len)) {
            if (cdict0) ZSTD_freeCDict(cdict0);
            if (cdict1) ZSTD_freeCDict(cdict1);
            ZSTD_freeCCtx(cctx);
            return false;
        }
    }

    if (cdict0) ZSTD_freeCDict(cdict0);
    if (cdict1) ZSTD_freeCDict(cdict1);
    ZSTD_freeCCtx(cctx);

    // Extra section: MultiPitch (JMdict) or sorted JP-Lex term_meta (Yomitan)
    std::vector<uint8_t> extra_blob;
    uint32_t extra_count = 0;
    if (!is_yomitan && !multipitch_.empty()) {
        extra_count = static_cast<uint32_t>(multipitch_.size());
        const auto* b = reinterpret_cast<const uint8_t*>(multipitch_.data());
        extra_blob.assign(b, b + multipitch_.size() * sizeof(MultiPitchEntry));
    } else if (is_yomitan && !term_metas_.empty()) {
        // Group term_meta by JP-Lex encoded term
        std::map<std::vector<uint8_t>, std::vector<const StoredTermMeta*>> tm_groups;
        for (const auto& tm : term_metas_) {
            tm_groups[encode_key(tm.term)].push_back(&tm);
        }
        extra_count = static_cast<uint32_t>(tm_groups.size());
        std::vector<L1DirEntry> tdir;
        std::vector<uint8_t> tkpool, tvpool;
        tdir.reserve(extra_count);

        for (const auto& kv : tm_groups) {
            uint32_t koff = static_cast<uint32_t>(tkpool.size());
            append_uleb128(tkpool, static_cast<uint32_t>(kv.first.size()));
            tkpool.insert(tkpool.end(), kv.first.begin(), kv.first.end());

            std::string arr = "[";
            for (size_t j = 0; j < kv.second.size(); ++j) {
                if (j) arr.push_back(',');
                arr += "{\"mode\":\"";
                arr += kv.second[j]->mode;
                arr += "\",\"data\":";
                arr += kv.second[j]->data_json;
                arr.push_back('}');
            }
            arr.push_back(']');

            uint32_t voff = static_cast<uint32_t>(tvpool.size());
            append_uleb128(tvpool, static_cast<uint32_t>(arr.size()));
            tvpool.insert(tvpool.end(), arr.begin(), arr.end());
            tdir.push_back(L1DirEntry{koff, voff});
        }

        const uint32_t keys_off = 20u + extra_count * static_cast<uint32_t>(sizeof(L1DirEntry));
        const uint32_t vals_off = keys_off + static_cast<uint32_t>(tkpool.size());
        uint32_t hdr_vals[5] = {
            extra_count, keys_off, static_cast<uint32_t>(tkpool.size()),
            vals_off, static_cast<uint32_t>(tvpool.size())
        };
        extra_blob.resize(20);
        std::memcpy(extra_blob.data(), hdr_vals, 20);
        const auto* db = reinterpret_cast<const uint8_t*>(tdir.data());
        extra_blob.insert(extra_blob.end(), db, db + tdir.size() * sizeof(L1DirEntry));
        extra_blob.insert(extra_blob.end(), tkpool.begin(), tkpool.end());
        extra_blob.insert(extra_blob.end(), tvpool.begin(), tvpool.end());
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Serialize Schema + Dicts + Assemble 64-byte Aligned GDK2 Image
    // ---------------------------------------------------------------------------------------------
    std::vector<uint8_t> schema_body;
    if (!is_yomitan) {
        append_str_table(schema_body, pos_table_);
        append_str_table(schema_body, misc_table_);
        append_str_table(schema_body, pitch_table_);
    } else {
        yomitan_schema_.serialize(schema_body);
    }

    std::vector<uint8_t> dicts_blob;
    const uint8_t num_dicts = (!dict1.empty()) ? 2 : (!dict0.empty() ? 1 : 0);
    dicts_blob.push_back(num_dicts);
    dicts_blob.push_back(0); dicts_blob.push_back(0); dicts_blob.push_back(0);
    if (num_dicts >= 1) {
        uint32_t l0 = static_cast<uint32_t>(dict0.size());
        dicts_blob.insert(dicts_blob.end(), reinterpret_cast<uint8_t*>(&l0), reinterpret_cast<uint8_t*>(&l0) + 4);
    }
    if (num_dicts == 2) {
        uint32_t l1 = static_cast<uint32_t>(dict1.size());
        dicts_blob.insert(dicts_blob.end(), reinterpret_cast<uint8_t*>(&l1), reinterpret_cast<uint8_t*>(&l1) + 4);
    }
    if (num_dicts >= 1) dicts_blob.insert(dicts_blob.end(), dict0.begin(), dict0.end());
    if (num_dicts == 2) dicts_blob.insert(dicts_blob.end(), dict1.begin(), dict1.end());

    // Build contiguous Key Index section
    std::vector<uint8_t> key_index_blob;
    Gdk2KeyIndexHeader kidx{};
    kidx.l1_count = static_cast<uint32_t>(l1_dir.size());
    kidx.first_keys_off = static_cast<uint32_t>(sizeof(Gdk2KeyIndexHeader) + l1_dir.size() * sizeof(L1DirEntry));
    kidx.first_keys_len = static_cast<uint32_t>(first_keys_pool.size());
    kidx.blocks_off = kidx.first_keys_off + kidx.first_keys_len;
    kidx.blocks_len = static_cast<uint32_t>(blocks_pool.size());
    kidx.bucket_uncomp_size = bucket_uncomp;
    key_index_blob.resize(sizeof(kidx));
    std::memcpy(key_index_blob.data(), &kidx, sizeof(kidx));
    if (!l1_dir.empty()) {
        const auto* lb = reinterpret_cast<const uint8_t*>(l1_dir.data());
        key_index_blob.insert(key_index_blob.end(), lb, lb + l1_dir.size() * sizeof(L1DirEntry));
    }
    key_index_blob.insert(key_index_blob.end(), first_keys_pool.begin(), first_keys_pool.end());
    key_index_blob.insert(key_index_blob.end(), blocks_pool.begin(), blocks_pool.end());

    // Assemble final GDK2 file
    out_image.assign(sizeof(GDict2Header), 0);
    GDict2Header hdr2{};
    std::memcpy(hdr2.magic, kMagic2, 4);
    hdr2.version = kFormatVersion2;
    hdr2.flags = (is_yomitan ? kGdk2FlagYomitanAst : 0u)
               | (use_jp_lex_ ? kGdk2FlagJpLex : 0u)
               | (compressed_key_buckets_ ? kGdk2FlagCompressedKeyBuckets : 0u)
               | (!is_yomitan ? kGdk2FlagDualStreamPayload : 0u)
               | (!kanji_index.empty() ? kGdk2FlagHasKanjiDic : 0u)
               | (!extra_blob.empty() ? kGdk2FlagHasTermMeta : 0u);
    hdr2.entry_count = entry_count;
    hdr2.key_count = static_cast<uint32_t>(kgroups.size());
    hdr2.frame_count = static_cast<uint32_t>(raw_frames_a.size());
    hdr2.kanji_count = static_cast<uint32_t>(kanji_index.size());

    auto append_sec = [&](const void* p, size_t n) -> uint32_t {
        pad_align(out_image, kSectionAlign);
        uint32_t off = static_cast<uint32_t>(out_image.size());
        if (n > 0 && p) {
            const auto* b = static_cast<const uint8_t*>(p);
            out_image.insert(out_image.end(), b, b + n);
        }
        return off;
    };

    // Schema section (u32 len + body)
    pad_align(out_image, kSectionAlign);
    hdr2.schema_off = static_cast<uint32_t>(out_image.size());
    uint32_t slen = static_cast<uint32_t>(schema_body.size());
    out_image.insert(out_image.end(), reinterpret_cast<uint8_t*>(&slen), reinterpret_cast<uint8_t*>(&slen) + 4);
    out_image.insert(out_image.end(), schema_body.begin(), schema_body.end());

    hdr2.dicts_off = append_sec(dicts_blob.data(), dicts_blob.size());
    hdr2.key_index_off = append_sec(key_index_blob.data(), key_index_blob.size());
    hdr2.entry_meta_off = append_sec(metas.data(), metas.size() * sizeof(EntryMeta2));
    if (!is_yomitan) {
        hdr2.frame_dir_off = append_sec(dual_dir.data(), dual_dir.size() * sizeof(Gdk2DualFrameDesc));
    } else {
        hdr2.frame_dir_off = append_sec(single_dir.data(), single_dir.size() * sizeof(FrameDesc));
    }
    hdr2.payload_off = append_sec(payload_pool.data(), payload_pool.size());
    hdr2.payload_len = static_cast<uint32_t>(payload_pool.size());

    // Aux header placeholder + aux subsections
    pad_align(out_image, kSectionAlign);
    hdr2.aux_off = static_cast<uint32_t>(out_image.size());
    out_image.resize(hdr2.aux_off + sizeof(Gdk2AuxHeader), 0);

    Gdk2AuxHeader gaux{};
    gaux.kanji_index_off = append_sec(kanji_index.data(), kanji_index.size() * sizeof(KanjiIndexEntry));
    gaux.kanji_frame_count = static_cast<uint32_t>(kanji_ft.size());
    gaux.kanji_frame_table_off = append_sec(kanji_ft.data(), kanji_ft.size() * sizeof(FrameDesc));
    gaux.kanji_pool_off = append_sec(kanji_pool.data(), kanji_pool.size());
    gaux.kanji_pool_len = static_cast<uint32_t>(kanji_pool.size());
    gaux.extra_off = append_sec(extra_blob.data(), extra_blob.size());
    gaux.extra_len = static_cast<uint32_t>(extra_blob.size());
    gaux.extra_count = extra_count;
    std::memcpy(out_image.data() + hdr2.aux_off, &gaux, sizeof(gaux));

    hdr2.file_size = static_cast<uint32_t>(out_image.size());
    hdr2.header_crc32 = compute_gdk2_header_crc32(hdr2);
    std::memcpy(out_image.data(), &hdr2, sizeof(hdr2));
    return true;
}

bool GDict2Builder::finish_to_file(const char* output_path) {
    std::vector<uint8_t> img;
    return finish_to_memory(img) && write_atomic_file(output_path, img);
}

}  // namespace gdict
}  // namespace gaku
