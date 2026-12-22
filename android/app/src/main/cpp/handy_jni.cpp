// JNI bridge between app.handy.engine.Native and transcribe.cpp.
//
// Strings cross as UTF-8 byte arrays: JNI's own "modified UTF-8" mangles characters outside the
// BMP. Transcripts are never logged.

#include <android/log.h>
#include <jni.h>

#include <sched.h>
#include <unistd.h>

#include <atomic>
#include <memory>
#include <string>
#include <vector>

#include "transcribe.h"
#include "transcribe/langid.h"
#include "transcribe/vad.h"

namespace {

constexpr const char * TAG = "HandyEngine";

struct Asr {
    transcribe_model *   model   = nullptr;
    transcribe_session * session = nullptr;
    std::atomic<bool>    abort{ false };

    ~Asr() {
        transcribe_session_free(session);
        transcribe_model_free(model);
    }
};

struct Vad {
    transcribe_model *       model   = nullptr;
    transcribe_vad_session * session = nullptr;

    ~Vad() {
        transcribe_vad_session_free(session);
        transcribe_model_free(model);
    }
};

struct LangId {
    transcribe_model *          model   = nullptr;
    transcribe_langid_session * session = nullptr;
    int                         min_ms  = 0;

    ~LangId() {
        transcribe_langid_session_free(session);
        transcribe_model_free(model);
    }
};

void throw_status(JNIEnv * env, int status) {
    jclass    cls  = env->FindClass("app/handy/engine/EngineException");
    jmethodID ctor = env->GetMethodID(cls, "<init>", "(ILjava/lang/String;)V");
    jstring   msg  = env->NewStringUTF(transcribe_status_string(status));
    env->Throw(static_cast<jthrowable>(env->NewObject(cls, ctor, status, msg)));
}

std::string to_string(JNIEnv * env, jbyteArray bytes) {
    if (bytes == nullptr) {
        return {};
    }
    std::string out(static_cast<size_t>(env->GetArrayLength(bytes)), '\0');
    env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<jbyte *>(out.data()));
    return out;
}

std::vector<std::string> to_strings(JNIEnv * env, jobjectArray array) {
    std::vector<std::string> out;
    const jsize              n = array == nullptr ? 0 : env->GetArrayLength(array);
    for (jsize i = 0; i < n; ++i) {
        auto item = static_cast<jbyteArray>(env->GetObjectArrayElement(array, i));
        out.push_back(to_string(env, item));
        env->DeleteLocalRef(item);
    }
    return out;
}

std::vector<const char *> pointers(const std::vector<std::string> & strings) {
    std::vector<const char *> out;
    for (const auto & s : strings) {
        out.push_back(s.c_str());
    }
    return out;
}

jbyteArray to_bytes(JNIEnv * env, const char * text) {
    const std::string s     = text == nullptr ? "" : text;
    jbyteArray        bytes = env->NewByteArray(static_cast<jsize>(s.size()));
    if (bytes != nullptr) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return bytes;
}

jobjectArray to_bytes_array(JNIEnv * env, const std::vector<std::string> & items) {
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(items.size()), env->FindClass("[B"), nullptr);
    for (size_t i = 0; out != nullptr && i < items.size(); ++i) {
        jbyteArray item = to_bytes(env, items[i].c_str());
        env->SetObjectArrayElement(out, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
    }
    return out;
}

/** 16-bit samples [from, to) as the float PCM the engine wants. */
std::vector<float> to_pcm(JNIEnv * env, jshortArray samples, jint from, jint to) {
    std::vector<jshort> raw(static_cast<size_t>(to - from));
    env->GetShortArrayRegion(samples, from, to - from, raw.data());
    std::vector<float> pcm(raw.size());
    for (size_t i = 0; i < raw.size(); ++i) {
        pcm[i] = static_cast<float>(raw[i]) / 32768.0f;
    }
    return pcm;
}

