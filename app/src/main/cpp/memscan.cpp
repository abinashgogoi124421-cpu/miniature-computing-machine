#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/types.h>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include <algorithm>
#include <mutex>
#include <thread>
#include <atomic>
#include <chrono>

#define LOG_TAG "memscan"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Region {
    uintptr_t s;
    uintptr_t e;
    bool r;
    bool w;
    bool x;
    bool scan;
};

struct Frozen {
    uintptr_t addr;
    int type;
    unsigned char bytes[8];
};

const size_t CHUNK = 1u << 20;
const size_t MAX_RESULTS = 2000000;

std::mutex g_resMutex;
std::vector<uintptr_t> g_results;
int g_resType = -1;

std::mutex g_frzMutex;
std::vector<Frozen> g_frozen;
std::atomic<bool> g_frzRunning(false);
std::atomic<bool> g_scanning(false);

int g_memfd = -1;
int g_probe = 0;

inline int sizeOf(int t) { return (t == 0 || t == 2) ? 4 : 8; }

bool startsWith(const char* s, const char* p) { return strncmp(s, p, strlen(p)) == 0; }

bool tailOk(const char* e) {
    while (*e == ' ' || *e == '\t' || *e == '\r' || *e == '\n') e++;
    return *e == 0;
}

bool parseMaps(std::vector<Region>& out) {
    out.clear();
    FILE* f = fopen("/proc/self/maps", "re");
    if (!f) return false;
    char line[4096];
    while (fgets(line, sizeof(line), f)) {
        unsigned long s = 0, e = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &s, &e, perms) != 3) continue;
        if (e <= s) continue;
        char* p = line;
        for (int i = 0; i < 5; i++) {
            while (*p && *p != ' ' && *p != '\n') p++;
            while (*p == ' ') p++;
        }
        size_t len = strlen(p);
        while (len > 0 && (p[len - 1] == '\n' || p[len - 1] == '\r' || p[len - 1] == ' ')) {
            p[--len] = 0;
        }
        Region r;
        r.s = (uintptr_t)s;
        r.e = (uintptr_t)e;
        r.r = perms[0] == 'r';
        r.w = perms[1] == 'w';
        r.x = perms[2] == 'x';
        bool ok = r.r && r.w && !r.x;
        if (ok && p[0]) {
            if (startsWith(p, "/dev/") && !startsWith(p, "/dev/ashmem")) ok = false;
            else if (startsWith(p, "/proc/") || startsWith(p, "/sys/")) ok = false;
            else if (strcmp(p, "[vvar]") == 0 || strcmp(p, "[vdso]") == 0 ||
                     strcmp(p, "[vsyscall]") == 0) ok = false;
        }
        r.scan = ok;
        out.push_back(r);
    }
    fclose(f);
    return !out.empty();
}

bool regionIsValid(const std::vector<Region>& regs, uintptr_t addr, size_t size, bool needWrite) {
    if (size == 0) return false;
    uintptr_t end = addr + size;
    if (end < addr) return false;
    size_t lo = 0, hi = regs.size();
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if (regs[mid].e <= addr) lo = mid + 1;
        else hi = mid;
    }
    uintptr_t cur = addr;
    for (size_t i = lo; i < regs.size() && cur < end; i++) {
        const Region& r = regs[i];
        if (r.s > cur) return false;
        if (!r.r) return false;
        if (needWrite && !r.w) return false;
        cur = r.e;
    }
    return cur >= end;
}

bool regionIsValid(uintptr_t addr, size_t size, bool needWrite) {
    std::vector<Region> regs;
    if (!parseMaps(regs)) return false;
    return regionIsValid(regs, addr, size, needWrite);
}

ssize_t readMem(uintptr_t addr, void* buf, size_t len, const std::vector<Region>* regs) {
    if (g_memfd >= 0) {
        return pread64(g_memfd, buf, len, (off64_t)addr);
    }
    bool ok = regs ? regionIsValid(*regs, addr, len, false) : regionIsValid(addr, len, false);
    if (!ok) return -1;
    memcpy(buf, (const void*)addr, len);
    return (ssize_t)len;
}

