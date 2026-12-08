#include "integrity_ssl_hook.h"

#include <dobby.h>
#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>

#include "elf_util.h"
#include "logging.h"
#include "native_util.h"
#include "utils/jni_helper.hpp"

namespace lspd {
namespace {

constexpr int kModePassthrough = 0;
constexpr int kModeCache = 1;
constexpr int kModeInject = 2;

std::atomic<int> g_mode{kModePassthrough};
std::atomic<bool> g_sslHooked{false};

std::mutex g_tokenMutex;
std::unordered_map<std::string, std::string> g_tokensByNonce;
std::string g_defaultToken;

struct SslWriteState {
    std::string buf;
    size_t skipRemaining = 0;
};

std::mutex g_sslMutex;
std::unordered_map<void *, SslWriteState> g_sslStates;

int (*g_orig_ssl_write)(void *ssl, const void *buf, int num) = nullptr;
int (*g_orig_ssl_read)(void *ssl, void *buf, int num) = nullptr;

std::string toLower(std::string_view sv) {
    std::string out(sv.size(), '\0');
    for (size_t i = 0; i < sv.size(); ++i) {
        out[i] = static_cast<char>(std::tolower(static_cast<unsigned char>(sv[i])));
    }
    return out;
}

bool startsWithHttpMethod(std::string_view sv) {
    static constexpr std::string_view kMethods[] = {
        "POST ", "PUT ", "PATCH ", "GET ", "HEAD ", "DELETE ", "OPTIONS "
    };
    for (auto m : kMethods) {
        if (sv.size() >= m.size()) {
            if (sv.substr(0, m.size()) == m) return true;
        } else {
            if (m.substr(0, sv.size()) == sv) return true;
        }
    }
    return false;
}

size_t parseContentLength(std::string_view headers) {
    std::string lower = toLower(headers);
    size_t pos = lower.find("content-length:");
    if (pos == std::string::npos) return 0;
    pos += 15;
    while (pos < lower.size() && (lower[pos] == ' ' || lower[pos] == '\t')) ++pos;
    return static_cast<size_t>(std::strtoull(lower.c_str() + pos, nullptr, 10));
}

std::string updateContentLengthHeader(std::string_view headers, size_t newLen) {
    std::string lower = toLower(headers);
    size_t pos = lower.find("content-length:");
    if (pos == std::string::npos) return std::string(headers);

    size_t lineEnd = headers.find("\r\n", pos);
    if (lineEnd == std::string::npos) return std::string(headers);

    std::string out;
    out.reserve(headers.size() + 16);
    out.append(headers.substr(0, pos));
    out.append("Content-Length: ");
    out.append(std::to_string(newLen));
    out.append(headers.substr(lineEnd));
    return out;
}

std::string extractJsonStringField(std::string_view json, std::string_view fieldName) {
    std::string key = "\"" + std::string(fieldName) + "\"";
    size_t pos = json.find(key);
    if (pos == std::string_view::npos) return {};
    pos = json.find(':', pos + key.size());
    if (pos == std::string_view::npos) return {};
    pos = json.find('"', pos + 1);
    if (pos == std::string_view::npos) return {};
    size_t end = pos + 1;
    while (end < json.size()) {
        if (json[end] == '"' && json[end - 1] != '\\') break;
        ++end;
    }
    if (end >= json.size()) return {};
    return std::string(json.substr(pos + 1, end - (pos + 1)));
}

bool replaceJsonStringField(std::string &json, std::string_view fieldName, const std::string &newVal) {
    std::string key = "\"" + std::string(fieldName) + "\"";
    size_t pos = json.find(key);
    if (pos == std::string::npos) return false;
    pos = json.find(':', pos + key.size());
    if (pos == std::string::npos) return false;
    size_t valStart = json.find('"', pos + 1);
    if (valStart == std::string::npos) return false;
    size_t valEnd = valStart + 1;
    while (valEnd < json.size()) {
        if (json[valEnd] == '"' && json[valEnd - 1] != '\\') break;
        ++valEnd;
    }
    if (valEnd >= json.size()) return false;
    json.replace(valStart + 1, valEnd - (valStart + 1), newVal);
    return true;
}

std::string lookupTokenForBody(std::string_view body) {
    std::string nonce = extractJsonStringField(body, "nonce");
    std::lock_guard<std::mutex> lock(g_tokenMutex);
    if (!nonce.empty()) {
        auto it = g_tokensByNonce.find(nonce);
        if (it != g_tokensByNonce.end() && !it->second.empty()) {
            return it->second;
        }
    }
    return g_defaultToken;
}

bool rewriteIntegrityBody(std::string &body) {
    std::string token = lookupTokenForBody(body);
    if (token.empty()) return false;

    static constexpr std::string_view kTokenKeys[] = {
        "token",
        "integrityToken",
        "integrity_token",
        "playIntegrityToken",
    };

    bool changed = false;
    for (auto key : kTokenKeys) {
        if (replaceJsonStringField(body, key, token)) {
            changed = true;
            break;
        }
    }
    return changed;
}

bool writeAll(void *ssl, std::string_view data) {
    size_t offset = 0;
    while (offset < data.size()) {
        int written = g_orig_ssl_write(ssl, data.data() + offset, static_cast<int>(data.size() - offset));
        if (written <= 0) return false;
        offset += static_cast<size_t>(written);
    }
    return true;
}

int my_ssl_write(void *ssl, const void *buf, int num) {
    if (ssl == nullptr || buf == nullptr || num <= 0) {
        return g_orig_ssl_write(ssl, buf, num);
    }

    if (g_mode.load() != kModeInject) {
        std::lock_guard<std::mutex> lock(g_sslMutex);
        auto it = g_sslStates.find(ssl);
        if (it == g_sslStates.end() || it->second.buf.empty()) {
            return g_orig_ssl_write(ssl, buf, num);
        }
        g_orig_ssl_write(ssl, it->second.buf.data(), static_cast<int>(it->second.buf.size()));
        g_sslStates.erase(it);
        return g_orig_ssl_write(ssl, buf, num);
    }

    std::lock_guard<std::mutex> lock(g_sslMutex);
    auto &state = g_sslStates[ssl];

    const char *chunk = static_cast<const char *>(buf);
    size_t chunkLen = static_cast<size_t>(num);

    // If we are in the middle of forwarding a non-matching request's body, pass through directly.
    if (state.skipRemaining > 0 && state.buf.empty()) {
        if (chunkLen <= state.skipRemaining) {
            state.skipRemaining -= chunkLen;
            return g_orig_ssl_write(ssl, buf, num);
        }
        size_t passLen = state.skipRemaining;
        state.skipRemaining = 0;
        if (!writeAll(ssl, std::string_view(chunk, passLen))) return -1;
        state.buf.append(chunk + passLen, chunkLen - passLen);
    } else {
        state.buf.append(chunk, chunkLen);
    }

    while (!state.buf.empty()) {
        if (state.buf.size() >= 8 && !startsWithHttpMethod(state.buf)) {
            writeAll(ssl, state.buf);
            state.buf.clear();
            break;
        }

        size_t hdrPos = state.buf.find("\r\n\r\n");
        if (hdrPos == std::string::npos) {
            if (state.buf.size() > 65536) {
                writeAll(ssl, state.buf);
                state.buf.clear();
            }
            break;
        }

        size_t hdrEnd = hdrPos + 4;
        std::string_view headers(state.buf.data(), hdrEnd);
        size_t firstLineEnd = headers.find("\r\n");
        std::string_view requestLine = headers.substr(0, firstLineEnd);
        size_t contentLength = parseContentLength(headers);

        bool isVerifyIntegrity = requestLine.find("/verify-integrity") != std::string_view::npos;
        if (!isVerifyIntegrity || contentLength == 0) {
            size_t totalExpected = hdrEnd + contentLength;
            if (state.buf.size() >= totalExpected) {
                writeAll(ssl, std::string_view(state.buf.data(), totalExpected));
                state.buf.erase(0, totalExpected);
                continue;
            } else {
                writeAll(ssl, state.buf);
                state.skipRemaining = totalExpected - state.buf.size();
                state.buf.clear();
                break;
            }
        }

        // Buffer until Content-Length is satisfied before rewriting /verify-integrity.
        size_t totalLen = hdrEnd + contentLength;
        if (state.buf.size() < totalLen) {
            break;
        }

        std::string body = state.buf.substr(hdrEnd, contentLength);
        if (rewriteIntegrityBody(body)) {
            std::string newHeaders = updateContentLengthHeader(headers, body.size());
            LOGD("Rewrote /verify-integrity SSL_write body (len=%zu)", body.size());
            writeAll(ssl, newHeaders);
            writeAll(ssl, body);
        } else {
            writeAll(ssl, std::string_view(state.buf.data(), totalLen));
        }

        state.buf.erase(0, totalLen);
    }

    return num;
}

int my_ssl_read(void *ssl, void *buf, int num) {
    int ret = g_orig_ssl_read(ssl, buf, num);
    if (ret <= 0 && ssl != nullptr) {
        std::lock_guard<std::mutex> lock(g_sslMutex);
        g_sslStates.erase(ssl);
    }
    return ret;
}

void tryHookFlutterSsl(void *handle) {
    if (g_sslHooked.load()) return;

    void *sslWriteSym = handle ? dlsym(handle, "SSL_write") : nullptr;
    void *sslReadSym = handle ? dlsym(handle, "SSL_read") : nullptr;

    if (sslWriteSym == nullptr || sslReadSym == nullptr) {
        SandHook::ElfImg flutter("libflutter.so");
        if (sslWriteSym == nullptr) sslWriteSym = flutter.getSymbAddress<void *>("SSL_write");
        if (sslReadSym == nullptr) sslReadSym = flutter.getSymbAddress<void *>("SSL_read");
    }

    if (sslWriteSym == nullptr || sslReadSym == nullptr) {
        return;
    }

    bool expected = false;
    if (!g_sslHooked.compare_exchange_strong(expected, true)) return;

    DobbyHook(sslWriteSym, reinterpret_cast<dobby_dummy_func_t>(my_ssl_write),
              reinterpret_cast<dobby_dummy_func_t *>(&g_orig_ssl_write));
    DobbyHook(sslReadSym, reinterpret_cast<dobby_dummy_func_t>(my_ssl_read),
              reinterpret_cast<dobby_dummy_func_t *>(&g_orig_ssl_read));
    LOGD("Hooked libflutter.so SSL_write and SSL_read");
}

void *(*g_orig_loader_dlopen)(const char *, int, const void *) = nullptr;
void *my_loader_dlopen(const char *filename, int flags, const void *caller) {
    void *h = g_orig_loader_dlopen(filename, flags, caller);
    if (h != nullptr && filename != nullptr && std::strstr(filename, "libflutter.so") != nullptr) {
        tryHookFlutterSsl(h);
    }
    return h;
}

void *(*g_orig_loader_android_dlopen_ext)(const char *, int, const void *, const void *) = nullptr;
void *my_loader_android_dlopen_ext(const char *filename, int flags, const void *extinfo,
                                   const void *caller) {
    void *h = g_orig_loader_android_dlopen_ext(filename, flags, extinfo, caller);
    if (h != nullptr && filename != nullptr && std::strstr(filename, "libflutter.so") != nullptr) {
        tryHookFlutterSsl(h);
    }
    return h;
}

}  // namespace

void InstallIntegritySslHook() {
    if (void *existing = dlopen("libflutter.so", RTLD_NOLOAD)) {
        tryHookFlutterSsl(existing);
    }

#if defined(__LP64__)
    SandHook::ElfImg linker("linker64");
#else
    SandHook::ElfImg linker("linker");
#endif
    if (auto ext = linker.getSymbAddress<void *>("__loader_android_dlopen_ext")) {
        DobbyHook(ext, reinterpret_cast<dobby_dummy_func_t>(my_loader_android_dlopen_ext),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_loader_android_dlopen_ext));
    }
    if (auto plain = linker.getSymbAddress<void *>("__loader_dlopen")) {
        DobbyHook(plain, reinterpret_cast<dobby_dummy_func_t>(my_loader_dlopen),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_loader_dlopen));
    }
}

