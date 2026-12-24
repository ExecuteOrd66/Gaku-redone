#include <jni.h>

#include <cstdint>
#include <cstring>
#include <vector>

#include "gaku_native/frame_diff.h"
#include "gaku_native/gdict_builder.h"
#include "gaku_native/gdict_index.h"
#include "gaku_native/jp_lex.h"
#include "gaku_native/kirin_probe.h"
#include "gaku_native/ocr_postproc.h"
#include "gaku_native/ocr_preproc.h"
#include "zstd.h"

namespace {

inline gaku::AutoRescanStateMachine* as_rescan(jlong handle) {
    return reinterpret_cast<gaku::AutoRescanStateMachine*>(static_cast<uintptr_t>(handle));
}

inline gaku::gdict::GDictIndex* as_gdict(jlong handle) {
    return reinterpret_cast<gaku::gdict::GDictIndex*>(static_cast<uintptr_t>(handle));
}

inline gaku::gdict::GDictBuilder* as_gdict_builder(jlong handle) {
    return reinterpret_cast<gaku::gdict::GDictBuilder*>(static_cast<uintptr_t>(handle));
}

inline gaku::gdict::GDict2Builder* as_gdict2_builder(jlong handle) {
    return reinterpret_cast<gaku::gdict::GDict2Builder*>(static_cast<uintptr_t>(handle));
}

static std::string jstr_to_std(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* utf = env->GetStringUTFChars(js, nullptr);
    if (!utf) return {};
    std::string s(utf);
    env->ReleaseStringUTFChars(js, utf);
    return s;
}

static std::vector<std::string> jstr_array_to_vec(JNIEnv* env, jobjectArray arr) {
    std::vector<std::string> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (js) {
            out.push_back(jstr_to_std(env, js));
            env->DeleteLocalRef(js);
        }
    }
    return out;
}

}  // namespace

