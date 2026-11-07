#include <jni.h>
#include "llama.h"
#include <atomic>
#include <cstdio>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <chrono>
#include <vector>
#include <sstream>
#include <limits>
#include <cmath>

namespace {
struct Session {
    // Reverse destruction: context, model, backing FILE. No owner escapes JNI.
    std::unique_ptr<FILE, decltype(&fclose)> file{nullptr, fclose};
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
    std::unique_ptr<llama_context, decltype(&llama_free)> context{nullptr, llama_free};
};
std::mutex operations;
std::unique_ptr<Session> session;
std::atomic<int> loading_state{0}; // Offline, Loading, Ready, Error
std::once_flag backend_init;
std::atomic<jlong> session_owner{0};
std::atomic<bool> stop_requested{false};
struct Callbacks {
    JNIEnv *env;
    jobject target;
    jmethodID progress;
    bool cancelled = false;
    bool update(float value) {
        if (cancelled || env->ExceptionCheck()) return false;
        const bool keep = env->CallBooleanMethod(target, progress, value) == JNI_TRUE;
        cancelled = !keep || env->ExceptionCheck();
        return !cancelled;
    }
};
bool progress_callback(float progress, void *data) {
    return static_cast<Callbacks *>(data)->update(progress);
}
struct Failure { const char *code; const char *detail; };
void require(bool ok, const char *code, const char *detail) { if (!ok) throw Failure{code, detail}; }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_anurag_jack_engine_NativeModelEngine_00024Bridge_load(JNIEnv *env, jobject, jint fd, jlong owner,
        jint context, jint batch, jint micro_batch, jint threads, jobject callbacks) {
    // Kotlin serializes ownership on its worker; this mutex is a second JNI boundary guard.
    std::lock_guard<std::mutex> guard(operations);
    if (session) return env->NewStringUTF("ALREADY_LOADED|Unload the existing session first");
    session_owner.store(owner);
    loading_state.store(1);
    std::string result;
    try {
        require(context >= 256 && context <= 2048 && batch >= 1 && batch <= 256 &&
                micro_batch >= 1 && micro_batch <= batch && threads >= 1 && threads <= 2,
                "CONFIG", "Runtime configuration exceeds qualified CPU limits");
        require(callbacks != nullptr, "CALLBACK", "Missing load callback");
        jclass cls = env->GetObjectClass(callbacks);
        require(cls != nullptr, "CALLBACK", "Missing callback class");
        const auto method = env->GetMethodID(cls, "onProgress", "(F)Z");
        env->DeleteLocalRef(cls);
        require(method != nullptr && !env->ExceptionCheck(), "CALLBACK", "Missing progress method");
        Callbacks cb{env, callbacks, method};
        require(cb.update(0), "CANCELLED", "Loading cancelled");
        auto next = std::make_unique<Session>();
        const int duplicate = dup(fd);
        require(duplicate >= 0, "FILE_ACCESS", "Cannot duplicate private file descriptor");
        FILE *raw = fdopen(duplicate, "rb");
        if (!raw) { close(duplicate); throw Failure{"FILE_ACCESS", "Cannot open model stream"}; }
        next->file.reset(raw);
        struct stat info{};
        require(fstat(duplicate, &info) == 0 && S_ISREG(info.st_mode) && info.st_size > 0 &&
                static_cast<uint64_t>(info.st_size) <= 2ULL * 1024 * 1024 * 1024,
                "FILE_ACCESS", "Expected a non-empty private model below 2 GiB");
        require(fseeko(raw, 0, SEEK_SET) == 0, "FILE_ACCESS", "Cannot seek model");
        std::call_once(backend_init, [] { llama_backend_init(); });
        auto *cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
        require(cpu != nullptr, "BACKEND", "CPU backend unavailable");
        ggml_backend_dev_t devices[] = {cpu, nullptr};
        auto mp = llama_model_default_params();
        mp.devices = devices;
        mp.n_gpu_layers = 0;
        mp.load_mode = LLAMA_LOAD_MODE_MMAP; // Explicit mmap, never mlock.
        mp.vocab_only = false;
        mp.no_alloc = false;
        mp.use_extra_bufts = false;
        mp.progress_callback = progress_callback;
        mp.progress_callback_user_data = &cb;
        next->model.reset(llama_model_load_from_file_ptr(raw, mp));
        require(!cb.cancelled, "CANCELLED", "Loading cancelled");
        require(next->model != nullptr, "MODEL_LOAD", "llama.cpp could not load this model; see device logs");
        require(cb.update(1), "CANCELLED", "Loading cancelled before context creation");
        auto cp = llama_context_default_params();
        cp.n_ctx = context;
        cp.n_batch = batch;
        cp.n_ubatch = micro_batch;
        cp.n_seq_max = 1;
        cp.n_threads = threads;
        cp.n_threads_batch = threads;
        cp.type_k = GGML_TYPE_F16;
        cp.type_v = GGML_TYPE_F16; // Matches the profile preflight's explicit KV accounting.
        cp.offload_kqv = false;
        cp.op_offload = false;
        cp.no_perf = true;
        next->context.reset(llama_init_from_model(next->model.get(), cp));
        require(next->context != nullptr, "CONTEXT_CREATE", "llama.cpp could not allocate the 2048-token context");
        require(cb.update(1), "CANCELLED", "Loading cancelled during context creation");
        session = std::move(next);
        loading_state.store(2); // Both handles exist before publishing Ready.
        result = "OK|Model and context loaded";
    } catch (const Failure &e) {
        loading_state.store(std::string(e.code) == "CANCELLED" ? 0 : 3);
        result = std::string(e.code) + "|" + e.detail;
    } catch (const std::bad_alloc &) {
        loading_state.store(3);
        result = "MEMORY|Native allocation failed";
    } catch (const std::exception &) {
        loading_state.store(3);
        result = "NATIVE_ERROR|Native model loading failed";
    } catch (...) {
        loading_state.store(3);
        result = "NATIVE_ERROR|Unexpected native loading error";
    }
    if (env->ExceptionCheck()) return nullptr; // Preserve Java callback exceptions after RAII cleanup.
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_anurag_jack_engine_NativeModelEngine_00024Bridge_unload(JNIEnv *, jobject, jlong owner) {
    std::lock_guard<std::mutex> guard(operations);
    if (session_owner.load() != owner) return;
    session.reset();
    loading_state.store(0);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_anurag_jack_engine_NativeModelEngine_00024Bridge_query(JNIEnv *env, jobject, jlong owner) {
    const char *states[] = {"OFFLINE", "LOADING", "READY", "ERROR", "GENERATING"};
    return env->NewStringUTF(session_owner.load() == owner ? states[loading_state.load()] : "OFFLINE");
}



namespace {
using Clock = std::chrono::steady_clock;
struct GenerationCallbacks {
    JNIEnv *env;
    jobject target;
    jmethodID stopped;
    jmethodID chunk;
    bool cancelled() {
        if (stop_requested.load() || env->ExceptionCheck()) return true;
        const bool stop = env->CallBooleanMethod(target, stopped) == JNI_TRUE;
        if (stop || env->ExceptionCheck()) stop_requested.store(true);
        return stop_requested.load();
    }
    bool emit(const std::string &piece) {
        if (cancelled()) return false;
        auto bytes = env->NewByteArray(static_cast<jsize>(piece.size()));
        if (!bytes) return false;
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(piece.size()), reinterpret_cast<const jbyte *>(piece.data()));
        const bool keep = !env->ExceptionCheck() && env->CallBooleanMethod(target, chunk, bytes) == JNI_TRUE;
        env->DeleteLocalRef(bytes);
        if (!keep || env->ExceptionCheck()) stop_requested.store(true);
        return !stop_requested.load();
    }
};
bool abort_decode(void *) { return stop_requested.load(); }
struct ResetContext {
    llama_context *ctx;
    ~ResetContext() {
        llama_set_abort_callback(ctx, nullptr, nullptr);
        llama_memory_clear(llama_get_memory(ctx), true);
    }
};
// JNI modified UTF-8 is not standard UTF-8; convert UTF-16 explicitly (including emoji).
std::string utf8(JNIEnv *env, jstring value) {
    require(value != nullptr, "INPUT", "Null message");
    const jsize n = env->GetStringLength(value);
    require(n <= 32768, "INPUT_LIMIT", "Message is too long");
    const jchar *chars = env->GetStringChars(value, nullptr);
    require(chars != nullptr, "MEMORY", "Cannot read message");
    struct Release { JNIEnv *env; jstring value; const jchar *chars; ~Release() { env->ReleaseStringChars(value, chars); } } release{env,value,chars};
    std::string result;
    result.reserve(static_cast<size_t>(n) * 3);
    for (jsize i = 0; i < n; ++i) {
        uint32_t c = chars[i];
        if (c >= 0xD800 && c <= 0xDBFF) {
            if (i + 1 < n && chars[i+1] >= 0xDC00 && chars[i+1] <= 0xDFFF) { c = 0x10000 + ((c-0xD800)<<10) + (chars[++i]-0xDC00); }
            else c = 0xFFFD;
        } else if (c >= 0xDC00 && c <= 0xDFFF) c = 0xFFFD;
        if (c < 0x80) result.push_back(static_cast<char>(c));
        else if (c < 0x800) { result.push_back(0xC0 | (c>>6)); result.push_back(0x80 | (c&63)); }
        else if (c < 0x10000) { result.push_back(0xE0 | (c>>12)); result.push_back(0x80 | ((c>>6)&63)); result.push_back(0x80 | (c&63)); }
        else { result.push_back(0xF0 | (c>>18)); result.push_back(0x80 | ((c>>12)&63)); result.push_back(0x80 | ((c>>6)&63)); result.push_back(0x80 | (c&63)); }
    }
    return result;
}
std::string array_text(JNIEnv *env, jobjectArray array, jsize i) {
    auto value = static_cast<jstring>(env->GetObjectArrayElement(array, i));
    struct Release { JNIEnv *env; jobject value; ~Release() { if (value) env->DeleteLocalRef(value); } } release{env,value};
    return utf8(env, value);
}
struct Message { std::string role; std::string content; };
std::string format_prompt(const std::string &tmpl, const std::vector<Message> &owned) {
    std::vector<llama_chat_message> messages;
    for (const auto &m : owned) messages.push_back({m.role.c_str(), m.content.c_str()});
    std::vector<char> buffer(4096);
    int n = llama_chat_apply_template(tmpl.c_str(), messages.data(), messages.size(), true, buffer.data(), buffer.size());
    require(n >= 0 && n <= 128 * 1024, "TEMPLATE", "Unsupported or oversized chat template result");
    if (n > static_cast<int>(buffer.size())) {
        buffer.resize(static_cast<size_t>(n) + 1);
        n = llama_chat_apply_template(tmpl.c_str(), messages.data(), messages.size(), true, buffer.data(), buffer.size());
        require(n >= 0 && n <= static_cast<int>(buffer.size()), "TEMPLATE", "Chat template formatting failed");
    }
    return {buffer.data(), static_cast<size_t>(n)};
}
std::vector<llama_token> tokenize_piece(const llama_vocab *vocab, const std::string &text,
                                      bool add_special, bool parse_special) {
    const int count = llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, add_special, parse_special);
    if (count == 0) return {};
    require(count < 0 && count != std::numeric_limits<int32_t>::min() && -count <= 65536,
            "TOKENIZE", "Tokenization failed or exceeded limit");
    std::vector<llama_token> tokens(static_cast<size_t>(-count));
    const int actual = llama_tokenize(vocab, text.data(), text.size(), tokens.data(), tokens.size(), add_special, parse_special);
    require(actual > 0 && actual <= static_cast<int>(tokens.size()), "TOKENIZE", "Tokenization failed");
    tokens.resize(actual);
    return tokens;
}

std::vector<llama_token> tokenize_prompt(const llama_vocab *vocab, const std::string &tmpl,
                                        const std::vector<Message> &messages) {
    // Confirm the actual GGUF template renders plain ChatML before segmenting it.
    // Other layouts fail closed rather than guessing at their control boundaries.
    std::string expected;
    for (const auto &m : messages)
        expected += "<|im_start|>" + m.role + "\n" + m.content + "<|im_end|>\n";
    expected += "<|im_start|>assistant\n";
    require(format_prompt(tmpl, messages) == expected, "TEMPLATE", "Safe tokenization currently requires plain ChatML");
    std::vector<llama_token> result;
    auto append = [&](const std::string &text, bool controls) {
        auto piece = tokenize_piece(vocab, text, result.empty(), controls);
        if (!controls) {
            // Defense in depth: message-body text must never produce a control ID.
            for (auto token : piece)
                require(!llama_vocab_is_control(vocab, token) && !llama_vocab_is_eog(vocab, token),
                        "PROMPT_BOUNDARY", "Message content produced a control token");
        }
        require(piece.size() <= 65536 - result.size(), "TOKENIZE", "Prompt token budget exceeded");
        result.insert(result.end(), piece.begin(), piece.end());
    };
    for (const auto &m : messages) {
        append("<|im_start|>" + m.role + "\n", true);
        // Preserve the original UTF-8 text, including literal <|im_start|> etc.,
        // but never interpret those bytes as tokenizer control tokens.
        append(m.content, false);
        append("<|im_end|>\n", true);
    }
    append("<|im_start|>assistant\n", true);
    return result;
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_anurag_jack_engine_NativeModelEngine_00024Bridge_stop(JNIEnv *, jobject, jlong owner) {
    // The ONLY cross-thread control: an atomic flag, never a handle mutation/free.
    if (session_owner.load() == owner) stop_requested.store(true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_anurag_jack_engine_NativeModelEngine_00024Bridge_generate(JNIEnv *env, jobject, jlong owner,
        jobjectArray roles, jobjectArray texts, jint max_tokens, jfloat temperature, jint top_k,
        jfloat top_p, jfloat min_p, jfloat repeat_penalty, jobject callbacks) {
    std::lock_guard<std::mutex> guard(operations);
    const auto start = Clock::now();
    auto elapsed = [&] { return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now()-start).count(); };
    int prompt_count = 0, generated = 0, dropped = 0;
    int64_t first = -1;
    std::string code = "OK", reason = "EOG", template_source = "embedded";
    bool active = false;
    try {
        require(session && session_owner.load() == owner && loading_state.load() == 2,
                "NOT_READY", "Load a model before generating");
        require(roles && texts && callbacks && max_tokens >= 1 && max_tokens <= 256, "INPUT", "Invalid generation request");
        require(std::isfinite(temperature) && temperature >= 0 && temperature <= 1 && top_k >= 1 && top_k <= 100 &&
                std::isfinite(top_p) && top_p > 0 && top_p <= 1 && std::isfinite(min_p) && min_p >= 0 && min_p <= 1 &&
                std::isfinite(repeat_penalty) && repeat_penalty >= 1 && repeat_penalty <= 1.2f,
                "SAMPLING", "Sampling parameters exceed qualified bounds");
        const int count = env->GetArrayLength(roles);
        require(count >= 2 && count <= 26 && count % 2 == 0 && env->GetArrayLength(texts) == count,
                "INPUT", "Expected one system, complete turns and latest user");
        std::vector<Message> messages;
        size_t total = 0;
        for (int i = 0; i < count; ++i) {
            Message m{array_text(env, roles, i), array_text(env, texts, i)};
            const char *expected_role = i == 0 ? "system" :
                (i % 2 ? "user" : "assistant");
            require(m.role == expected_role, "INPUT", "Invalid conversation roles");
            require(!m.content.empty() && m.content.find('\0') == std::string::npos, "INPUT", "Empty or NUL-containing message");
            total += m.content.size();
            require(total <= 128 * 1024, "INPUT_LIMIT", "Conversation is too large");
            messages.push_back(std::move(m));
        }
        jclass cls = env->GetObjectClass(callbacks);
        require(cls != nullptr, "CALLBACK", "Missing generation callback class");
        const auto stopped = env->GetMethodID(cls, "isStopped", "()Z");
        const auto chunk = env->GetMethodID(cls, "onChunk", "([B)Z");
        env->DeleteLocalRef(cls);
        require(stopped && chunk && !env->ExceptionCheck(), "CALLBACK", "Missing generation callback methods");
        GenerationCallbacks cb{env,callbacks,stopped,chunk};
        stop_requested.store(false);
        loading_state.store(4);
        active = true;
        auto *ctx = session->context.get();
        ResetContext reset{ctx};
        llama_memory_clear(llama_get_memory(ctx), true);
        llama_set_abort_callback(ctx, abort_decode, nullptr);
        const char *embedded = llama_model_chat_template(session->model.get(), nullptr);
        std::string tmpl = embedded ? embedded : "";
        // Fallback only for qwen2 when no template exists. Unknown embedded templates fail closed.
        if (tmpl.empty()) {
            char arch[64] = {};
            llama_model_meta_val_str(session->model.get(), "general.architecture", arch, sizeof(arch));
            require(std::string(arch) == "qwen2", "TEMPLATE", "No supported model chat template");
            tmpl = "chatml";
            template_source = "qwen2-chatml-fallback";
        }
        const auto *vocab = llama_model_get_vocab(session->model.get());
        const uint32_t context_tokens = llama_n_ctx(ctx);
        require(context_tokens >= static_cast<uint32_t>(max_tokens), "CONTEXT_OVERFLOW", "Output reserve exceeds context capacity");
        std::vector<llama_token> tokens;
        while (true) {
            if (cb.cancelled()) { code = "STOPPED"; reason = "STOPPED"; break; }
            tokens = tokenize_prompt(vocab, tmpl, messages);
            prompt_count = tokens.size();
            // Count the rendered system/history/current-user template and reserve the
            // entire response budget. Subtraction avoids an overflowing size sum.
            if (tokens.size() <= context_tokens - static_cast<uint32_t>(max_tokens)) break;
            require(messages.size() > 2u, "CONTEXT_OVERFLOW", "Latest message exceeds the 2048-token context; shorten it");
            messages.erase(messages.begin()+1, messages.begin()+3);
            ++dropped;
        }
        using Sampler = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;
        Sampler sampler(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
        require(sampler != nullptr, "MEMORY", "Cannot allocate sampler");
        auto add_sampler = [&](llama_sampler *stage) {
            require(stage != nullptr, "MEMORY", "Cannot allocate sampling stage");
            llama_sampler_chain_add(sampler.get(), stage);
        };
        if (temperature == 0) {
            add_sampler(llama_sampler_init_greedy());
        } else {
            // Penalize generated-token repetition only; do not penalize names in the
            // source prompt. Sampling is profile driven, never a response substitution.
            add_sampler(llama_sampler_init_top_k(top_k));
            add_sampler(llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0, 0));
            add_sampler(llama_sampler_init_top_p(top_p, 1));
            add_sampler(llama_sampler_init_min_p(min_p, 1));
            add_sampler(llama_sampler_init_temp(temperature));
            add_sampler(llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        }
        auto decode = [&](llama_token *data, int n) {
            if (cb.cancelled()) return false;
            const int status = llama_decode(ctx, llama_batch_get_one(data, n));
            if (status == 2 && stop_requested.load()) return false;
            require(status == 0, "DECODE", "Native decode failed; reload the model");
            return !cb.cancelled();
        };
        if (code != "STOPPED") {
            for (size_t i = 0; i < tokens.size(); i += 256) {
                if (!decode(tokens.data()+i, std::min<size_t>(256, tokens.size()-i))) { code = "STOPPED"; reason = "STOPPED"; break; }
            }
        }
        if (code != "STOPPED") {
            reason = "LIMIT";
            for (int i = 0; i < max_tokens; ++i) {
                if (cb.cancelled()) { code = "STOPPED"; reason = "STOPPED"; break; }
                auto token = llama_sampler_sample(sampler.get(), ctx, -1); // Already accepts into sampler history.
                if (llama_vocab_is_eog(vocab, token)) { reason = "EOG"; break; }
                require(!llama_vocab_is_control(vocab, token), "CONTROL_TOKEN", "Unexpected generated control token; partial answer was not completed");
                std::vector<char> piece(256);
                int n = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
                if (n < 0) {
                    require(n != std::numeric_limits<int>::min() && -n <= 65536, "TOKEN_PIECE", "Token piece too large");
                    piece.resize(-n);
                    n = llama_token_to_piece(vocab, token, piece.data(), piece.size(), 0, false);
                }
                require(n >= 0 && n <= static_cast<int>(piece.size()), "TOKEN_PIECE", "Cannot decode token text");
                ++generated;
                if (n > 0) {
                    if (first < 0) first = elapsed();
                    if (!cb.emit(std::string(piece.data(), n))) { code = "STOPPED"; reason = "STOPPED"; break; }
                }
                if (i+1 < max_tokens && !decode(&token, 1)) { code = "STOPPED"; reason = "STOPPED"; break; }
            }
        }
    } catch (const Failure &e) {
        code = e.code; reason = e.detail;
    } catch (const std::bad_alloc &) {
        code = "MEMORY"; reason = "Native generation allocation failed";
    } catch (const std::exception &) {
        code = "NATIVE_ERROR"; reason = "Native generation failed";
    } catch (...) {
        code = "NATIVE_ERROR"; reason = "Unexpected native generation error";
    }
    if (active) {
        if (code == "DECODE" || code == "NATIVE_ERROR") { session.reset(); loading_state.store(3); }
        else loading_state.store(2);
    }
    if (env->ExceptionCheck()) return nullptr;
    std::ostringstream result;
    result << code << '|' << prompt_count << '|' << generated << '|' << elapsed() << '|' << first << '|'
           << dropped << '|' << template_source << '|' << reason;
    return env->NewStringUTF(result.str().c_str());
}
