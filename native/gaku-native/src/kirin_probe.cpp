#include "gaku_native/kirin_probe.h"

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <map>
#include <set>

#if defined(__ANDROID__)
#include <sys/system_properties.h>
#endif

namespace gaku {

namespace {

static std::string to_lower_ascii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

static std::string get_sysprop(const char* name) {
#if defined(__ANDROID__)
    char buf[PROP_VALUE_MAX] = {};
    int len = __system_property_get(name, buf);
    if (len > 0) return std::string(buf, static_cast<size_t>(len));
#else
    (void)name;
#endif
    return {};
}

// Lightweight POSIX FILE reader (avoids pulling ~700 KB of libc++ <iostream>/<fstream>/<locale> into libgaku_native.so)
static bool read_file_text(const char* path, std::string& out) {
    FILE* fp = std::fopen(path, "rb");
    if (!fp) return false;
    out.clear();
    char buf[4096];
    size_t n = 0;
    while ((n = std::fread(buf, 1, sizeof(buf), fp)) > 0) {
        out.append(buf, n);
        if (out.size() > 262144) break;
    }
    std::fclose(fp);
    return !out.empty();
}

static bool read_sysfs_i32(const char* path, int32_t& out) {
    std::string txt;
    if (!read_file_text(path, txt)) return false;
    char* end = nullptr;
    long v = std::strtol(txt.c_str(), &end, 10);
    if (end == txt.c_str()) return false;
    out = static_cast<int32_t>(v);
    return true;
}

static bool read_sysfs_u64(const char* path, uint64_t& out) {
    std::string txt;
    if (!read_file_text(path, txt)) return false;
    char* end = nullptr;
    unsigned long long v = std::strtoull(txt.c_str(), &end, 10);
    if (end == txt.c_str()) return false;
    out = static_cast<uint64_t>(v);
    return true;
}

static bool probe_dlopen_candidates(const char* const* paths, size_t count) {
    for (size_t i = 0; i < count; ++i) {
        void* handle = dlopen(paths[i], RTLD_LAZY | RTLD_LOCAL);
        if (handle != nullptr) {
            dlclose(handle);
            return true;
        }
    }
    return false;
}

static void append_json_escaped(std::string& out, const std::string& s) {
    for (char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20) out.push_back(c);
                break;
        }
    }
}

static void append_int(std::string& out, int32_t v) {
    char buf[24];
    int n = std::snprintf(buf, sizeof(buf), "%d", v);
    if (n > 0) out.append(buf, static_cast<size_t>(n));
}

}  // namespace

KirinGeneration classify_kirin_soc(
    const std::string& platform,
    const std::string& soc_model,
    const std::string& chipname) {
    const std::string combined = to_lower_ascii(platform + " " + soc_model + " " + chipname);

    auto has = [&](const char* needle) -> bool {
        return combined.find(needle) != std::string::npos;
    };

    if (has("kirin9030") || has("kirin 9030") || has("hi36d0")) return KirinGeneration::KIRIN_9030;
    if (has("kirin9020") || has("kirin 9020") || has("hi36c0")) return KirinGeneration::KIRIN_9020;
    if (has("kirin9010") || has("kirin 9010") || has("hi36b0")) return KirinGeneration::KIRIN_9010;
    if (has("kirin9000s") || has("kirin 9000s") || has("kirin9000w") || has("charlotte")) {
        return KirinGeneration::KIRIN_9000S;
    }
    if (has("kirin9000") || has("kirin 9000") || has("hi36a0") || has("baltimore")) {
        return KirinGeneration::KIRIN_9000;
    }
    if (has("kirin990") || has("kirin 990") || has("hi3690")) return KirinGeneration::KIRIN_990;
    if (has("kirin980") || has("kirin 980") || has("hi3680")) return KirinGeneration::KIRIN_980;
    if (has("kirin") || has("hi36") || has("hi62")) return KirinGeneration::KIRIN_OTHER;
    return KirinGeneration::NON_KIRIN;
}

const char* kirin_generation_name(KirinGeneration gen) {
    switch (gen) {
        case KirinGeneration::NON_KIRIN:   return "NON_KIRIN";
        case KirinGeneration::KIRIN_980:   return "KIRIN_980";
        case KirinGeneration::KIRIN_990:   return "KIRIN_990";
        case KirinGeneration::KIRIN_9000:  return "KIRIN_9000";
        case KirinGeneration::KIRIN_9000S: return "KIRIN_9000S";
        case KirinGeneration::KIRIN_9010:  return "KIRIN_9010";
        case KirinGeneration::KIRIN_9020:  return "KIRIN_9020";
        case KirinGeneration::KIRIN_9030:  return "KIRIN_9030";
        case KirinGeneration::KIRIN_OTHER: return "KIRIN_OTHER";
    }
    return "NON_KIRIN";
}