extern "C" {

// =================================================================================================
// 1. Frame Diff & Auto-Rescan State Machine
// =================================================================================================

JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeCreateRescanState(
    JNIEnv* /*env*/, jclass /*cls*/,
    jint staticMs, jint cooldownMs, jint deadband) {
    gaku::RescanConfig cfg{};
    cfg.static_ms = static_cast<uint32_t>(staticMs > 0 ? staticMs : 100);
    cfg.cooldown_ms = static_cast<uint32_t>(cooldownMs >= 0 ? cooldownMs : 150);
    cfg.deadband = static_cast<uint8_t>(deadband >= 0 && deadband <= 64 ? deadband : gaku::kDefaultDeadband);
    auto* sm = new gaku::AutoRescanStateMachine(cfg);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(sm));
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeDestroyRescanState(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    delete as_rescan(handle);
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeConfigureRescan(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle,
    jint staticMs, jint cooldownMs, jint deadband) {
    auto* sm = as_rescan(handle);
    if (!sm) return;
    gaku::RescanConfig cfg = sm->config();
    cfg.static_ms = static_cast<uint32_t>(staticMs > 0 ? staticMs : 100);
    cfg.cooldown_ms = static_cast<uint32_t>(cooldownMs >= 0 ? cooldownMs : 150);
    cfg.deadband = static_cast<uint8_t>(deadband >= 0 && deadband <= 64 ? deadband : gaku::kDefaultDeadband);
    sm->configure(cfg);
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeSetRescanPaused(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle, jboolean paused) {
    auto* sm = as_rescan(handle);
    if (sm) sm->set_paused(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeResetRescan(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    auto* sm = as_rescan(handle);
    if (sm) sm->reset();
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeNotifyOcrComplete(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle, jlong timestampNs) {
    auto* sm = as_rescan(handle);
    if (sm) sm->notify_ocr_complete(static_cast<int64_t>(timestampNs));
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeUpdateRescanBaseline(
    JNIEnv* env, jclass /*cls*/, jlong handle,
    jobject rgbaBuf, jint rowStride, jint pixelStride,
    jint imgW, jint imgH, jint roiX, jint roiY, jint roiW, jint roiH,
    jlong timestampNs) {
    auto* sm = as_rescan(handle);
    if (!sm || !rgbaBuf) return;
    const auto* rgba = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    if (!rgba) return;
    sm->update_baseline_from_rgba(
        rgba, rowStride, pixelStride, imgW, imgH, roiX, roiY, roiW, roiH,
        static_cast<int64_t>(timestampNs));
}

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeProcessRescanFrame(
    JNIEnv* env, jclass /*cls*/, jlong handle,
    jobject rgbaBuf, jint rowStride, jint pixelStride,
    jint imgW, jint imgH, jint roiX, jint roiY, jint roiW, jint roiH,
    jlong timestampNs, jfloatArray outMetrics) {
    auto* sm = as_rescan(handle);
    if (!sm || !rgbaBuf) return static_cast<jint>(gaku::RescanState::PAUSED);
    const auto* rgba = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    if (!rgba) return static_cast<jint>(gaku::RescanState::PAUSED);

    gaku::RescanDecision dec = sm->process_rgba(
        rgba, rowStride, pixelStride, imgW, imgH, roiX, roiY, roiW, roiH,
        static_cast<int64_t>(timestampNs));

    if (outMetrics && env->GetArrayLength(outMetrics) >= 8) {
        jfloat metrics[8] = {
            static_cast<jfloat>(static_cast<int32_t>(dec.state)),
            dec.should_trigger_ocr ? 1.0f : 0.0f,
            static_cast<jfloat>(dec.recommended_poll_ms),
            static_cast<jfloat>(dec.non_osc_changed_tiles),
            dec.max_non_osc_tile_mean,
            dec.global_mean_sad,
            static_cast<jfloat>(dec.stable_elapsed_ms),
            static_cast<jfloat>(dec.osc_mask),
        };
        env->SetFloatArrayRegion(outMetrics, 0, 8, metrics);
    }
    return static_cast<jint>(dec.state) | (dec.should_trigger_ocr ? 0x100 : 0);
}

// =================================================================================================
// 2. Zero-Alloc PaddleOCR Preprocessors
// =================================================================================================

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeDetPreprocessRgba(
    JNIEnv* env, jclass /*cls*/,
    jobject rgbaBuf, jint srcStride,
    jint srcX, jint srcY, jint srcW, jint srcH,
    jobject dstFloatBuf, jint dstW, jint dstH, jint dstValidW, jint dstValidH,
    jboolean nchw) {
    if (!rgbaBuf || !dstFloatBuf) return;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(dstFloatBuf));
    if (!src || !dst) return;
    if (nchw == JNI_TRUE) {
        gaku::det_rgba_to_bgr_norm_nchw(src, srcStride, srcX, srcY, srcW, srcH, dst, dstW, dstH, dstValidW, dstValidH);
    } else {
        gaku::det_rgba_to_bgr_norm_nhwc(src, srcStride, srcX, srcY, srcW, srcH, dst, dstW, dstH, dstValidW, dstValidH);
    }
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeDetPreprocessRgbaToArray(
    JNIEnv* env, jclass /*cls*/,
    jobject rgbaBuf, jint srcStride,
    jint srcX, jint srcY, jint srcW, jint srcH,
    jfloatArray dstArr, jint dstW, jint dstH, jint dstValidW, jint dstValidH,
    jboolean nchw) {
    if (!rgbaBuf || !dstArr) return;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    if (!src) return;
    if (env->GetArrayLength(dstArr) < dstW * dstH * 3) return;
    jfloat* dst = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(dstArr, nullptr));
    if (!dst) return;
    if (nchw == JNI_TRUE) {
        gaku::det_rgba_to_bgr_norm_nchw(src, srcStride, srcX, srcY, srcW, srcH, dst, dstW, dstH, dstValidW, dstValidH);
    } else {
        gaku::det_rgba_to_bgr_norm_nhwc(src, srcStride, srcX, srcY, srcW, srcH, dst, dstW, dstH, dstValidW, dstValidH);
    }
    env->ReleasePrimitiveArrayCritical(dstArr, dst, 0);
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeRecPreprocessRgba(
    JNIEnv* env, jclass /*cls*/,
    jobject rgbaBuf, jint srcStride,
    jint srcX, jint srcY, jint srcW, jint srcH,
    jobject dstFloatBuf, jint recW, jint recH, jint dstValidW,
    jboolean nchw) {
    if (!rgbaBuf || !dstFloatBuf) return;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(dstFloatBuf));
    if (!src || !dst) return;
    if (nchw == JNI_TRUE) {
        gaku::rec_rgba_to_bgr_norm_nchw(src, srcStride, srcX, srcY, srcW, srcH, dst, recW, recH, dstValidW);
    } else {
        gaku::rec_rgba_to_bgr_norm_nhwc(src, srcStride, srcX, srcY, srcW, srcH, dst, recW, recH, dstValidW);
    }
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeRecPreprocessRgbaToArray(
    JNIEnv* env, jclass /*cls*/,
    jobject rgbaBuf, jint srcStride,
    jint srcX, jint srcY, jint srcW, jint srcH,
    jfloatArray dstArr, jint recW, jint recH, jint dstValidW,
    jboolean nchw) {
    if (!rgbaBuf || !dstArr) return;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuf));
    if (!src) return;
    if (env->GetArrayLength(dstArr) < recW * recH * 3) return;
    jfloat* dst = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(dstArr, nullptr));
    if (!dst) return;
    if (nchw == JNI_TRUE) {
        gaku::rec_rgba_to_bgr_norm_nchw(src, srcStride, srcX, srcY, srcW, srcH, dst, recW, recH, dstValidW);
    } else {
        gaku::rec_rgba_to_bgr_norm_nhwc(src, srcStride, srcX, srcY, srcW, srcH, dst, recW, recH, dstValidW);
    }
    env->ReleasePrimitiveArrayCritical(dstArr, dst, 0);
}

// =================================================================================================
// 3. Vectorized OCR Postprocessors (CTC argmax/top-k + DB threshold CCL)
// =================================================================================================

// outSpanMeta: [classIdx, peakT, numCands] * maxChars (length >= maxChars * 3)
// outSpanFloat: [prob, center] * maxChars (length >= maxChars * 2)
// outCandIdx / outCandProb: length >= maxChars * topK
JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeCtcDecode(
    JNIEnv* env, jclass /*cls*/,
    jfloatArray probsArr, jint T, jint K, jint topK,
    jfloat minProb, jfloat stepWidth,
    jintArray outSpanMeta, jfloatArray outSpanFloat,
    jintArray outCandIdx, jfloatArray outCandProb) {
    if (!probsArr || !outSpanMeta || !outSpanFloat || !outCandIdx || !outCandProb) return 0;
    if (T <= 0 || K <= 1 || topK <= 0) return 0;
    if (topK > gaku::kCtcMaxTopK) topK = gaku::kCtcMaxTopK;

    const jint maxChars = env->GetArrayLength(outSpanMeta) / 3;
    if (maxChars <= 0 || env->GetArrayLength(outSpanFloat) < maxChars * 2 ||
        env->GetArrayLength(outCandIdx) < maxChars * topK ||
        env->GetArrayLength(outCandProb) < maxChars * topK ||
        env->GetArrayLength(probsArr) < static_cast<jlong>(T) * K) {
        return 0;
    }

    std::vector<gaku::CtcDecodedChar> decoded(static_cast<size_t>(maxChars));
    jfloat* probs = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(probsArr, nullptr));
    if (!probs) return 0;
    const int32_t count = gaku::ctc_argmax_topk(
        probs, T, K, topK, minProb, stepWidth, decoded.data(), maxChars);
    env->ReleasePrimitiveArrayCritical(probsArr, probs, JNI_ABORT);

    if (count > 0) {
        std::vector<jint> meta(static_cast<size_t>(count) * 3);
        std::vector<jfloat> flt(static_cast<size_t>(count) * 2);
        std::vector<jint> cidx(static_cast<size_t>(count) * topK, -1);
        std::vector<jfloat> cprob(static_cast<size_t>(count) * topK, 0.0f);

        for (int32_t i = 0; i < count; ++i) {
            const auto& d = decoded[i];
            meta[i * 3 + 0] = d.class_idx;
            meta[i * 3 + 1] = d.peak_t;
            meta[i * 3 + 2] = d.num_cands;
            flt[i * 2 + 0] = d.prob;
            flt[i * 2 + 1] = d.center;
            for (int32_t j = 0; j < d.num_cands && j < topK; ++j) {
                cidx[i * topK + j] = d.cand_idx[j];
                cprob[i * topK + j] = d.cand_prob[j];
            }
        }
        env->SetIntArrayRegion(outSpanMeta, 0, count * 3, meta.data());
        env->SetFloatArrayRegion(outSpanFloat, 0, count * 2, flt.data());
        env->SetIntArrayRegion(outCandIdx, 0, count * topK, cidx.data());
        env->SetFloatArrayRegion(outCandProb, 0, count * topK, cprob.data());
    }
    return count;
}

// outBoxes: flattened [left, top, right, bottom] * maxBoxes (length >= maxBoxes * 4)
JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeDbPostProcess(
    JNIEnv* env, jclass /*cls*/,
    jfloatArray probArr, jint d, jint nw, jint nh,
    jfloat detThresh, jfloat boxThresh, jfloat unclipRatio,
    jfloat scale, jint origW, jint origH,
    jintArray outBoxes) {
    if (!probArr || !outBoxes || d <= 0 || nw <= 0 || nh <= 0) return 0;
    const jint maxBoxes = env->GetArrayLength(outBoxes) / 4;
    if (maxBoxes <= 0 || env->GetArrayLength(probArr) < d * nh) return 0;

    std::vector<gaku::DbBox> boxes(static_cast<size_t>(maxBoxes));
    jfloat* prob = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(probArr, nullptr));
    if (!prob) return 0;
    const int32_t count = gaku::db_threshold_ccl(
        prob, d, nw, nh, detThresh, boxThresh, unclipRatio, scale, origW, origH,
        boxes.data(), maxBoxes);
    env->ReleasePrimitiveArrayCritical(probArr, prob, JNI_ABORT);

    if (count > 0) {
        std::vector<jint> flat(static_cast<size_t>(count) * 4);
        for (int32_t i = 0; i < count; ++i) {
            flat[i * 4 + 0] = boxes[i].left;
            flat[i * 4 + 1] = boxes[i].top;
            flat[i * 4 + 2] = boxes[i].right;
            flat[i * 4 + 3] = boxes[i].bottom;
        }
        env->SetIntArrayRegion(outBoxes, 0, count * 4, flat.data());
    }
    return count;
}

// =================================================================================================
// 4. `.gdict` (`GDK1`) Zero-Copy mmap Dictionary Engine
// =================================================================================================

JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictOpenFd(
    JNIEnv* /*env*/, jclass /*cls*/, jint fd, jlong offset, jlong length) {
    if (fd < 0 || offset < 0 || length <= 0) return 0;
    auto* idx = new gaku::gdict::GDictIndex();
    if (!idx->open_fd(fd, static_cast<uint64_t>(offset), static_cast<uint64_t>(length))) {
        delete idx;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(idx));
}

JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictOpenPath(
    JNIEnv* env, jclass /*cls*/, jstring jpath) {
    if (!jpath) return 0;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return 0;
    auto* idx = new gaku::gdict::GDictIndex();
    bool ok = idx->open_path(path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ok) {
        delete idx;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(idx));
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictClose(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    delete as_gdict(handle);
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictStats(
    JNIEnv* env, jclass /*cls*/, jlong handle, jlongArray outStats) {
    auto* idx = as_gdict(handle);
    if (!idx || !outStats || env->GetArrayLength(outStats) < 6) return JNI_FALSE;
    auto s = idx->stats();
    jlong arr[6] = {
        static_cast<jlong>(s.entry_count),
        static_cast<jlong>(s.form_count),
        static_cast<jlong>(s.kanji_count),
        static_cast<jlong>(s.frame_count),
        static_cast<jlong>(s.cache_hits),
        static_cast<jlong>(s.cache_misses),
    };
    env->SetLongArrayRegion(outStats, 0, 6, arr);
    return JNI_TRUE;
}

JNIEXPORT jintArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictLookupExact(
    JNIEnv* env, jclass /*cls*/, jlong handle, jstring jkey) {
    auto* idx = as_gdict(handle);
    if (!idx || !jkey) return env->NewIntArray(0);

    const char* utf = env->GetStringUTFChars(jkey, nullptr);
    if (!utf) return env->NewIntArray(0);
    const size_t len = std::strlen(utf);

    std::vector<uint32_t> ids;
    idx->lookup_exact(utf, len, ids);
    env->ReleaseStringUTFChars(jkey, utf);

    jintArray arr = env->NewIntArray(static_cast<jsize>(ids.size()));
    if (arr && !ids.empty()) {
        env->SetIntArrayRegion(arr, 0, static_cast<jsize>(ids.size()),
                               reinterpret_cast<const jint*>(ids.data()));
    }
    return arr;
}

// Flattened format: repeated [byteLen, idCount, id0, id1, ...]
JNIEXPORT jintArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictLookupPrefixes(
    JNIEnv* env, jclass /*cls*/, jlong handle, jstring jtext, jint maxBytes) {
    auto* idx = as_gdict(handle);
    if (!idx || !jtext || maxBytes <= 0) return env->NewIntArray(0);

    const char* utf = env->GetStringUTFChars(jtext, nullptr);
    if (!utf) return env->NewIntArray(0);
    const size_t len = std::strlen(utf);

    std::vector<gaku::gdict::PrefixMatch> matches;
    idx->lookup_prefixes(utf, len, static_cast<size_t>(maxBytes), matches);
    env->ReleaseStringUTFChars(jtext, utf);

    std::vector<jint> flat;
    for (const auto& m : matches) {
        flat.push_back(static_cast<jint>(m.byte_len));
        flat.push_back(static_cast<jint>(m.entry_ids.size()));
        for (uint32_t eid : m.entry_ids) flat.push_back(static_cast<jint>(eid));
    }

    jintArray arr = env->NewIntArray(static_cast<jsize>(flat.size()));
    if (arr && !flat.empty()) {
        env->SetIntArrayRegion(arr, 0, static_cast<jsize>(flat.size()), flat.data());
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetMeta(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle, jint entryId) {
    auto* idx = as_gdict(handle);
    if (!idx || entryId < 0) return -1;
    uint64_t u64 = 0;
    if (!idx->get_entry_meta_u64(static_cast<uint32_t>(entryId), u64)) return -1;
    return static_cast<jlong>(u64);
}

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetMetaBatch(
    JNIEnv* env, jclass /*cls*/, jlong handle, jintArray entryIds, jlongArray outMeta) {
    auto* idx = as_gdict(handle);
    if (!idx || !entryIds || !outMeta) return 0;
    const jsize n = env->GetArrayLength(entryIds);
    if (n <= 0 || env->GetArrayLength(outMeta) < n) return 0;

    std::vector<jint> ids(static_cast<size_t>(n));
    env->GetIntArrayRegion(entryIds, 0, n, ids.data());
    std::vector<jlong> metas(static_cast<size_t>(n), -1);

    int32_t ok = 0;
    for (jsize i = 0; i < n; ++i) {
        uint64_t u64 = 0;
        if (ids[i] >= 0 && idx->get_entry_meta_u64(static_cast<uint32_t>(ids[i]), u64)) {
            metas[i] = static_cast<jlong>(u64);
            ok++;
        }
    }
    env->SetLongArrayRegion(outMeta, 0, n, metas.data());
    return ok;
}

JNIEXPORT jbyteArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetEntryPayload(
    JNIEnv* env, jclass /*cls*/, jlong handle, jint entryId) {
    auto* idx = as_gdict(handle);
    if (!idx || entryId < 0) return nullptr;
    std::vector<uint8_t> payload;
    if (!idx->get_entry_payload(static_cast<uint32_t>(entryId), payload)) return nullptr;

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(payload.size()));
    if (arr && !payload.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(payload.size()),
                                reinterpret_cast<const jbyte*>(payload.data()));
    }
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetKanjiPayload(
    JNIEnv* env, jclass /*cls*/, jlong handle, jint codepoint) {
    auto* idx = as_gdict(handle);
    if (!idx || codepoint < 0) return nullptr;
    std::vector<uint8_t> payload;
    if (!idx->get_kanji_payload(static_cast<uint32_t>(codepoint), payload)) return nullptr;

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(payload.size()));
    if (arr && !payload.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(payload.size()),
                                reinterpret_cast<const jbyte*>(payload.data()));
    }
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetMultiPitch(
    JNIEnv* env, jclass /*cls*/, jlong handle, jint entryId) {
    auto* idx = as_gdict(handle);
    if (!idx || entryId < 0) return nullptr;
    gaku::gdict::MultiPitchEntry mp{};
    if (!idx->get_multi_pitch(static_cast<uint32_t>(entryId), mp) || mp.count == 0) return nullptr;
    const jsize n = mp.count <= 7 ? mp.count : 7;
    jbyteArray arr = env->NewByteArray(n);
    if (arr) {
        env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte*>(mp.downsteps));
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetFlags(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    auto* idx = as_gdict(handle);
    if (!idx) return 0;
    return static_cast<jint>(idx->flags());
}

// --- GDK2 Extended Reader Endpoints ---

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetFormatVersion(
    JNIEnv* /*env*/, jclass /*cls*/, jlong handle) {
    auto* idx = as_gdict(handle);
    return idx ? static_cast<jint>(idx->format_version()) : 0;
}

JNIEXPORT jstring JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetSchemaJson(
    JNIEnv* env, jclass /*cls*/, jlong handle) {
    auto* idx = as_gdict(handle);
    if (!idx) return nullptr;
    std::string json;
    if (!idx->get_schema_json(json)) return nullptr;
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT jstring JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictGetEntryJson(
    JNIEnv* env, jclass /*cls*/, jlong handle, jint entryId) {
    auto* idx = as_gdict(handle);
    if (!idx || entryId < 0) return nullptr;
    std::string json;
    if (!idx->get_entry_json(static_cast<uint32_t>(entryId), json)) return nullptr;
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT jstring JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictLookupTermMeta(
    JNIEnv* env, jclass /*cls*/, jlong handle, jstring jkey) {
    auto* idx = as_gdict(handle);
    if (!idx || !jkey) return nullptr;
    std::string key = jstr_to_std(env, jkey);
    std::string json;
    if (!idx->lookup_term_meta(key.data(), key.size(), json)) return nullptr;
    return env->NewStringUTF(json.c_str());
}

// =================================================================================================
// 4b. Legacy GDK1 Streaming Builder (kept for backward compatibility)
// =================================================================================================

JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderCreate(
    JNIEnv* /*env*/, jclass /*cls*/,
    jint flags, jint zstdLevel, jboolean trainDict) {
    auto* b = new gaku::gdict::GDictBuilder(
        static_cast<uint16_t>(flags & 0xFFFF),
        static_cast<int32_t>(zstdLevel),
        trainDict == JNI_TRUE);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(b));
}

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderAddEntry(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jobjectArray jkeys,
    jint freqRank, jint posMask, jboolean common, jboolean kanaOnly,
    jint jlpt, jint pitchDownstep, jboolean hasRestr,
    jbyteArray jpayload) {
    auto* b = as_gdict_builder(builderHandle);
    if (!b || !jkeys || !jpayload) return -1;

    std::vector<std::string> keys = jstr_array_to_vec(env, jkeys);
    const jsize plen = env->GetArrayLength(jpayload);
    jbyte* pbytes = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(jpayload, nullptr));
    if (!pbytes && plen > 0) return -1;
    const int32_t eid = b->add_entry(
        keys,
        static_cast<uint16_t>(freqRank & 0xFFFF),
        static_cast<uint16_t>(posMask & 0x7FF),
        common == JNI_TRUE,
        kanaOnly == JNI_TRUE,
        static_cast<uint8_t>(jlpt & 0x7),
        static_cast<uint8_t>(pitchDownstep & 0x1F),
        hasRestr == JNI_TRUE,
        reinterpret_cast<const uint8_t*>(pbytes),
        static_cast<size_t>(plen));
    if (pbytes) env->ReleasePrimitiveArrayCritical(jpayload, pbytes, JNI_ABORT);
    return eid;
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderAddKanji(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jint codepoint, jbyteArray jpayload) {
    auto* b = as_gdict_builder(builderHandle);
    if (!b || !jpayload || codepoint < 0) return JNI_FALSE;
    const jsize plen = env->GetArrayLength(jpayload);
    jbyte* pbytes = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(jpayload, nullptr));
    if (!pbytes && plen > 0) return JNI_FALSE;
    const bool ok = b->add_kanji(
        static_cast<uint32_t>(codepoint),
        reinterpret_cast<const uint8_t*>(pbytes),
        static_cast<size_t>(plen));
    if (pbytes) env->ReleasePrimitiveArrayCritical(jpayload, pbytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderAddMultiPitch(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jint entryId, jbyteArray jdownsteps) {
    auto* b = as_gdict_builder(builderHandle);
    if (!b || !jdownsteps || entryId < 0) return JNI_FALSE;
    const jsize n = env->GetArrayLength(jdownsteps);
    if (n <= 0) return JNI_FALSE;
    uint8_t buf[7];
    const jsize cnt = n > 7 ? 7 : n;
    env->GetByteArrayRegion(jdownsteps, 0, cnt, reinterpret_cast<jbyte*>(buf));
    return b->add_multi_pitch(static_cast<uint32_t>(entryId), buf, static_cast<uint8_t>(cnt))
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderFinish(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle, jstring joutputPath) {
    auto* b = as_gdict_builder(builderHandle);
    if (!b || !joutputPath) return JNI_FALSE;
    std::string path = jstr_to_std(env, joutputPath);
    return b->finish_to_file(path.c_str()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDictBuilderDestroy(
    JNIEnv* /*env*/, jclass /*cls*/, jlong builderHandle) {
    delete as_gdict_builder(builderHandle);
}

// =================================================================================================
// 4c. Unified `GDK2` Streaming Builder (Yomitan Binary AST + JMdict Dual-Stream + JP-Lex)
// =================================================================================================

// kind: 0 = JMDICT_BUNDLED, 1 = YOMITAN_AST
JNIEXPORT jlong JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderCreate(
    JNIEnv* env, jclass /*cls*/,
    jint kind, jstring jtitle, jstring jrevision,
    jboolean monolingual, jint zstdLevel, jboolean compressedKeys) {
    auto* b = new gaku::gdict::GDict2Builder(
        kind == 1 ? gaku::gdict::Gdk2DictKind::YOMITAN_AST : gaku::gdict::Gdk2DictKind::JMDICT_BUNDLED,
        jstr_to_std(env, jtitle),
        jstr_to_std(env, jrevision),
        monolingual == JNI_TRUE,
        static_cast<int32_t>(zstdLevel),
        compressedKeys == JNI_TRUE,
        true /*use_jp_lex*/);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(b));
}

JNIEXPORT jint JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderAddYomitanEntry(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jstring jheadword, jstring jreading,
    jstring jdefTags, jstring jrules,
    jint score, jint sequence, jstring jtermTags,
    jstring jdefinitionsJson) {
    auto* b = as_gdict2_builder(builderHandle);
    if (!b) return -1;
    return b->add_yomitan_entry(
        jstr_to_std(env, jheadword),
        jstr_to_std(env, jreading),
        jstr_to_std(env, jdefTags),
        jstr_to_std(env, jrules),
        static_cast<int32_t>(score),
        static_cast<uint32_t>(sequence > 0 ? sequence : 0),
        jstr_to_std(env, jtermTags),
        jstr_to_std(env, jdefinitionsJson));
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderAddTermMeta(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jstring jterm, jstring jmode, jstring jdataJson) {
    auto* b = as_gdict2_builder(builderHandle);
    if (!b) return JNI_FALSE;
    return b->add_term_meta(
        jstr_to_std(env, jterm),
        jstr_to_std(env, jmode),
        jstr_to_std(env, jdataJson)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderAddKanji(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle,
    jint codepoint, jbyteArray jpayload) {
    auto* b = as_gdict2_builder(builderHandle);
    if (!b || !jpayload || codepoint < 0) return JNI_FALSE;
    const jsize plen = env->GetArrayLength(jpayload);
    jbyte* pbytes = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(jpayload, nullptr));
    if (!pbytes && plen > 0) return JNI_FALSE;
    const bool ok = b->add_kanji(
        static_cast<uint32_t>(codepoint),
        reinterpret_cast<const uint8_t*>(pbytes),
        static_cast<size_t>(plen));
    if (pbytes) env->ReleasePrimitiveArrayCritical(jpayload, pbytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderFinish(
    JNIEnv* env, jclass /*cls*/, jlong builderHandle, jstring joutputPath) {
    auto* b = as_gdict2_builder(builderHandle);
    if (!b || !joutputPath) return JNI_FALSE;
    std::string path = jstr_to_std(env, joutputPath);
    return b->finish_to_file(path.c_str()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeGDict2BuilderDestroy(
    JNIEnv* /*env*/, jclass /*cls*/, jlong builderHandle) {
    delete as_gdict2_builder(builderHandle);
}

JNIEXPORT jbyteArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeJpLexEncode(
    JNIEnv* env, jclass /*cls*/, jstring jtext) {
    if (!jtext) return env->NewByteArray(0);
    std::string utf8 = jstr_to_std(env, jtext);
    std::vector<uint8_t> enc = gaku::gdict::jp_lex_encode_vec(utf8.data(), utf8.size());
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(enc.size()));
    if (arr && !enc.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(enc.size()),
                                reinterpret_cast<const jbyte*>(enc.data()));
    }
    return arr;
}

JNIEXPORT jstring JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeJpLexDecode(
    JNIEnv* env, jclass /*cls*/, jbyteArray jjplex) {
    if (!jjplex) return env->NewStringUTF("");
    const jsize n = env->GetArrayLength(jjplex);
    std::vector<uint8_t> buf(static_cast<size_t>(n));
    if (n > 0) env->GetByteArrayRegion(jjplex, 0, n, reinterpret_cast<jbyte*>(buf.data()));
    std::string dec = gaku::gdict::jp_lex_decode_str(buf.data(), buf.size());
    return env->NewStringUTF(dec.c_str());
}

// =================================================================================================
// 5. Generic Zstd Decompression (vendored zstd.c, used by KVG2 KanjiVG & compressed assets)
// =================================================================================================

JNIEXPORT jbyteArray JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeZstdDecompress(
    JNIEnv* env, jclass /*cls*/,
    jbyteArray jsrc, jbyteArray jdict, jint maxOutLen) {
    if (!jsrc) return nullptr;
    const jsize srcLen = env->GetArrayLength(jsrc);
    if (srcLen <= 0) return nullptr;

    std::vector<uint8_t> src(static_cast<size_t>(srcLen));
    env->GetByteArrayRegion(jsrc, 0, srcLen, reinterpret_cast<jbyte*>(src.data()));

    std::vector<uint8_t> dict;
    if (jdict) {
        const jsize dictLen = env->GetArrayLength(jdict);
        if (dictLen > 0) {
            dict.resize(static_cast<size_t>(dictLen));
            env->GetByteArrayRegion(jdict, 0, dictLen, reinterpret_cast<jbyte*>(dict.data()));
        }
    }

    constexpr size_t kMaxSafeOut = 64ULL * 1024ULL * 1024ULL;
    const unsigned long long frameSize = ZSTD_getFrameContentSize(src.data(), src.size());
    size_t outCap = 0;
    if (maxOutLen > 0) {
        outCap = static_cast<size_t>(maxOutLen);
        if (frameSize != ZSTD_CONTENTSIZE_UNKNOWN && frameSize != ZSTD_CONTENTSIZE_ERROR) {
            if (frameSize > static_cast<unsigned long long>(outCap)) return nullptr;
            outCap = static_cast<size_t>(frameSize);
        }
    } else if (frameSize != ZSTD_CONTENTSIZE_UNKNOWN && frameSize != ZSTD_CONTENTSIZE_ERROR) {
        outCap = static_cast<size_t>(frameSize);
    } else {
        return nullptr;
    }

    if (outCap == 0) {
        return env->NewByteArray(0);
    }
    if (outCap > kMaxSafeOut) return nullptr;

    std::vector<uint8_t> out(outCap);
    ZSTD_DCtx* dctx = ZSTD_createDCtx();
    if (!dctx) return nullptr;

    const size_t decoded = !dict.empty()
        ? ZSTD_decompress_usingDict(
            dctx, out.data(), out.size(), src.data(), src.size(), dict.data(), dict.size())
        : ZSTD_decompressDCtx(
            dctx, out.data(), out.size(), src.data(), src.size());
    ZSTD_freeDCtx(dctx);

    if (ZSTD_isError(decoded)) return nullptr;

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(decoded));
    if (arr && decoded > 0) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(decoded),
                                reinterpret_cast<const jbyte*>(out.data()));
    }
    return arr;
}

// =================================================================================================
// 6. Huawei Kirin & ARM64 Hardware Capability Probe
// =================================================================================================

JNIEXPORT jstring JNICALL
Java_io_gaku_nativebridge_GakuNative_nativeProbeHardware(
    JNIEnv* env, jclass /*cls*/) {
    const gaku::HardwareCapabilities caps = gaku::probe_hardware_capabilities();
    const std::string json = gaku::hardware_capabilities_to_json(caps);
    return env->NewStringUTF(json.c_str());
}

}  // extern "C"