bool writeBytes(const std::vector<Region>& regs, uintptr_t addr, const unsigned char* b, size_t n) {
    if (!regionIsValid(regs, addr, n, true)) return false;
    memcpy((void*)addr, b, n);
    return true;
}

bool encodeValue(const char* s, int type, unsigned char* out) {
    memset(out, 0, 8);
    if (!s) return false;
    while (*s == ' ' || *s == '\t') s++;
    if (*s == 0) return false;
    char* end = nullptr;
    errno = 0;
    switch (type) {
        case 0: {
            long long v = strtoll(s, &end, 10);
            if (errno != 0 || end == s || !tailOk(end)) return false;
            if (v < (long long)INT32_MIN || v > (long long)UINT32_MAX) return false;
            uint32_t x = (uint32_t)v;
            memcpy(out, &x, 4);
            return true;
        }
        case 1: {
            long long v = strtoll(s, &end, 10);
            if (errno != 0 || end == s || !tailOk(end)) return false;
            int64_t x = (int64_t)v;
            memcpy(out, &x, 8);
            return true;
        }
        case 2: {
            float v = strtof(s, &end);
            if (end == s || !tailOk(end)) return false;
            memcpy(out, &v, 4);
            return true;
        }
        case 3: {
            double v = strtod(s, &end);
            if (end == s || !tailOk(end)) return false;
            memcpy(out, &v, 8);
            return true;
        }
        default:
            return false;
    }
}

std::string formatValue(const unsigned char* b, int type) {
    char out[64];
    switch (type) {
        case 0: {
            int32_t v;
            memcpy(&v, b, 4);
            snprintf(out, sizeof(out), "%d", (int)v);
            break;
        }
        case 1: {
            int64_t v;
            memcpy(&v, b, 8);
            snprintf(out, sizeof(out), "%lld", (long long)v);
            break;
        }
        case 2: {
            float v;
            memcpy(&v, b, 4);
            snprintf(out, sizeof(out), "%.7g", (double)v);
            break;
        }
        default: {
            double v;
            memcpy(&v, b, 8);
            snprintf(out, sizeof(out), "%.15g", v);
            break;
        }
    }
    return std::string(out);
}

std::string toStd(JNIEnv* env, jstring js) {
    if (!js) return std::string();
    const char* c = env->GetStringUTFChars(js, nullptr);
    if (!c) return std::string();
    std::string s(c);
    env->ReleaseStringUTFChars(js, c);
    return s;
}