LSP_DEF_NATIVE_METHOD(void, IntegrityBridge, setMode, jint mode) {
    g_mode.store(mode);
    LOGD("IntegrityBridge mode set to %d", mode);
}

LSP_DEF_NATIVE_METHOD(void, IntegrityBridge, setToken, jstring nonce, jstring token) {
    lsplant::JUTFString tokenStr(env, token);
    std::string tok = tokenStr.get() ? tokenStr.get() : "";
    std::string nonceKey;
    if (nonce != nullptr) {
        lsplant::JUTFString nonceStr(env, nonce);
        if (nonceStr.get()) nonceKey = nonceStr.get();
    }

    std::lock_guard<std::mutex> lock(g_tokenMutex);
    if (!nonceKey.empty()) {
        g_tokensByNonce[nonceKey] = tok;
    }
    if (!tok.empty()) {
        g_defaultToken = tok;
    }
}

LSP_DEF_NATIVE_METHOD(void, IntegrityBridge, clearTokens) {
    std::lock_guard<std::mutex> lock(g_tokenMutex);
    g_tokensByNonce.clear();
    g_defaultToken.clear();
}

static JNINativeMethod gIntegrityMethods[] = {
    LSP_NATIVE_METHOD(IntegrityBridge, setMode, "(I)V"),
    LSP_NATIVE_METHOD(IntegrityBridge, setToken, "(Ljava/lang/String;Ljava/lang/String;)V"),
    LSP_NATIVE_METHOD(IntegrityBridge, clearTokens, "()V"),
};

void RegisterIntegrityHook(JNIEnv *env) {
    if (auto clazz = lsplant::JNI_FindClass(env, "org/lsposed/lspd/nativebridge/IntegrityBridge")) {
        env->RegisterNatives(clazz.get(), gIntegrityMethods,
                             sizeof(gIntegrityMethods) / sizeof(gIntegrityMethods[0]));
    } else {
        LOGE("Failed to find IntegrityBridge for native registration");
    }
}

}  // namespace lspd