IsaFeatures parse_cpuinfo_isa_features(const std::string& cpuinfo_text) {
    IsaFeatures f{};
    size_t pos = 0;
    const size_t n = cpuinfo_text.size();
    while (pos < n) {
        size_t eol = cpuinfo_text.find('\n', pos);
        if (eol == std::string::npos) eol = n;
        std::string low = to_lower_ascii(cpuinfo_text.substr(pos, eol - pos));
        pos = (eol < n) ? (eol + 1) : n;

        if (low.find("features") == std::string::npos && low.find("flags") == std::string::npos) {
            continue;
        }
        size_t colon = low.find(':');
        if (colon == std::string::npos) continue;

        size_t i = colon + 1;
        while (i < low.size()) {
            while (i < low.size() && std::isspace(static_cast<unsigned char>(low[i]))) ++i;
            size_t start = i;
            while (i < low.size() && !std::isspace(static_cast<unsigned char>(low[i]))) ++i;
            if (i > start) {
                const size_t len = i - start;
                const char* tok = low.c_str() + start;
                if ((len == 7 && std::memcmp(tok, "asimdhp", 7) == 0) ||
                    (len == 4 && std::memcmp(tok, "fphp", 4) == 0)) {
                    f.fp16 = true;
                } else if (len == 7 && std::memcmp(tok, "asimddp", 7) == 0) {
                    f.dotprod = true;
                } else if (len == 4 && std::memcmp(tok, "i8mm", 4) == 0) {
                    f.i8mm = true;
                } else if (len == 4 && std::memcmp(tok, "sve2", 4) == 0) {
                    f.sve2 = true;
                }
            }
        }
    }
    return f;
}

TopologySummary analyze_cpu_topology(const std::vector<CpuCoreTopology>& cores, bool is_kirin) {
    TopologySummary s{};
    s.logical_cores = static_cast<int32_t>(cores.size());
    if (cores.empty()) {
        s.recommended_threads = 4;
        return s;
    }

    // Deduplicate SMT sibling threads sharing (physical_package_id, core_id).
    // On Kirin 9000S/9010/9020 (1+3 Taishan 2-way SMT + 4 Cortex-A510):
    //   12 logical threads -> 8 physical cores (4 big/mid Taishan + 4 little A510).
    std::map<std::pair<int32_t, int32_t>, uint64_t> phys_core_max_freq;
    bool valid_core_ids = false;
    std::set<std::pair<int32_t, int32_t>> seen_pairs;
    for (const auto& c : cores) {
        if (c.core_id >= 0) {
            auto key = std::make_pair(c.physical_package_id, c.core_id);
            if (seen_pairs.count(key) > 0) {
                s.has_smt = true;
            }
            seen_pairs.insert(key);
            valid_core_ids = true;
            uint64_t& freq = phys_core_max_freq[key];
            if (c.max_freq_khz > freq) freq = c.max_freq_khz;
        }
    }

    if (!valid_core_ids || (phys_core_max_freq.size() == 1 && cores.size() >= 4)) {
        phys_core_max_freq.clear();
        s.has_smt = false;
        for (const auto& c : cores) {
            phys_core_max_freq[{0, c.cpu_id}] = c.max_freq_khz;
        }
    }

    s.physical_cores = static_cast<int32_t>(phys_core_max_freq.size());

    uint64_t min_freq = UINT64_MAX;
    uint64_t max_freq = 0;
    for (const auto& kv : phys_core_max_freq) {
        if (kv.second > 0) {
            if (kv.second < min_freq) min_freq = kv.second;
            if (kv.second > max_freq) max_freq = kv.second;
        }
    }

    if (max_freq == 0 || max_freq == min_freq) {
        s.physical_big_cores = std::min(s.physical_cores, 4);
    } else {
        const uint64_t big_threshold = min_freq + (min_freq / 10);
        int32_t big_count = 0;
        for (const auto& kv : phys_core_max_freq) {
            if (kv.second > big_threshold) big_count++;
        }
        s.physical_big_cores = (big_count > 0) ? big_count : std::min(s.physical_cores, 4);
    }

    (void)is_kirin;
    s.recommended_threads = std::clamp(s.physical_big_cores, 2, 4);
    return s;
}