transcribe_status load(const std::string & path, bool metadata_only, bool gpu, transcribe_model ** out) {
    transcribe_model_load_params params;
    transcribe_model_load_params_init(&params);
    params.backend       = gpu ? TRANSCRIBE_BACKEND_VULKAN : TRANSCRIBE_BACKEND_CPU;
    params.metadata_only = metadata_only;
    return transcribe_model_load_file(path.c_str(), &params, out);
}

/** role bits, architecture, translate flag, vocabulary flag, then the languages. */
jobjectArray describe(JNIEnv * env, const transcribe_model * model) {
    transcribe_capabilities caps;
    transcribe_capabilities_init(&caps);
    std::vector<std::string> out = { std::to_string(transcribe_model_roles(model)), transcribe_model_arch_string(model),
                                     "0", "0", "0" };
    if (transcribe_model_get_capabilities(model, &caps) == TRANSCRIBE_OK) {
        out[2] = caps.supports_translate ? "1" : "0";
        out[4] = caps.supports_language_detect ? "1" : "0";
        for (int i = 0; i < caps.n_languages; ++i) {
            out.emplace_back(caps.languages[i]);
        }
    }
    out[3] = transcribe_model_supports(model, TRANSCRIBE_FEATURE_VOCABULARY) ? "1" : "0";
    return to_bytes_array(env, out);
}

}  // namespace

#define HANDY_JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_app_handy_engine_Native_##name

HANDY_JNI(jint, init)(JNIEnv * env, jobject, jbyteArray lib_dir, jboolean allow_gpu) {
    transcribe_log_set(
        [](transcribe_log_level level, const char * msg, void *) {
            if (level == TRANSCRIBE_LOG_LEVEL_ERROR || level == TRANSCRIBE_LOG_LEVEL_WARN) {
                __android_log_write(level == TRANSCRIBE_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, TAG,
                                    msg);
            }
        },
        nullptr);
    // Without the GPU its driver is never even opened, which is what a phone with a broken one needs.
    const auto                     dir = to_string(env, lib_dir);
    transcribe_backend_init_params params;
    transcribe_backend_init_params_init(&params);
    params.artifact_dir     = dir.c_str();
    params.allowed_backends = TRANSCRIBE_BACKEND_MASK_CPU | (allow_gpu ? TRANSCRIBE_BACKEND_MASK_VULKAN : 0);
    return transcribe_init_backends_ex(&params);
}

HANDY_JNI(jboolean, hasGpu)(JNIEnv *, jobject) {
    return transcribe_backend_available(TRANSCRIBE_BACKEND_VULKAN);
}

HANDY_JNI(jobjectArray, probe)(JNIEnv * env, jobject, jbyteArray path) {
    transcribe_model * model  = nullptr;
    const auto         status = load(to_string(env, path), true, false, &model);
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return nullptr;
    }
    jobjectArray out = describe(env, model);
    transcribe_model_free(model);
    return out;
}

// The cores Android lets this app use right now, as bits. Asks about the main thread, which is never pinned.
HANDY_JNI(jlong, allowedCores)(JNIEnv *, jobject) {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(getpid(), sizeof(set), &set) != 0) return 0;
    jlong mask = 0;
    for (int cpu = 0; cpu < 63; ++cpu) {
        if (CPU_ISSET(cpu, &set)) mask |= jlong(1) << cpu;
    }
    return mask;
}

// Keeps the calling thread, and the threads it starts from now on, on these cores.
HANDY_JNI(jboolean, useCores)(JNIEnv *, jobject, jlong mask) {
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int cpu = 0; cpu < 63; ++cpu) {
        if (mask & (jlong(1) << cpu)) CPU_SET(cpu, &set);
    }
    return sched_setaffinity(0, sizeof(set), &set) == 0;
}

