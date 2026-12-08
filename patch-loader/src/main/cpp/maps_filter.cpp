#include "maps_filter.h"

#include <dobby.h>

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_set>

#include "elf_util.h"
#include "logging.h"

namespace lspd {
namespace {

std::mutex g_streamsMutex;
std::unordered_set<FILE *> g_mapsStreams;

constexpr std::string_view kFilterTokens[] = {
    "lspatch",
    "lsposed",
    "phantom",
    "meta-loader",
};

bool containsIgnoreCase(std::string_view haystack, std::string_view needle) {
    if (needle.empty() || haystack.size() < needle.size()) return false;
    auto it = std::search(
        haystack.begin(), haystack.end(),
        needle.begin(), needle.end(),
        [](char a, char b) {
            return std::tolower(static_cast<unsigned char>(a)) ==
                   std::tolower(static_cast<unsigned char>(b));
        });
    return it != haystack.end();
}

bool isProcMapsPath(const char *pathname) {
    if (pathname == nullptr) return false;
    std::string_view path{pathname};
    if (path.rfind("/proc/", 0) != 0) return false;
    return path.ends_with("/maps") || path.ends_with("/smaps");
}

bool shouldFilterLine(const char *line) {
    if (line == nullptr) return false;
    std::string_view sv{line};
    for (auto token : kFilterTokens) {
        if (containsIgnoreCase(sv, token)) return true;
    }
    return false;
}

bool isTrackedMapsStream(FILE *stream) {
    if (stream == nullptr) return false;
    std::lock_guard<std::mutex> lock(g_streamsMutex);
    return g_mapsStreams.find(stream) != g_mapsStreams.end();
}

void trackMapsStream(FILE *stream) {
    if (stream == nullptr) return;
    std::lock_guard<std::mutex> lock(g_streamsMutex);
    g_mapsStreams.insert(stream);
}

void untrackMapsStream(FILE *stream) {
    if (stream == nullptr) return;
    std::lock_guard<std::mutex> lock(g_streamsMutex);
    g_mapsStreams.erase(stream);
}

FILE *(*g_orig_fopen)(const char *, const char *) = nullptr;
FILE *my_fopen(const char *pathname, const char *mode) {
    FILE *fp = g_orig_fopen(pathname, mode);
    if (fp != nullptr && isProcMapsPath(pathname)) {
        trackMapsStream(fp);
    }
    return fp;
}

FILE *(*g_orig_fopen64)(const char *, const char *) = nullptr;
FILE *my_fopen64(const char *pathname, const char *mode) {
    FILE *fp = g_orig_fopen64(pathname, mode);
    if (fp != nullptr && isProcMapsPath(pathname)) {
        trackMapsStream(fp);
    }
    return fp;
}

int (*g_orig_fclose)(FILE *) = nullptr;
int my_fclose(FILE *stream) {
    untrackMapsStream(stream);
    return g_orig_fclose(stream);
}

char *(*g_orig_fgets)(char *, int, FILE *) = nullptr;
char *my_fgets(char *s, int size, FILE *stream) {
    if (!isTrackedMapsStream(stream)) {
        return g_orig_fgets(s, size, stream);
    }

    while (true) {
        char *res = g_orig_fgets(s, size, stream);
        if (res == nullptr) return nullptr;
        if (!shouldFilterLine(res)) return res;

        // If the filtered line exceeded `size - 1`, drain until newline before reading the next line.
        size_t len = std::strlen(res);
        while (len > 0 && res[len - 1] != '\n') {
            char drain[256];
            char *more = g_orig_fgets(drain, sizeof(drain), stream);
            if (more == nullptr) return nullptr;
            len = std::strlen(more);
            if (len == 0 || more[len - 1] == '\n') break;
        }
    }
}

ssize_t (*g_orig_getline)(char **, size_t *, FILE *) = nullptr;
ssize_t my_getline(char **lineptr, size_t *n, FILE *stream) {
    if (!isTrackedMapsStream(stream)) {
        return g_orig_getline(lineptr, n, stream);
    }

    while (true) {
        ssize_t ret = g_orig_getline(lineptr, n, stream);
        if (ret <= 0) return ret;
        if (lineptr == nullptr || !shouldFilterLine(*lineptr)) return ret;
    }
}

}  // namespace

void InstallMapsFilter() {
    SandHook::ElfImg libc("libc.so");

    if (auto sym = libc.getSymbAddress<void *>("fopen")) {
        DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(my_fopen),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_fopen));
    }
    if (auto sym = libc.getSymbAddress<void *>("fopen64")) {
        DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(my_fopen64),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_fopen64));
    }
    if (auto sym = libc.getSymbAddress<void *>("fclose")) {
        DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(my_fclose),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_fclose));
    }
    if (auto sym = libc.getSymbAddress<void *>("fgets")) {
        DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(my_fgets),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_fgets));
    }
    if (auto sym = libc.getSymbAddress<void *>("getline")) {
        DobbyHook(sym, reinterpret_cast<dobby_dummy_func_t>(my_getline),
                  reinterpret_cast<dobby_dummy_func_t *>(&g_orig_getline));
    }

    LOGD("Installed /proc/self/maps line filter (fopen/fgets/getline)");
}

}  // namespace lspd
