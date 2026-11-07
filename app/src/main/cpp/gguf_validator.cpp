#include <jni.h>
#include "gguf.h"
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include <sys/stat.h>
#include <unistd.h>

namespace {
constexpr uint64_t MAX_FILE = 2ULL * 1024 * 1024 * 1024;
constexpr uint64_t MAX_HEADER = 32ULL * 1024 * 1024;
constexpr uint64_t MAX_ITEMS = 1024 * 1024;
constexpr uint64_t MAX_STRING = 1024 * 1024;
struct Failure { std::string code; const char *detail; };
void require(bool ok, const char *code, const char *detail) {
    if (!ok) throw Failure{code, detail};
}
// Reads only header/metadata/descriptors, preserving a bounded immutable snapshot
// for upstream parsing. Weight payload is neither read nor mapped.
struct Reader {
    FILE *file;
    uint64_t length;
    std::vector<uint8_t> header;
    uint64_t items = 0;
    void read(void *out, uint64_t n) {
        require(header.size() <= length && n <= length - header.size(), "TRUNCATED", "Incomplete GGUF header");
        require(n <= MAX_HEADER - header.size(), "LIMIT", "Metadata exceeds 32 MiB budget");
        const size_t start = header.size();
        header.resize(start + static_cast<size_t>(n));
        require(n == 0 || fread(header.data() + start, 1, n, file) == n, "IO", "Cannot read GGUF header");
        if (n && out) memcpy(out, header.data() + start, n);
    }
    uint64_t number(size_t n) {
        uint8_t bytes[8] = {};
        read(bytes, n);
        uint64_t value = 0;
        for (size_t i = 0; i < n; ++i) value |= uint64_t(bytes[i]) << (i * 8);
        return value;
    }
    std::string text(uint64_t max, bool identifier = false) {
        const auto n = number(8);
        require(n <= max, "LIMIT", "String exceeds validator limit");
        std::string value(static_cast<size_t>(n), '\0');
        read(value.data(), n);
        if (identifier) require(!value.empty() && value.find('\0') == std::string::npos,
                                "METADATA", "Empty or embedded-NUL identifier");
        return value;
    }
    void value(uint32_t type, uint64_t count) {
        require(count <= MAX_ITEMS - items, "LIMIT", "Metadata element budget exceeded");
        items += count;
        const size_t sizes[] = {1,1,2,2,4,4,4,1,0,0,8,8,8};
        require(type < 13 && type != GGUF_TYPE_ARRAY, "METADATA", "Invalid or nested metadata type");
        if (type == GGUF_TYPE_STRING) {
            for (uint64_t i = 0; i < count; ++i) text(MAX_STRING);
        } else {
            // Count capped before multiplication; scalar widths are at most 8.
            read(nullptr, count * sizes[type]);
        }
    }
};

bool supported_type(uint32_t t) {
    switch (t) {
        case GGML_TYPE_F32: case GGML_TYPE_F16: case GGML_TYPE_BF16:
        case GGML_TYPE_Q4_0: case GGML_TYPE_Q4_1: case GGML_TYPE_Q5_0:
        case GGML_TYPE_Q5_1: case GGML_TYPE_Q8_0: case GGML_TYPE_Q2_K:
        case GGML_TYPE_Q3_K: case GGML_TYPE_Q4_K: case GGML_TYPE_Q5_K:
        case GGML_TYPE_Q6_K: return true;
        default: return false;
    }
}

std::string validate(FILE *file, uint64_t length) {
    require(length <= MAX_FILE, "LIMIT", "File exceeds 2 GiB limit");
    Reader r{file, length, {}, 0};
    require(r.number(4) == 0x46554747, "HEADER", "Invalid GGUF magic");
    const auto version = r.number(4);
    require(version == 2 || version == 3, "VERSION", "Only little-endian GGUF v2/v3 supported");
    const auto tensors = r.number(8);
    const auto metadata = r.number(8);
    require(tensors <= 8192 && metadata <= 8192, "LIMIT", "Too many tensors or metadata entries");
    require(tensors > 0, "VOCABULARY_ONLY", "No weight tensors");
    require(metadata > 0, "METADATA", "Missing metadata");
    uint64_t alignment = 32;
    bool architecture = false;
    for (uint64_t i = 0; i < metadata; ++i) {
        const auto key = r.text(256, true);
        const auto type = static_cast<uint32_t>(r.number(4));
        require(key.rfind("split.", 0) != 0, "SPLIT", "Split GGUF files are not supported");
        if (key == "general.architecture") {
            require(type == GGUF_TYPE_STRING, "METADATA", "Architecture must be a string");
            const auto arch = r.text(128, true);
            require(arch == "qwen2", "ARCHITECTURE", "Only qwen2 architecture is currently accepted");
            architecture = true;
        } else if (key == "general.alignment") {
            require(type == GGUF_TYPE_UINT32, "METADATA", "Alignment must be UINT32");
            alignment = r.number(4);
            require(alignment >= 1 && alignment <= 4096 && (alignment & (alignment - 1)) == 0,
                    "METADATA", "Invalid alignment");
        } else if (type == GGUF_TYPE_ARRAY) {
            const auto element = static_cast<uint32_t>(r.number(4));
            const auto count = r.number(8);
            r.value(element, count);
        } else {
            r.value(type, 1);
        }
    }
    require(architecture, "METADATA", "Missing general.architecture");
    struct Tensor { uint64_t offset; uint64_t bytes; };
    std::vector<Tensor> ranges;
    ranges.reserve(static_cast<size_t>(tensors));
    uint64_t paddedEnd = 0;
    for (uint64_t i = 0; i < tensors; ++i) {
        r.text(GGML_MAX_NAME - 1, true);
        const auto dims = r.number(4);
        require(dims >= 1 && dims <= GGML_MAX_DIMS, "TENSOR", "Invalid tensor dimensions");
        uint64_t elements = 1, first = 0;
        for (uint64_t d = 0; d < dims; ++d) {
            const auto n = r.number(8);
            // Any accepted tensor must fit within the file cap, even before quantization.
            require(n > 0 && n <= MAX_FILE && elements <= MAX_FILE / n,
                    "TENSOR", "Invalid or overflowing tensor shape");
            elements *= n;
            if (d == 0) first = n;
        }
        const auto type = static_cast<uint32_t>(r.number(4));
        require(supported_type(type), "TENSOR", "Unsupported tensor encoding");
        const auto block = static_cast<uint64_t>(ggml_blck_size(static_cast<ggml_type>(type)));
        const auto width = static_cast<uint64_t>(ggml_type_size(static_cast<ggml_type>(type)));
        require(block > 0 && first % block == 0, "TENSOR", "Invalid quantization block shape");
        require(elements / block <= MAX_FILE / width, "TENSOR", "Tensor size exceeds limit");
        const uint64_t bytes = elements / block * width;
        const auto offset = r.number(8);
        require(offset == paddedEnd, "TENSOR", "Non-contiguous or overlapping tensor range");
        require(bytes <= MAX_FILE && alignment - 1 <= MAX_FILE - bytes, "TENSOR", "Tensor padding overflow");
        const uint64_t padded = (bytes + alignment - 1) & ~(alignment - 1);
        require(offset <= MAX_FILE && padded <= MAX_FILE - offset, "TENSOR", "Tensor range overflow");
        paddedEnd = offset + padded;
        ranges.push_back({offset, bytes});
    }
    const uint64_t padding = (alignment - r.header.size() % alignment) % alignment;
    r.read(nullptr, padding);
    const uint64_t base = r.header.size();
    for (const auto &range : ranges) {
        require(base <= length && range.offset <= length - base &&
                range.bytes <= length - base - range.offset, "TRUNCATED", "Tensor data extends beyond file");
    }
    const gguf_init_params params{true, nullptr};
    using Context = std::unique_ptr<gguf_context, decltype(&gguf_free)>;
    Context ctx(gguf_init_from_buffer(r.header.data(), r.header.size(), params), gguf_free);
    require(ctx != nullptr, "METADATA", "Upstream GGUF parser rejected the structure");
    const auto key = gguf_find_key(ctx.get(), "general.architecture");
    require(key >= 0 && gguf_get_kv_type(ctx.get(), key) == GGUF_TYPE_STRING,
            "METADATA", "Missing or mistyped architecture");
    require(strcmp(gguf_get_val_str(ctx.get(), key), "qwen2") == 0,
            "ARCHITECTURE", "Unsupported architecture");
    require(gguf_get_version(ctx.get()) == version &&
            gguf_get_n_tensors(ctx.get()) == static_cast<int64_t>(tensors), "METADATA", "Header mismatch");
    for (int64_t i = 0; i < static_cast<int64_t>(tensors); ++i) {
        const uint64_t offset = gguf_get_tensor_offset(ctx.get(), i);
        const uint64_t bytes = gguf_get_tensor_size(ctx.get(), i);
        require(offset <= length - base && bytes <= length - base - offset,
                "TRUNCATED", "Upstream tensor range exceeds file");
    }
    return "VALID|GGUF structure accepted; weights and inference not validated";
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_anurag_jack_model_GgufValidator_00024Bridge_validateFd(JNIEnv *env, jobject, jint fd) {
    std::string result;
    try {
        const int duplicate = dup(fd);
        require(duplicate >= 0, "IO", "Cannot duplicate file descriptor");
        FILE *raw = fdopen(duplicate, "rb");
        if (!raw) { close(duplicate); throw Failure{"IO", "Cannot open file stream"}; }
        std::unique_ptr<FILE, decltype(&fclose)> file(raw, fclose);
        struct stat info{};
        require(fstat(duplicate, &info) == 0 && S_ISREG(info.st_mode) && info.st_size >= 0,
                "IO", "Expected a regular private file");
        require(fseeko(file.get(), 0, SEEK_SET) == 0, "IO", "Cannot seek file");
        result = validate(file.get(), static_cast<uint64_t>(info.st_size));
    } catch (const Failure &failure) {
        result = failure.code + "|" + failure.detail;
    } catch (const std::bad_alloc &) {
        result = "LIMIT|Native metadata allocation failed";
    } catch (const std::exception &) {
        result = "NATIVE_ERROR|Native validation failed";
    } catch (...) {
        result = "NATIVE_ERROR|Unexpected native validation failure";
    }
    return env->NewStringUTF(result.c_str());
}