HANDY_JNI(jlong, asrLoad)(JNIEnv * env, jobject, jbyteArray path, jint threads, jboolean gpu) {
    auto asr    = std::make_unique<Asr>();
    auto status = load(to_string(env, path), false, gpu, &asr->model);
    if (status == TRANSCRIBE_OK) {
        transcribe_session_params params;
        transcribe_session_params_init(&params);
        params.n_threads = threads;
        status           = transcribe_session_init(asr->model, &params, &asr->session);
    }
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return 0;
    }
    transcribe_set_abort_callback(
        asr->session, [](void * p) { return static_cast<Asr *>(p)->abort.load(std::memory_order_relaxed); }, asr.get());
    return reinterpret_cast<jlong>(asr.release());
}

HANDY_JNI(jobjectArray, asrInfo)(JNIEnv * env, jobject, jlong handle) {
    return describe(env, reinterpret_cast<Asr *>(handle)->model);
}

/** Returns { text, detected language or "" }. */
HANDY_JNI(jobjectArray, asrRun)
(JNIEnv * env, jobject, jlong handle, jshortArray samples, jint from, jint to, jbyteArray language, jboolean translate,
 jobjectArray vocabulary) {
    auto *     asr = reinterpret_cast<Asr *>(handle);
    const auto pcm = to_pcm(env, samples, from, to);

    const std::string lang      = to_string(env, language);
    const auto        words     = to_strings(env, vocabulary);
    const auto        word_ptrs = pointers(words);

    transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.task         = translate ? TRANSCRIBE_TASK_TRANSLATE : TRANSCRIBE_TASK_TRANSCRIBE;
    params.timestamps   = TRANSCRIBE_TIMESTAMPS_NONE;
    params.language     = lang.empty() ? nullptr : lang.c_str();
    params.vocabulary   = word_ptrs.empty() ? nullptr : word_ptrs.data();
    params.n_vocabulary = static_cast<int32_t>(word_ptrs.size());
    if (translate) {
        params.target_language = "en";
    }

    const auto status = transcribe_run(asr->session, pcm.data(), static_cast<int>(pcm.size()), &params);
    // Too short to hold a word, or cut off at the model's limit: use what there is.
    if (status == TRANSCRIBE_ERR_INPUT_TOO_SHORT) {
        return to_bytes_array(env, { "", "" });
    }
    if (status != TRANSCRIBE_OK && status != TRANSCRIBE_ERR_OUTPUT_TRUNCATED &&
        status != TRANSCRIBE_ERR_OUTPUT_REPETITION) {
        throw_status(env, status);
        return nullptr;
    }
    const char * text     = transcribe_full_text(asr->session);
    const char * detected = transcribe_detected_language(asr->session);
    return to_bytes_array(env, { text == nullptr ? "" : text, detected == nullptr ? "" : detected });
}

HANDY_JNI(void, asrSetAbort)(JNIEnv *, jobject, jlong handle, jboolean abort) {
    reinterpret_cast<Asr *>(handle)->abort.store(abort, std::memory_order_relaxed);
}

HANDY_JNI(void, asrFree)(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Asr *>(handle);
}

HANDY_JNI(jlong, vadLoad)(JNIEnv * env, jobject, jbyteArray path, jint threads) {
    auto vad    = std::make_unique<Vad>();
    auto status = load(to_string(env, path), false, false, &vad->model);
    if (status == TRANSCRIBE_OK) {
        transcribe_vad_session_params params;
        transcribe_vad_session_params_init(&params);
        params.n_threads = threads;
        status           = transcribe_vad_session_init(vad->model, &params, &vad->session);
    }
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return 0;
    }
    return reinterpret_cast<jlong>(vad.release());
}