// >=0 count, -1 bad value, -2 busy, -3 nothing to refine / type changed, -4 error
int doScan(const char* sval, int type, bool refine) {
    if (type < 0 || type > 3) return -1;
    unsigned char pat[8];
    if (!encodeValue(sval, type, pat)) return -1;
    if (g_scanning.exchange(true)) return -2;
    struct Guard {
        ~Guard() { g_scanning.store(false); }
    } guard;

    const size_t sz = (size_t)sizeOf(type);
    std::vector<uintptr_t> found;

    if (refine) {
        std::vector<uintptr_t> prev;
        {
            std::lock_guard<std::mutex> lk(g_resMutex);
            if (g_resType != type || g_results.empty()) return -3;
            prev = g_results;
        }
        std::vector<Region> regs;
        if (!parseMaps(regs)) return -4;
        for (size_t i = 0; i < prev.size(); i++) {
            unsigned char cur[8];
            if (!regionIsValid(regs, prev[i], sz, false)) continue;
            if (readMem(prev[i], cur, sz, &regs) != (ssize_t)sz) continue;
            if (memcmp(cur, pat, sz) == 0) found.push_back(prev[i]);
        }
    } else {
        std::vector<Region> regs;
        if (!parseMaps(regs)) return -4;
        std::vector<unsigned char> buf(CHUNK + 16);
        const uintptr_t bufLo = (uintptr_t)buf.data();
        const uintptr_t bufHi = bufLo + buf.size();
        uint32_t t32 = 0;
        uint64_t t64 = 0;
        memcpy(&t32, pat, 4);
        memcpy(&t64, pat, 8);
        bool capped = false;
                const uintptr_t selfSp = (uintptr_t)__builtin_frame_address(0);

        for (size_t ri = 0; ri < regs.size() && !capped; ri++) {
            const Region& r = regs[ri];
            if (!r.scan) continue;
                        if (r.s <= selfSp && selfSp < r.e) continue;
            for (uintptr_t p = r.s; p < r.e && !capped; p += CHUNK) {
                size_t avail = (size_t)(r.e - p);
                size_t span = avail < CHUNK ? avail : CHUNK;
                size_t want = span + (sz > 4 ? sz - 4 : 0);
                if (want > avail) want = avail;
                ssize_t n = readMem(p, buf.data(), want, nullptr);
                if (n < (ssize_t)sz) continue;
                size_t lim = (size_t)n - sz + 1;
                if (lim > span) lim = span;
                for (size_t i = 0; i < lim; i += 4) {
                    bool hit;
                    if (sz == 4) {
                        uint32_t v;
                        memcpy(&v, &buf[i], 4);
                        hit = (v == t32);
                    } else {
                        uint64_t v;
                        memcpy(&v, &buf[i], 8);
                        hit = (v == t64);
                    }
                    if (!hit) continue;
                    uintptr_t a = p + i;
                    if (a >= bufLo && a < bufHi) continue;
                    found.push_back(a);
                    if (found.size() >= MAX_RESULTS) {
                        capped = true;
                        break;
                    }
                }
            }
        }
    }

    size_t count = found.size();
    {
        std::lock_guard<std::mutex> lk(g_resMutex);
        g_results.swap(found);
        g_resType = type;
    }
    return (int)count;
}

void freezeLoop() {
    try {
        for (;;) {
            {
                std::lock_guard<std::mutex> lk(g_frzMutex);
                if (g_frozen.empty()) {
                    g_frzRunning.store(false);
                    return;
                }
                std::vector<Region> regs;
                if (parseMaps(regs)) {
                    for (size_t i = 0; i < g_frozen.size(); i++) {
                        writeBytes(regs, g_frozen[i].addr, g_frozen[i].bytes,
                                   (size_t)sizeOf(g_frozen[i].type));
                    }
                }
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(80));
        }
    } catch (...) {
        g_frzRunning.store(false);
    }
}