HardwareCapabilities probe_hardware_capabilities() {
    HardwareCapabilities caps{};
    caps.platform        = get_sysprop("ro.board.platform");
    caps.soc_model       = get_sysprop("ro.soc.model");
    caps.chipname        = get_sysprop("ro.hardware.chipname");
    caps.emui_api_level  = get_sysprop("ro.build.hw_emui_api_level");
    caps.harmony_version = get_sysprop("hw_sc.build.platform.version");

    caps.kirin_gen = classify_kirin_soc(caps.platform, caps.soc_model, caps.chipname);
    caps.is_kirin  = (caps.kirin_gen != KirinGeneration::NON_KIRIN);

    std::string cpuinfo;
    if (read_file_text("/proc/cpuinfo", cpuinfo)) {
        caps.isa = parse_cpuinfo_isa_features(cpuinfo);
    }

    std::vector<CpuCoreTopology> cores;
    cores.reserve(16);
    char path[128];
    for (int32_t cpu = 0; cpu < 64; ++cpu) {
        int32_t core_id = -1;
        int32_t pkg_id = 0;
        uint64_t max_freq = 0;
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/topology/core_id", cpu);
        bool has_topo = read_sysfs_i32(path, core_id);
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/topology/physical_package_id", cpu);
        read_sysfs_i32(path, pkg_id);
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        bool has_freq = read_sysfs_u64(path, max_freq);
        if (!has_topo && !has_freq) {
            if (cpu > 0) break;
            continue;
        }
        cores.push_back(CpuCoreTopology{cpu, pkg_id, core_id, max_freq});
    }
    caps.topology = analyze_cpu_topology(cores, caps.is_kirin);

    static const char* const kAiClientPaths[] = {
        "libai_client.so", "/vendor/lib64/libai_client.so", "/system/vendor/lib64/libai_client.so"
    };
    static const char* const kHiaiPaths[] = {
        "libhiai.so", "/vendor/lib64/libhiai.so", "/system/vendor/lib64/libhiai.so"
    };
    static const char* const kHiaiHclPaths[] = {
        "libhiai_hcl_model_runtime.so", "/vendor/lib64/libhiai_hcl_model_runtime.so"
    };
    static const char* const kOpenClPaths[] = {
        "libOpenCL.so", "/vendor/lib64/libOpenCL.so", "/system/vendor/lib64/libOpenCL.so",
        "/vendor/lib64/egl/libGLES_mali.so"
    };

    caps.has_ai_client        = probe_dlopen_candidates(kAiClientPaths, 3);
    caps.has_hiai             = probe_dlopen_candidates(kHiaiPaths, 3);
    caps.has_hiai_hcl_runtime = probe_dlopen_candidates(kHiaiHclPaths, 2);
    caps.has_opencl           = probe_dlopen_candidates(kOpenClPaths, 4);

    return caps;
}

std::string hardware_capabilities_to_json(const HardwareCapabilities& c) {
    std::string out;
    out.reserve(384);
    auto str_field = [&](const char* k, const std::string& v, bool comma) {
        out += '"'; out += k; out += "\":\"";
        append_json_escaped(out, v);
        out += '"';
        if (comma) out += ',';
    };
    auto bool_field = [&](const char* k, bool v, bool comma) {
        out += '"'; out += k; out += "\":";
        out += (v ? "true" : "false");
        if (comma) out += ',';
    };
    auto int_field = [&](const char* k, int32_t v, bool comma) {
        out += '"'; out += k; out += "\":";
        append_int(out, v);
        if (comma) out += ',';
    };

    out += '{';
    str_field("platform", c.platform, true);
    str_field("socModel", c.soc_model, true);
    str_field("chipname", c.chipname, true);
    str_field("emuiApiLevel", c.emui_api_level, true);
    str_field("harmonyVersion", c.harmony_version, true);
    bool_field("isKirin", c.is_kirin, true);
    str_field("kirinGen", kirin_generation_name(c.kirin_gen), true);
    int_field("logicalCores", c.topology.logical_cores, true);
    int_field("physicalCores", c.topology.physical_cores, true);
    int_field("physicalBigCores", c.topology.physical_big_cores, true);
    int_field("recommendedThreads", c.topology.recommended_threads, true);
    bool_field("hasSmt", c.topology.has_smt, true);
    bool_field("isaFp16", c.isa.fp16, true);
    bool_field("isaDotprod", c.isa.dotprod, true);
    bool_field("isaI8mm", c.isa.i8mm, true);
    bool_field("isaSve2", c.isa.sve2, true);
    bool_field("hasAiClient", c.has_ai_client, true);
    bool_field("hasHiai", c.has_hiai, true);
    bool_field("hasHiaiHclRuntime", c.has_hiai_hcl_runtime, true);
    bool_field("hasOpenCl", c.has_opencl, false);
    out += '}';
    return out;
}

}  // namespace gaku