/** Speech as { start, end, start, end, ... } sample positions relative to `from`. */
HANDY_JNI(jintArray, vadRun)
(JNIEnv * env, jobject, jlong handle, jshortArray samples, jint from, jint to, jfloat threshold, jint min_silence_ms,
 jint pad_ms, jint max_speech_ms) {
    auto *     vad = reinterpret_cast<Vad *>(handle);
    const auto pcm = to_pcm(env, samples, from, to);

    transcribe_vad_params params;
    transcribe_vad_params_init(&params);
    params.threshold      = threshold;
    params.min_silence_ms = min_silence_ms;
    params.speech_pad_ms  = pad_ms;
    params.max_speech_ms  = max_speech_ms;

    auto                  status = transcribe_vad_run(vad->session, pcm.data(), static_cast<int>(pcm.size()), &params);
    transcribe_vad_result result;
    transcribe_vad_result_init(&result);
    if (status == TRANSCRIBE_OK) {
        status = transcribe_vad_get_result(vad->session, &result);
    }
    std::vector<jint> out;
    for (int i = 0; status == TRANSCRIBE_OK && i < result.n_segments; ++i) {
        transcribe_vad_segment segment;
        transcribe_vad_segment_init(&segment);
        status = transcribe_vad_get_segment(vad->session, i, &segment);
        out.push_back(static_cast<jint>(segment.start_sample));
        out.push_back(static_cast<jint>(segment.end_sample));
    }
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return nullptr;
    }
    jintArray array = env->NewIntArray(static_cast<jsize>(out.size()));
    if (array != nullptr) {
        env->SetIntArrayRegion(array, 0, static_cast<jsize>(out.size()), out.data());
    }
    return array;
}

HANDY_JNI(void, vadFree)(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Vad *>(handle);
}

HANDY_JNI(jlong, langIdLoad)(JNIEnv * env, jobject, jbyteArray path, jint threads, jboolean gpu) {
    auto id     = std::make_unique<LangId>();
    auto status = load(to_string(env, path), false, gpu, &id->model);
    if (status == TRANSCRIBE_OK) {
        transcribe_langid_info info;
        transcribe_langid_info_init(&info);
        status     = transcribe_langid_get_info(id->model, &info);
        id->min_ms = info.min_audio_ms;
    }
    if (status == TRANSCRIBE_OK) {
        transcribe_langid_session_params params;
        transcribe_langid_session_params_init(&params);
        params.n_threads = threads;
        status           = transcribe_langid_session_init(id->model, &params, &id->session);
    }
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return 0;
    }
    return reinterpret_cast<jlong>(id.release());
}

/** The likeliest of the allowed languages, or "" when the clip is too short or none is known. */
HANDY_JNI(jbyteArray, langIdRun)
(JNIEnv * env, jobject, jlong handle, jshortArray samples, jint from, jint to, jobjectArray allowed) {
    auto * id = reinterpret_cast<LangId *>(handle);
    if (to - from < id->min_ms * 16) {
        return to_bytes(env, "");
    }
    std::vector<std::string> known;
    for (auto & code : to_strings(env, allowed)) {
        if (transcribe_langid_label_index(id->model, code.c_str()) >= 0) {
            known.push_back(std::move(code));
        }
    }
    if (known.empty()) {
        return to_bytes(env, "");
    }
    const auto ptrs = pointers(known);
    const auto pcm  = to_pcm(env, samples, from, to);

    transcribe_langid_params params;
    transcribe_langid_params_init(&params);
    params.allowed   = ptrs.data();
    params.n_allowed = static_cast<int32_t>(ptrs.size());

    auto status = transcribe_langid_run(id->session, pcm.data(), static_cast<int>(pcm.size()), &params);
    transcribe_langid_candidate best;
    transcribe_langid_candidate_init(&best);
    if (status == TRANSCRIBE_OK) {
        status = transcribe_langid_get_candidate(id->session, 0, &best);
    }
    if (status != TRANSCRIBE_OK) {
        throw_status(env, status);
        return nullptr;
    }
    // Return the caller's spelling: the detector may know the language under another code.
    for (const auto & code : known) {
        if (transcribe_langid_label_index(id->model, code.c_str()) == best.index) {
            return to_bytes(env, code.c_str());
        }
    }
    return to_bytes(env, best.code);
}

HANDY_JNI(void, langIdFree)(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<LangId *>(handle);
}