void ensureFreezeThread() {
    bool expected = false;
    if (g_frzRunning.compare_exchange_strong(expected, true)) {
        std::thread(freezeLoop).detach();
    }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    int fd = open("/proc/self/mem", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        unsigned char t = 0;
        if (pread64(fd, &t, 1, (off64_t)(uintptr_t)&g_probe) != 1) {
            close(fd);
            fd = -1;
        }
    }
    g_memfd = fd;
    if (fd < 0) LOGE("mem fd unavailable, using checked memcpy");
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_com_custom_livepanel_NativeScanner_scanNumber(JNIEnv* env, jclass, jstring value, jint type,
                                                   jboolean refine) {
    try {
        std::string s = toStd(env, value);
        return doScan(s.c_str(), (int)type, refine == JNI_TRUE);
    } catch (...) {
        return -4;
    }
}

JNIEXPORT jlongArray JNICALL
Java_com_custom_livepanel_NativeScanner_getResults(JNIEnv* env, jclass, jint limit) {
    std::vector<jlong> tmp;
    try {
        std::lock_guard<std::mutex> lk(g_resMutex);
        size_t n = g_results.size();
        size_t lim = limit > 0 ? (size_t)limit : 0;
        if (n > lim) n = lim;
        tmp.reserve(n);
        for (size_t i = 0; i < n; i++) tmp.push_back((jlong)g_results[i]);
    } catch (...) {
        tmp.clear();
    }
    jlongArray arr = env->NewLongArray((jsize)tmp.size());
    if (!arr) return nullptr;
    if (!tmp.empty()) env->SetLongArrayRegion(arr, 0, (jsize)tmp.size(), tmp.data());
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_custom_livepanel_NativeScanner_getResultCount(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_resMutex);
    return (jint)g_results.size();
}

JNIEXPORT jstring JNICALL
Java_com_custom_livepanel_NativeScanner_readValue(JNIEnv* env, jclass, jlong addr, jint type) {
    try {
        if (type < 0 || type > 3) return env->NewStringUTF("??");
        size_t sz = (size_t)sizeOf((int)type);
        std::vector<Region> regs;
        if (!parseMaps(regs)) return env->NewStringUTF("??");
        if (!regionIsValid(regs, (uintptr_t)addr, sz, false)) return env->NewStringUTF("??");
        unsigned char b[8] = {0};
        if (readMem((uintptr_t)addr, b, sz, &regs) != (ssize_t)sz) return env->NewStringUTF("??");
        return env->NewStringUTF(formatValue(b, (int)type).c_str());
    } catch (...) {
        return env->NewStringUTF("??");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_custom_livepanel_NativeScanner_writeAndFreeze(JNIEnv* env, jclass, jlong addr,
                                                       jstring value, jint type, jboolean freeze) {
    try {
        if (type < 0 || type > 3 || !value) return JNI_FALSE;
        std::string s = toStd(env, value);
        unsigned char b[8] = {0};
        if (!encodeValue(s.c_str(), (int)type, b)) return JNI_FALSE;
        const size_t sz = (size_t)sizeOf((int)type);
        const uintptr_t a = (uintptr_t)addr;

        std::vector<Region> regs;
        if (!parseMaps(regs)) return JNI_FALSE;

        {
            std::lock_guard<std::mutex> lk(g_frzMutex);
            if (!writeBytes(regs, a, b, sz)) return JNI_FALSE;
            g_frozen.erase(std::remove_if(g_frozen.begin(), g_frozen.end(),
                                          [a](const Frozen& f) { return f.addr == a; }),
                           g_frozen.end());
            if (freeze == JNI_TRUE) {
                Frozen fz;
                fz.addr = a;
                fz.type = (int)type;
                memcpy(fz.bytes, b, 8);
                g_frozen.push_back(fz);
            }
        }
        if (freeze == JNI_TRUE) ensureFreezeThread();
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_custom_livepanel_NativeScanner_unfreeze(JNIEnv*, jclass, jlong addr) {
    try {
        const uintptr_t a = (uintptr_t)addr;
        std::lock_guard<std::mutex> lk(g_frzMutex);
        g_frozen.erase(std::remove_if(g_frozen.begin(), g_frozen.end(),
                                      [a](const Frozen& f) { return f.addr == a; }),
                       g_frozen.end());
    } catch (...) {
    }
}

JNIEXPORT void JNICALL
Java_com_custom_livepanel_NativeScanner_clearResults(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_resMutex);
    std::vector<uintptr_t>().swap(g_results);
    g_resType = -1;
}

JNIEXPORT jobjectArray JNICALL
Java_com_custom_livepanel_NativeScanner_getFrozen(JNIEnv* env, jclass) {
    std::vector<std::string> items;
    try {
        std::lock_guard<std::mutex> lk(g_frzMutex);
        for (size_t i = 0; i < g_frozen.size(); i++) {
            char head[64];
            snprintf(head, sizeof(head), "%llu|%d|", (unsigned long long)g_frozen[i].addr,
                     g_frozen[i].type);
            items.push_back(std::string(head) + formatValue(g_frozen[i].bytes, g_frozen[i].type));
        }
    } catch (...) {
        items.clear();
    }
    jclass sc = env->FindClass("java/lang/String");
    if (!sc) return nullptr;
    jobjectArray arr = env->NewObjectArray((jsize)items.size(), sc, nullptr);
    if (!arr) return nullptr;
    for (size_t i = 0; i < items.size(); i++) {
        jstring js = env->NewStringUTF(items[i].c_str());
        env->SetObjectArrayElement(arr, (jsize)i, js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

}  // extern "C"
