// LocAi native engine: a thin JNI layer over llama.cpp.
//
// One model and one context at a time (phones and tablets have little RAM).
// The Kotlin side serialises calls; cancel() is the only call that may run
// concurrently with a generation.
#include <jni.h>
#include <atomic>
#include <cmath>
#include <cstring>
#include <cstdio>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>
#include <unistd.h>
#include <fcntl.h>
#include <thread>
#include <random>
#include <cstdlib>
#include <cstdarg>

#include "chat.h"
#include "common.h"
#include "llama.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "sampling.h"
#include "gguf.h"
#include <sys/mman.h>
#include <csignal>
#include <dlfcn.h>
#include <unwind.h>
#include <fstream>
#include <unordered_map>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "locai"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) (fprintf(stderr, "I: " __VA_ARGS__), fputc('\n', stderr))
#define LOGW(...) (fprintf(stderr, "W: " __VA_ARGS__), fputc('\n', stderr))
#define LOGE(...) (fprintf(stderr, "E: " __VA_ARGS__), fputc('\n', stderr))
#endif

#ifndef JNI_PREFIX
#define JNI_PREFIX Java_app_adwen_engine_LlamaNative_
#endif
#define JNI_CAT2(a, b) a##b
#define JNI_CAT(a, b) JNI_CAT2(a, b)
#define JNI_FN(name) JNI_CAT(JNI_PREFIX, name)

namespace {

using tp_new_fn = decltype(ggml_threadpool_new);
using tp_free_fn = decltype(ggml_threadpool_free);

struct Engine {
    std::mutex mu;
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    ggml_threadpool *tp = nullptr;
    common_chat_templates_ptr tmpls;
    std::vector<llama_token> cached;  // tokens currently in the KV cache (seq 0)
    int n_ctx = 0;
    int n_batch = 0;
    int n_threads = 0;
    std::string cpus;
    std::string last_error;
    tp_new_fn *tp_new = nullptr;
    tp_free_fn *tp_free = nullptr;
};

Engine g;

// Embedding model for the book search (RAG). Either a small dedicated embedding
// model (own llama_model) or the loaded chat model itself ("self" mode).
struct Embedder {
    llama_model *model = nullptr;   // owned only when !self
    llama_context *ctx = nullptr;
    bool self = false;
    int n_embd = 0;
    int n_ctx = 0;      // whole batch
    int per_seq = 0;    // max tokens per text
    int seq_max = 1;
    std::string desc;
};
Embedder g_emb;

void free_embedder() {
    if (g_emb.ctx) { llama_free(g_emb.ctx); g_emb.ctx = nullptr; }
    if (g_emb.model && !g_emb.self) llama_model_free(g_emb.model);
    g_emb.model = nullptr;
    g_emb.self = false;
    g_emb.n_embd = 0;
}
std::atomic<bool> g_cancel{false};
std::string g_last_log_error;   // last error line from llama.cpp, shown to the user on failures

double now_ms() { return ggml_time_us() / 1000.0; }

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// JNI's NewStringUTF wants "modified UTF-8"; emoji (4-byte UTF-8) break it.
// Build the string from UTF-16 instead.
jstring to_jstring(JNIEnv *env, const std::string &s) {
    std::u16string u;
    u.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        unsigned char c = s[i];
        uint32_t cp;
        int n;
        if (c < 0x80) { cp = c; n = 1; }
        else if ((c >> 5) == 0x6) { cp = c & 0x1F; n = 2; }
        else if ((c >> 4) == 0xE) { cp = c & 0x0F; n = 3; }
        else if ((c >> 3) == 0x1E) { cp = c & 0x07; n = 4; }
        else { cp = 0xFFFD; n = 1; }
        if (i + n > s.size()) { cp = 0xFFFD; n = 1; }
        for (int k = 1; k < n; k++) cp = (cp << 6) | (s[i + k] & 0x3F);
        i += n;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            u.push_back((char16_t) (0xD800 + (cp >> 10)));
            u.push_back((char16_t) (0xDC00 + (cp & 0x3FF)));
        } else {
            u.push_back((char16_t) cp);
        }
    }
    return env->NewString((const jchar *) u.data(), (jsize) u.size());
}

// Length of the longest prefix of s that ends on a complete UTF-8 character.
size_t utf8_complete_prefix(const std::string &s) {
    size_t n = s.size();
    for (size_t back = 1; back <= 4 && back <= n; back++) {
        unsigned char c = s[n - back];
        if ((c & 0xC0) == 0x80) continue;  // continuation byte
        int need = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 1;
        return (int) back >= need ? n : n - back;
    }
    return n;
}

std::string json_escape(const std::string &s) {
    std::string o;
    for (char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if ((unsigned char) c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); o += b; }
                else o += c;
        }
    }
    return o;
}


// ---------------------------------------------------------------------------
// Crash reporter: if the native engine dies (segfault, abort, illegal
// instruction), write what happened to a file so the app can show it on the
// next start and the tuner can avoid the setting that caused it.
static char g_crash_path[512] = {0};
static char g_phase[256] = {0};
static struct sigaction g_old_act[32];
static volatile sig_atomic_t g_aborted = 0;

static void crash_write(int fd, const char *s) { if (s) { ssize_t r = write(fd, s, strlen(s)); (void) r; } }
static void crash_hex(int fd, uintptr_t v) {
    char b[20]; int i = 19; b[i] = 0;
    do { int d = v & 15; b[--i] = (char) (d < 10 ? '0' + d : 'a' + d - 10); v >>= 4; } while (v && i > 2);
    b[--i] = 'x'; b[--i] = '0'; crash_write(fd, b + i);
}
struct BtState { uintptr_t *pcs; int n, max; };
static _Unwind_Reason_Code bt_cb(struct _Unwind_Context *ctx, void *arg) {
    auto *st = (BtState *) arg;
    uintptr_t pc = _Unwind_GetIP(ctx);
    if (pc && st->n < st->max) st->pcs[st->n++] = pc;
    return st->n < st->max ? _URC_NO_REASON : _URC_END_OF_STACK;
}
static void crash_report(const char *what, uintptr_t addr, bool have_addr) {
    if (!g_crash_path[0]) return;
    int fd = open(g_crash_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return;
    crash_write(fd, "error: "); crash_write(fd, what);
    if (have_addr) { crash_write(fd, " at "); crash_hex(fd, addr); }
    crash_write(fd, "\nwhile: "); crash_write(fd, g_phase[0] ? g_phase : "unknown");
    crash_write(fd, "\nbacktrace:\n");
    uintptr_t pcs[32]; BtState st{pcs, 0, 32};
    _Unwind_Backtrace(bt_cb, &st);
    for (int i = 0; i < st.n; i++) {
        Dl_info info{};
        crash_write(fd, "  ");
        if (dladdr((void *) pcs[i], &info) && info.dli_fname) {
            const char *base = strrchr(info.dli_fname, '/');
            crash_write(fd, base ? base + 1 : info.dli_fname);
            crash_write(fd, " +"); crash_hex(fd, pcs[i] - (uintptr_t) info.dli_fbase);
            if (info.dli_sname) { crash_write(fd, " "); crash_write(fd, info.dli_sname); }
        } else crash_hex(fd, pcs[i]);
        crash_write(fd, "\n");
    }
    close(fd);
}
static void crash_signal(int sig, siginfo_t *si, void *) {
    const char *name = sig == SIGSEGV ? "SIGSEGV (bad memory access)" : sig == SIGBUS ? "SIGBUS (bad memory access)"
                     : sig == SIGILL ? "SIGILL (CPU instruction not supported)" : sig == SIGFPE ? "SIGFPE"
                     : sig == SIGABRT ? "SIGABRT (engine aborted)" : "signal";
    // An abort from ggml already wrote a better message; keep it.
    if (!(sig == SIGABRT && g_aborted))
        crash_report(name, si ? (uintptr_t) si->si_addr : 0, si && sig != SIGABRT);
    sigaction(sig, &g_old_act[sig], nullptr);   // hand over to Android's own handler
    raise(sig);
}
static void ggml_abort_cb(const char *msg) {
    std::string m = std::string("GGML abort: ") + (msg ? msg : "");
    crash_report(m.c_str(), 0, false);
    g_aborted = 1;
}
static void set_phase(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void set_phase(const char *fmt, ...) {
    va_list ap; va_start(ap, fmt); vsnprintf(g_phase, sizeof g_phase, fmt, ap); va_end(ap);
}
static void install_crash_handlers() {
    static bool installed = false;
    if (installed) return;
    installed = true;
    struct sigaction sa{};
    sa.sa_sigaction = crash_signal;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (int sig : {SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGABRT}) sigaction(sig, &sa, &g_old_act[sig]);
    ggml_set_abort_callback(ggml_abort_cb);
}

void free_threadpool() {
    if (g.tp) {
        if (g.ctx) llama_detach_threadpool(g.ctx);
        if (g.tp_free) g.tp_free(g.tp);
        g.tp = nullptr;
    }
}

void free_context() {
    free_threadpool();
    if (g.ctx) { llama_free(g.ctx); g.ctx = nullptr; }
    g.cached.clear();
    g.n_ctx = 0;
}

// cpus: comma separated CPU ids ("4,5,6,7"); empty = let the OS decide.
bool set_threads_locked(int n_threads, const std::string &cpus, int poll) {
    if (!g.ctx) return false;
    if (n_threads < 1) n_threads = 1;
    free_threadpool();
    g.n_threads = n_threads;
    g.cpus = cpus;
    set_phase("starting %d threads, cores %s", n_threads, cpus.empty() ? "any" : cpus.c_str());
    if (g.tp_new) {
        ggml_threadpool_params p = ggml_threadpool_params_default(n_threads);
        p.poll = (uint32_t) std::max(0, std::min(100, poll));
        if (!cpus.empty()) {
            std::stringstream ss(cpus);
            std::string item;
            bool any = false;
            while (std::getline(ss, item, ',')) {
                int id = atoi(item.c_str());
                if (id >= 0 && id < GGML_MAX_N_THREADS) { p.cpumask[id] = true; any = true; }
            }
            if (!any) memset(p.cpumask, 0, sizeof(p.cpumask));
        }
        // Always pass an explicit mask: ggml pins the calling thread when a mask
        // is set, so an empty mask after a narrow one would leave it pinned.
        bool any_set = false;
        for (int i = 0; i < GGML_MAX_N_THREADS; i++) any_set |= p.cpumask[i];
        if (!any_set) {
            long n_cpu = sysconf(_SC_NPROCESSORS_CONF);
            for (long i = 0; i < n_cpu && i < GGML_MAX_N_THREADS; i++) p.cpumask[i] = true;
        }
        p.strict_cpu = false;  // threads float inside the mask
        g.tp = g.tp_new(&p);
        if (g.tp) llama_attach_threadpool(g.ctx, g.tp, g.tp);
    }
    llama_set_n_threads(g.ctx, n_threads, n_threads);
    return true;
}

int decode_tokens(const std::vector<llama_token> &toks, int start, int pos0, bool want_last_logit) {
    common_batch batch(g.ctx);
    for (int i = start; i < (int) toks.size(); i += g.n_batch) {
        if (g_cancel.load()) return -2;
        int n = std::min(g.n_batch, (int) toks.size() - i);
        batch.clear();
        for (int j = 0; j < n; j++) {
            bool last = want_last_logit && (i + j == (int) toks.size() - 1);
            batch.add(toks[i + j], pos0 + (i - start) + j, 0, last);
        }
        int rc = llama_process(g.ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get());
        if (rc != 0) return rc;
    }
    return 0;
}

std::string format_prompt(const std::vector<common_chat_msg> &msgs, bool thinking,
                          std::vector<std::string> &stops) {
    common_chat_templates_inputs in;
    in.messages = msgs;
    in.add_generation_prompt = true;
    in.enable_thinking = thinking;
    in.chat_template_kwargs["enable_thinking"] = thinking ? "true" : "false";
    try {
        in.use_jinja = true;
        auto p = common_chat_templates_apply(g.tmpls.get(), in);
        stops = p.additional_stops;
        return p.prompt.str();
    } catch (const std::exception &e) {
        LOGW("jinja template failed (%s), using legacy template", e.what());
    }
    in.use_jinja = false;
    auto p = common_chat_templates_apply(g.tmpls.get(), in);
    stops = p.additional_stops;
    return p.prompt.str();
}


// ---------------------------------------------------------------------------
// Expert streaming for mixture-of-experts models (Magnitude's tiering idea,
// with RAM as the fast tier and flash storage as the slow one).
//
// The model file stays memory-mapped, so experts not in RAM are paged in from
// storage when used. On top of that:
//  * expert byte ranges get MADV_RANDOM, so a page fault reads only the expert
//    it needs instead of a large sequential readahead window;
//  * an eval callback sees which experts each layer's router picks, as soon
//    as it picks them, and issues MADV_WILLNEED for all of them at once (many
//    reads in flight instead of one page fault at a time);
//  * a predictor learns which experts follow which (layer L -> L+1, L+2) and
//    which experts the previous token used, and prefetches the likely ones
//    for the next layers before the router gets there;
//  * mincore() measures how often a used expert was already in RAM.
// ---------------------------------------------------------------------------
struct ExpertSlice { size_t off; size_t stride; };   // file offset of expert 0, bytes per expert

struct Experts {
    bool active = false;
    bool prefetch = true;
    int n_layer = 0, n_expert = 0, n_used = 0;
    struct Frag { size_t off, len; char *addr; };
    std::vector<Frag> frags;               // where the model file is mapped: file offset -> address
    char *at(size_t off, size_t len) const {
        for (auto &f : frags) if (off >= f.off && off + len <= f.off + f.len) return f.addr + (off - f.off);
        return nullptr;
    }
    size_t page = 4096;
    std::vector<std::vector<ExpertSlice>> slices;   // [layer] -> gate/up/down(/gate_up)
    std::vector<uint16_t> co1, co2;        // co-activation counts L->L+1, L->L+2: [L][i][j]
    std::vector<std::vector<int>> last;    // previous decode token's experts per layer
    std::vector<std::vector<int>> predicted;  // predicted set per layer for the current token
    std::vector<std::vector<int>> cur;        // this step's experts per layer
    // stats
    uint64_t tokens = 0, used = 0, resident = 0, pred_made = 0, pred_right = 0, advised_bytes = 0;

    void reset_stats() { tokens = used = resident = pred_made = pred_right = advised_bytes = 0; }

    uint16_t &c1(int L, int i, int j) { return co1[((size_t) L * n_expert + i) * n_expert + j]; }
    uint16_t &c2(int L, int i, int j) { return co2[((size_t) L * n_expert + i) * n_expert + j]; }

    void advise(int L, int e, int advice) {
        for (auto &sl : slices[L]) {
            size_t beg = sl.off + (size_t) e * sl.stride, end = beg + sl.stride;
            beg &= ~(page - 1);
            end = (end + page - 1) & ~(page - 1);
            char *a = at(beg, end - beg);
            if (!a) continue;
            madvise(a, end - beg, advice);
            if (advice == MADV_WILLNEED) advised_bytes += end - beg;
        }
    }

    // fraction of this expert's pages already in RAM (0..1)
    double resident_frac(int L, int e) {
        size_t pages = 0, in = 0;
        std::vector<unsigned char> vec;
        for (auto &sl : slices[L]) {
            size_t beg = (sl.off + (size_t) e * sl.stride) & ~(page - 1);
            size_t end = (sl.off + (size_t) (e + 1) * sl.stride + page - 1) & ~(page - 1);
            size_t n = (end - beg) / page;
            vec.resize(n);
            char *a = at(beg, end - beg);
            if (!a || mincore(a, end - beg, vec.data()) != 0) return 1.0;
            for (auto v : vec) in += v & 1;
            pages += n;
        }
        return pages ? (double) in / pages : 1.0;
    }

    void prefetch_ranked(int L, const std::vector<double> &score, int k) {
        std::vector<int> idx(n_expert);
        for (int i = 0; i < n_expert; i++) idx[i] = i;
        std::partial_sort(idx.begin(), idx.begin() + std::min(k, n_expert), idx.end(),
                          [&](int a, int b) { return score[a] > score[b]; });
        auto &pr = predicted[L];
        for (int i = 0; i < std::min(k, n_expert); i++) {
            if (score[idx[i]] <= 0) break;
            if (std::find(pr.begin(), pr.end(), idx[i]) != pr.end()) continue;
            pr.push_back(idx[i]);
            advise(L, idx[i], MADV_WILLNEED);
        }
    }

    // called with the router's choice for layer L (decode: one token)
    void on_route(int L, const int32_t *ids, int n_tok) {
        if (L < 0 || L >= n_layer) return;
        std::vector<int> sel;
        for (int t = 0; t < n_tok; t++)
            for (int k = 0; k < n_used; k++) {
                int e = ids[t * n_used + k];
                if (e >= 0 && e < n_expert && std::find(sel.begin(), sel.end(), e) == sel.end()) sel.push_back(e);
            }
        const bool decode = n_tok == 1;
        if (decode) {
            if (L == 0) { tokens++; for (auto &p : predicted) p.clear(); }
            // how many of the chosen experts were already in RAM, and how many we predicted
            for (int e : sel) {
                used++;
                resident += resident_frac(L, e) > 0.95 ? 1 : 0;
                if (std::find(predicted[L].begin(), predicted[L].end(), e) != predicted[L].end()) pred_right++;
            }
        }
        // demand: start every chosen expert's read now, in parallel
        if (prefetch) for (int e : sel) advise(L, e, MADV_WILLNEED);
        // learn co-activations (saturating)
        cur[L] = sel;
        if (L >= 1) for (int i : cur[L - 1]) for (int j : sel) if (c1(L - 1, i, j) < 65000) c1(L - 1, i, j)++;
        if (L >= 2) for (int i : cur[L - 2]) for (int j : sel) if (c2(L - 2, i, j) < 65000) c2(L - 2, i, j)++;
        if (!decode || !prefetch) { if (decode) last[L] = sel; return; }
        // predict the next two layers: co-activation + what the last token used there
        for (int d = 1; d <= 2 && L + d < n_layer; d++) {
            std::vector<double> score(n_expert, 0.0);
            for (int i : sel) {
                double tot = 0;
                for (int j = 0; j < n_expert; j++) tot += d == 1 ? c1(L, i, j) : c2(L, i, j);
                if (tot <= 0) continue;
                for (int j = 0; j < n_expert; j++) score[j] += (d == 1 ? c1(L, i, j) : c2(L, i, j)) / tot;
            }
            for (int j : last[L + d]) score[j] += 0.5 * sel.size() / n_used;   // temporal reuse
            int k = d == 1 ? n_used + n_used / 2 : n_used;
            size_t before = predicted[L + d].size();
            prefetch_ranked(L + d, score, k);
            pred_made += predicted[L + d].size() - before;
        }
        last[L] = sel;
    }
};

Experts g_experts;

bool experts_cb(struct ggml_tensor *t, bool ask, void *) {
    static const char pfx[] = "ffn_moe_topk-";
    if (strncmp(t->name, pfx, sizeof(pfx) - 1) != 0) return ask ? false : true;
    if (ask) return true;
    if (t->type != GGML_TYPE_I32 || !t->data) return true;
    int L = atoi(t->name + sizeof(pfx) - 1);
    int n_tok = (int) t->ne[1];
    g_experts.on_route(L, (const int32_t *) t->data, n_tok);
    return true;
}

// Find the model's expert tensors in the file and the file's mapping in memory.
void experts_setup(const std::string &path) {
    Experts &x = g_experts;
    x = Experts();
    ggml_context *meta = nullptr;
    gguf_init_params ip = {true, &meta};
    gguf_context *gg = gguf_init_from_file(path.c_str(), ip);
    if (!gg) return;
    const size_t data_off = gguf_get_data_offset(gg);
    std::unordered_map<int, std::vector<ExpertSlice>> by_layer;
    int n_expert = 0, n_layer = 0;
    for (int64_t i = 0; i < gguf_get_n_tensors(gg); i++) {
        std::string name = gguf_get_tensor_name(gg, i);
        if (name.rfind("blk.", 0) != 0 || name.find("_exps.weight") == std::string::npos) continue;
        int L = atoi(name.c_str() + 4);
        ggml_tensor *tt = ggml_get_tensor(meta, name.c_str());
        if (!tt || tt->ne[2] < 2) continue;
        n_expert = (int) tt->ne[2];
        n_layer = std::max(n_layer, L + 1);
        by_layer[L].push_back({data_off + gguf_get_tensor_offset(gg, i), (size_t) tt->nb[2]});
    }
    // experts used per token
    int n_used = 0;
    static const std::string suffix = "expert_used_count";
    for (int64_t k = 0; k < gguf_get_n_kv(gg); k++) {
        std::string key = gguf_get_key(gg, k);
        if (key.size() >= suffix.size() && key.compare(key.size() - suffix.size(), suffix.size(), suffix) == 0 &&
            gguf_get_kv_type(gg, k) == GGUF_TYPE_UINT32)
            n_used = (int) gguf_get_val_u32(gg, k);
    }
    gguf_free(gg);
    if (meta) ggml_free(meta);
    if (n_expert < 2 || n_layer == 0 || n_used == 0) {
        if (n_expert >= 2) LOGW("experts: found %d experts but no expert_used_count", n_expert);
        return;
    }

    // mapping of the model file (llama.cpp maps the whole file once)
    char real[4096];
    std::string rp = realpath(path.c_str(), real) ? std::string(real) : path;
    std::ifstream maps("/proc/self/maps");
    std::string line;
    std::vector<Experts::Frag> frags;
    while (std::getline(maps, line)) {
        if (line.size() < rp.size() || line.compare(line.size() - rp.size(), rp.size(), rp) != 0) continue;
        unsigned long lo, hi, off;
        if (sscanf(line.c_str(), "%lx-%lx %*s %lx", &lo, &hi, &off) == 3)
            frags.push_back({(size_t) off, (size_t) (hi - lo), (char *) lo});
    }
    if (frags.empty()) {
        LOGW("experts: model mapping not found (mmap off?) for %s", rp.c_str());
        std::ifstream m2("/proc/self/maps");
        while (std::getline(m2, line)) if (line.find(".gguf") != std::string::npos) LOGW("maps: %s", line.c_str());
        return;
    }

    x.n_layer = n_layer; x.n_expert = n_expert; x.n_used = n_used; x.frags = frags;
    x.page = (size_t) sysconf(_SC_PAGESIZE);
    x.slices.assign(n_layer, {});
    for (auto &kv : by_layer) x.slices[kv.first] = kv.second;
    x.co1.assign((size_t) n_layer * n_expert * n_expert, 0);
    x.co2.assign((size_t) n_layer * n_expert * n_expert, 0);
    x.last.assign(n_layer, {});
    x.predicted.assign(n_layer, {});
    x.cur.assign(n_layer, {});
    // no readahead beyond the expert a fault needs
    for (int L = 0; L < n_layer; L++)
        for (auto &sl : x.slices[L]) {
            size_t beg = sl.off & ~(x.page - 1);
            size_t end = (sl.off + sl.stride * n_expert + x.page - 1) & ~(x.page - 1);
            if (char *a = x.at(beg, end - beg)) madvise(a, end - beg, MADV_RANDOM);
        }
    x.active = true;
    LOGI("experts: %d layers x %d experts, %d used per token", n_layer, n_expert, n_used);
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL JNI_FN(init)(JNIEnv *env, jclass, jstring jlibdir) {
    std::lock_guard<std::mutex> lk(g.mu);
    static bool done = false;
    if (done) return;
    std::string dir = jstr(env, jlibdir);
    install_crash_handlers();
    llama_log_set([](ggml_log_level level, const char *text, void *) {
        if (level == GGML_LOG_LEVEL_WARN || level == GGML_LOG_LEVEL_ERROR) LOGW("%s", text);
        if (level == GGML_LOG_LEVEL_ERROR && text) {
            g_last_log_error = text;
            while (!g_last_log_error.empty() && (g_last_log_error.back() == '\n' || g_last_log_error.back() == ' '))
                g_last_log_error.pop_back();
        }
    }, nullptr);
    if (!dir.empty()) ggml_backend_load_all_from_path(dir.c_str());
    else ggml_backend_load_all();
    llama_backend_init();
    ggml_backend_reg_t cpu = ggml_backend_reg_by_name("CPU");
    if (cpu) {
        g.tp_new = (tp_new_fn *) ggml_backend_reg_get_proc_address(cpu, "ggml_threadpool_new");
        g.tp_free = (tp_free_fn *) ggml_backend_reg_get_proc_address(cpu, "ggml_threadpool_free");
    }
    done = true;
    LOGI("backend ready; %d devices; threadpool api %s", (int) ggml_backend_dev_count(), g.tp_new ? "yes" : "no");
}

JNIEXPORT jstring JNICALL JNI_FN(systemInfo)(JNIEnv *env, jclass) {
    return to_jstring(env, llama_print_system_info());
}

JNIEXPORT jboolean JNICALL JNI_FN(loadModel)(JNIEnv *env, jclass, jstring jpath, jboolean use_mmap, jboolean repack) {
    std::lock_guard<std::mutex> lk(g.mu);
    set_phase("loading model (mmap=%d, repack=%d)", (int) use_mmap, (int) repack);
    free_context();
    g.tmpls.reset();
    if (g_emb.self) free_embedder();
    if (g.model) { llama_model_free(g.model); g.model = nullptr; }
    std::string path = jstr(env, jpath);
    if (ggml_backend_dev_count() == 0) {
        g.last_error = "Engine problem: no CPU backend was found in the app's library folder";
        return JNI_FALSE;
    }
    g_last_log_error.clear();
    auto mp = llama_model_default_params();
    mp.load_mode = use_mmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    // repacking speeds up ARM kernels but copies weights out of the mmap
    mp.use_extra_bufts = repack;
    mp.n_gpu_layers = 0;
    g.model = llama_model_load_from_file(path.c_str(), mp);
    if (!g.model) {
        g.last_error = "Could not load model (file damaged or format not supported)";
        if (!g_last_log_error.empty()) g.last_error += ": " + g_last_log_error;
        return JNI_FALSE;
    }
    g.tmpls = common_chat_templates_init(g.model, "");
    if (use_mmap) experts_setup(path);
    else g_experts = Experts();
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL JNI_FN(modelInfo)(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (!g.model) return to_jstring(env, "{}");
    char desc[256];
    llama_model_desc(g.model, desc, sizeof desc);
    int n_layer = llama_model_n_layer(g.model);
    int n_embd = llama_model_n_embd(g.model);
    int n_head = llama_model_n_head(g.model);
    int n_head_kv = llama_model_n_head_kv(g.model);
    double kv_per_tok = n_head > 0 ? 2.0 * n_layer * ((double) n_embd / n_head) * n_head_kv * 2.0 : 0;
    std::ostringstream o;
    o << "{\"desc\":\"" << json_escape(desc) << "\""
      << ",\"size_bytes\":" << llama_model_size(g.model)
      << ",\"n_params\":" << llama_model_n_params(g.model)
      << ",\"n_ctx_train\":" << llama_model_n_ctx_train(g.model)
      << ",\"n_layer\":" << n_layer
      << ",\"kv_bytes_per_token\":" << (long long) kv_per_tok
      << ",\"has_template\":" << (common_chat_templates_was_explicit(g.tmpls.get()) ? "true" : "false")
      << "}";
    return to_jstring(env, o.str());
}

JNIEXPORT jboolean JNICALL JNI_FN(createContext)(JNIEnv *env, jclass, jint n_ctx, jint n_batch,
                                                 jint n_threads, jstring jcpus, jint poll) {
    std::lock_guard<std::mutex> lk(g.mu);
    set_phase("creating context (n_ctx=%d, n_batch=%d, threads=%d)", (int) n_ctx, (int) n_batch, (int) n_threads);
    if (!g.model) { g.last_error = "No model loaded"; return JNI_FALSE; }
    free_context();
    auto cp = llama_context_default_params();
    cp.n_ctx = n_ctx;
    cp.n_batch = n_batch;
    cp.n_ubatch = n_batch;
    cp.n_seq_max = 1;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    cp.no_perf = false;
    if (g_experts.active) { cp.cb_eval = experts_cb; cp.cb_eval_user_data = nullptr; }
    g.ctx = llama_init_from_model(g.model, cp);
    if (!g.ctx) { g.last_error = "Not enough memory for this context size"; return JNI_FALSE; }
    g.n_ctx = (int) llama_n_ctx(g.ctx);
    g.n_batch = n_batch;
    set_threads_locked(n_threads, jstr(env, jcpus), poll);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL JNI_FN(setCrashFile)(JNIEnv *env, jclass, jstring jpath) {
    std::string p = jstr(env, jpath);
    snprintf(g_crash_path, sizeof g_crash_path, "%s", p.c_str());
}

JNIEXPORT void JNICALL JNI_FN(setPhase)(JNIEnv *env, jclass, jstring jphase) {
    std::string p = jstr(env, jphase);
    set_phase("%s", p.c_str());
}

JNIEXPORT jboolean JNICALL JNI_FN(setThreads)(JNIEnv *env, jclass, jint n_threads, jstring jcpus, jint poll) {
    std::lock_guard<std::mutex> lk(g.mu);
    return set_threads_locked(n_threads, jstr(env, jcpus), poll) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(cancel)(JNIEnv *, jclass) { g_cancel.store(true); }

JNIEXPORT void JNICALL JNI_FN(setExpertPrefetch)(JNIEnv *, jclass, jboolean on) {
    std::lock_guard<std::mutex> lk(g.mu);
    g_experts.prefetch = on;
}

// {"moe":bool,"layers":..,"experts":..,"used_per_token":..,"tokens":..,"ram_hit":0..1,
//  "predicted":..,"prediction_hit":0..1,"advised_mb":..}
JNIEXPORT jstring JNICALL JNI_FN(expertStats)(JNIEnv *env, jclass, jboolean reset) {
    std::lock_guard<std::mutex> lk(g.mu);
    auto &x = g_experts;
    std::ostringstream o;
    o << "{\"moe\":" << (x.active ? "true" : "false");
    if (x.active) {
        o << ",\"layers\":" << x.n_layer << ",\"experts\":" << x.n_expert << ",\"used_per_token\":" << x.n_used
          << ",\"prefetch\":" << (x.prefetch ? "true" : "false")
          << ",\"tokens\":" << x.tokens << ",\"lookups\":" << x.used
          << ",\"ram_hit\":" << (x.used ? (double) x.resident / x.used : 0)
          << ",\"predicted\":" << x.pred_made
          << ",\"prediction_hit\":" << (x.used ? (double) x.pred_right / x.used : 0)
          << ",\"advised_mb\":" << x.advised_bytes / 1e6;
    }
    o << "}";
    if (reset) x.reset_stats();
    return to_jstring(env, o.str());
}

JNIEXPORT jstring JNICALL JNI_FN(lastError)(JNIEnv *env, jclass) { return to_jstring(env, g.last_error); }

JNIEXPORT void JNICALL JNI_FN(unload)(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    free_context();
    g.tmpls.reset();
    if (g_emb.self) free_embedder();
    if (g.model) { llama_model_free(g.model); g.model = nullptr; }
}

// path empty = use the loaded chat model (mean pooling). Returns false + lastError on failure.
JNIEXPORT jboolean JNICALL JNI_FN(embedLoad)(JNIEnv *env, jclass, jstring jpath, jint n_threads) {
    std::lock_guard<std::mutex> lk(g.mu);
    set_phase("loading embedding model");
    free_embedder();
    std::string path = jstr(env, jpath);
    if (path.empty()) {
        if (!g.model) { g.last_error = "Load a chat model first"; return JNI_FALSE; }
        g_emb.model = g.model;
        g_emb.self = true;
    } else {
        auto mp = llama_model_default_params();
        g_last_log_error.clear();
        g_emb.model = llama_model_load_from_file(path.c_str(), mp);
        if (!g_emb.model) {
            g.last_error = "Could not load the embedding model" + (g_last_log_error.empty() ? std::string() : ": " + g_last_log_error);
            return JNI_FALSE;
        }
    }
    auto cp = llama_context_default_params();
    int train = llama_model_n_ctx_train(g_emb.model);
    int per_seq = std::min(512, train > 0 ? train : 512);
    // Dedicated embedding models are small: embed several passages per pass.
    // The chat model would need a big KV cache for that, so it does one at a time.
    int seqs = g_emb.self ? 1 : 8;
    cp.n_ctx = per_seq * (g_emb.self ? 1 : 4);
    cp.n_batch = cp.n_ctx;
    cp.n_ubatch = cp.n_ctx;
    cp.n_seq_max = seqs;
    cp.kv_unified = true;
    cp.embeddings = true;
    cp.pooling_type = g_emb.self ? LLAMA_POOLING_TYPE_MEAN : LLAMA_POOLING_TYPE_UNSPECIFIED;
    int nt = std::max(1, std::min(4, (int) n_threads));
    cp.n_threads = nt;
    cp.n_threads_batch = nt;
    g_emb.ctx = llama_init_from_model(g_emb.model, cp);
    if (!g_emb.ctx) { g.last_error = "Could not create the embedding context"; free_embedder(); return JNI_FALSE; }
    if (llama_pooling_type(g_emb.ctx) == LLAMA_POOLING_TYPE_NONE) {
        g.last_error = "This model has no pooling; it cannot make sentence embeddings";
        free_embedder();
        return JNI_FALSE;
    }
    g_emb.n_embd = llama_model_n_embd_out(g_emb.model);
    g_emb.n_ctx = (int) llama_n_ctx(g_emb.ctx);
    g_emb.per_seq = std::min(per_seq, g_emb.n_ctx);
    g_emb.seq_max = seqs;
    char buf[256];
    llama_model_desc(g_emb.model, buf, sizeof buf);
    g_emb.desc = buf;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL JNI_FN(embedUnload)(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    free_embedder();
}

JNIEXPORT jint JNICALL JNI_FN(embedDim)(JNIEnv *, jclass) { return g_emb.n_embd; }

// One text -> L2-normalised vector (null on failure). Long texts are cut to the context.
JNIEXPORT jfloatArray JNICALL JNI_FN(embed)(JNIEnv *env, jclass, jstring jtext) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (!g_emb.ctx) return nullptr;
    set_phase("embedding text");
    std::string text = jstr(env, jtext);
    std::vector<llama_token> toks = common_tokenize(g_emb.ctx, text, true, true);
    if ((int) toks.size() > g_emb.per_seq) {
        // keep the final special token (e.g. [SEP]) of encoder models
        llama_token last = toks.back();
        toks.resize(g_emb.per_seq);
        if (!g_emb.self) toks.back() = last;
    }
    if (toks.empty()) return nullptr;
    llama_memory_clear(llama_get_memory(g_emb.ctx), true);
    common_batch batch(g_emb.ctx);
    for (size_t i = 0; i < toks.size(); i++) batch.add(toks[i], (llama_pos) i, 0, true);
    if (llama_process(g_emb.ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) < 0) return nullptr;
    const float *e = llama_get_embeddings_seq(g_emb.ctx, 0);
    if (!e) return nullptr;
    std::vector<float> out(g_emb.n_embd);
    common_embd_normalize(e, out.data(), g_emb.n_embd, 2);
    jfloatArray arr = env->NewFloatArray(g_emb.n_embd);
    env->SetFloatArrayRegion(arr, 0, g_emb.n_embd, out.data());
    return arr;
}

// Many texts -> one flat array of L2-normalised vectors (n * dim), several per pass.
// Returns null on failure.
JNIEXPORT jfloatArray JNICALL JNI_FN(embedBatch)(JNIEnv *env, jclass, jobjectArray jtexts) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (!g_emb.ctx) return nullptr;
    set_phase("embedding passages");
    g_cancel.store(false);
    const int n = env->GetArrayLength(jtexts);
    const int dim = g_emb.n_embd;
    std::vector<std::vector<llama_token>> toks(n);
    for (int i = 0; i < n; i++) {
        auto js = (jstring) env->GetObjectArrayElement(jtexts, i);
        toks[i] = common_tokenize(g_emb.ctx, jstr(env, js), true, true);
        env->DeleteLocalRef(js);
        if ((int) toks[i].size() > g_emb.per_seq) {
            llama_token last = toks[i].back();
            toks[i].resize(g_emb.per_seq);
            if (!g_emb.self) toks[i].back() = last;
        }
        if (toks[i].empty()) toks[i].push_back(0);
    }
    std::vector<float> out((size_t) n * dim, 0.0f);
    int i = 0;
    while (i < n) {
        if (g_cancel.load()) return nullptr;
        // pack whole texts until the batch or the sequence slots are full
        int j = i, used = 0;
        while (j < n && j - i < g_emb.seq_max && used + (int) toks[j].size() <= g_emb.n_ctx) { used += (int) toks[j].size(); j++; }
        if (j == i) j = i + 1;  // single text longer than the batch: already truncated, so it fits
        llama_memory_clear(llama_get_memory(g_emb.ctx), true);
        common_batch batch(g_emb.ctx);
        for (int k = i; k < j; k++)
            for (size_t t = 0; t < toks[k].size(); t++) batch.add(toks[k][t], (llama_pos) t, k - i, true);
        if (llama_process(g_emb.ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) < 0) return nullptr;
        for (int k = i; k < j; k++) {
            const float *e = llama_get_embeddings_seq(g_emb.ctx, k - i);
            if (!e) return nullptr;
            common_embd_normalize(e, out.data() + (size_t) k * dim, dim, 2);
        }
        i = j;
    }
    jfloatArray arr = env->NewFloatArray((jsize) out.size());
    env->SetFloatArrayRegion(arr, 0, (jsize) out.size(), out.data());
    return arr;
}

// Count tokens with the chat model's tokenizer (to fit book passages in the context).
JNIEXPORT jint JNICALL JNI_FN(countTokens)(JNIEnv *env, jclass, jstring jtext) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (!g.model) return -1;
    std::string text = jstr(env, jtext);
    const llama_vocab *vocab = llama_model_get_vocab(g.model);
    int n = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, false, true);
    return n;
}

JNIEXPORT void JNICALL JNI_FN(clearCache)(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (g.ctx) llama_memory_clear(llama_get_memory(g.ctx), true);
    g.cached.clear();
}

// llama-bench style speed test on the current context.
// Returns {"pp_tps":..,"pp_sd":..,"tg_tps":..,"tg_sd":..}
JNIEXPORT jstring JNICALL JNI_FN(bench)(JNIEnv *env, jclass, jint pp, jint tg, jint reps) {
    std::lock_guard<std::mutex> lk(g.mu);
    set_phase("speed test, %d threads, cores %s", g.n_threads, g.cpus.empty() ? "any" : g.cpus.c_str());
    g_cancel.store(false);
    if (!g.ctx) return to_jstring(env, "{\"error\":\"no context\"}");
    const llama_vocab *vocab = llama_model_get_vocab(g.model);
    const int n_vocab = llama_vocab_n_tokens(vocab);
    auto *mem = llama_get_memory(g.ctx);
    pp = std::min<int>(pp, g.n_ctx - 1);
    tg = std::min<int>(tg, g.n_ctx - 1);
    std::vector<double> pps, tgs;
    std::vector<llama_token> toks(pp);
    unsigned seed = 1234;
    // warm-up: one tiny decode so first-run page faults don't count
    {
        llama_memory_clear(mem, true);
        std::vector<llama_token> w = {llama_vocab_bos(vocab) >= 0 ? llama_vocab_bos(vocab) : 0};
        decode_tokens(w, 0, 0, true);
    }
    for (int r = 0; r < reps && !g_cancel.load(); r++) {
        for (auto &t : toks) { seed = seed * 1103515245 + 12345; t = (llama_token) ((seed >> 8) % n_vocab); }
        if (pp > 0) {
            llama_memory_clear(mem, true);
            double t0 = now_ms();
            if (decode_tokens(toks, 0, 0, true) != 0) break;
            pps.push_back(pp / ((now_ms() - t0) / 1000.0));
        }
        if (tg > 0) {
            llama_memory_clear(mem, true);
            common_batch b(g.ctx);
            double t0 = now_ms();
            bool ok = true;
            for (int i = 0; i < tg && !g_cancel.load(); i++) {
                b.clear();
                b.add(toks.empty() ? 1 : toks[i % toks.size()], i, 0, true);
                if (llama_process(g.ctx, LLAMA_PROCESS_TYPE_DECODE, b.get()) != 0) { ok = false; break; }
            }
            if (!ok) break;
            tgs.push_back(tg / ((now_ms() - t0) / 1000.0));
        }
    }
    llama_memory_clear(mem, true);
    g.cached.clear();
    auto stat = [](const std::vector<double> &v, double &avg, double &sd) {
        avg = 0; sd = 0;
        if (v.empty()) return;
        for (double x : v) avg += x;
        avg /= v.size();
        for (double x : v) sd += (x - avg) * (x - avg);
        sd = v.size() > 1 ? std::sqrt(sd / (v.size() - 1)) : 0;
    };
    double pa, ps, ta, ts;
    stat(pps, pa, ps);
    stat(tgs, ta, ts);
    std::ostringstream o;
    o << "{\"pp_tps\":" << pa << ",\"pp_sd\":" << ps << ",\"tg_tps\":" << ta << ",\"tg_sd\":" << ts
      << ",\"cancelled\":" << (g_cancel.load() ? "true" : "false") << "}";
    return to_jstring(env, o.str());
}

// Chat completion with KV-cache prefix reuse.
// callback: object with `boolean onToken(String piece)`; return false to stop.
// Returns a JSON object with timing stats.
JNIEXPORT jstring JNICALL JNI_FN(chat)(JNIEnv *env, jclass, jobjectArray jroles, jobjectArray jcontents,
                                       jint max_tokens, jfloat temp, jfloat top_p, jint top_k,
                                       jint seed, jboolean thinking, jobject callback) {
    std::lock_guard<std::mutex> lk(g.mu);
    set_phase("answering, %d threads, cores %s", g.n_threads, g.cpus.empty() ? "any" : g.cpus.c_str());
    g_cancel.store(false);
    if (!g.ctx) return to_jstring(env, "{\"error\":\"No model loaded\",\"finish\":\"error\"}");
    const double t_start = now_ms();

    std::vector<common_chat_msg> msgs;
    jsize n = env->GetArrayLength(jroles);
    for (jsize i = 0; i < n; i++) {
        common_chat_msg m;
        auto r = (jstring) env->GetObjectArrayElement(jroles, i);
        auto c = (jstring) env->GetObjectArrayElement(jcontents, i);
        m.role = jstr(env, r);
        m.content = jstr(env, c);
        env->DeleteLocalRef(r);
        env->DeleteLocalRef(c);
        msgs.push_back(std::move(m));
    }

    // Format + tokenize; drop the oldest turns until the prompt leaves room to answer.
    std::vector<std::string> stops;
    std::vector<llama_token> toks;
    int dropped = 0;
    const int reserve = std::min<int>(std::max<int>(max_tokens, 64), g.n_ctx / 2);
    while (true) {
        std::string prompt;
        try {
            prompt = format_prompt(msgs, thinking, stops);
        } catch (const std::exception &e) {
            g.last_error = std::string("chat template error: ") + e.what();
            return to_jstring(env, "{\"error\":\"" + json_escape(g.last_error) + "\",\"finish\":\"error\"}");
        }
        toks = common_tokenize(g.ctx, prompt, true, true);
        if ((int) toks.size() + reserve <= g.n_ctx) break;
        size_t first = (!msgs.empty() && msgs[0].role == "system") ? 1 : 0;
        if (msgs.size() <= first + 1) {
            // a single message that is too long: keep its tail
            int keep = std::max(16, g.n_ctx - reserve);
            toks.erase(toks.begin(), toks.end() - std::min<int>(keep, (int) toks.size()));
            break;
        }
        msgs.erase(msgs.begin() + first);
        dropped++;
    }

    // Reuse the KV cache for the shared prefix.
    auto *mem = llama_get_memory(g.ctx);
    size_t n_past = 0;
    while (n_past < g.cached.size() && n_past < toks.size() && g.cached[n_past] == toks[n_past]) n_past++;
    if (n_past == toks.size() && n_past > 0) n_past--;  // need logits for the last prompt token
    if (!llama_memory_seq_rm(mem, 0, (llama_pos) n_past, -1)) {
        llama_memory_clear(mem, true);
        n_past = 0;
    }
    g.cached.assign(toks.begin(), toks.begin() + n_past);

    const double t_pf0 = now_ms();
    int rc = decode_tokens(toks, (int) n_past, (int) n_past, true);
    if (rc != 0) {
        llama_memory_clear(mem, true);
        g.cached.clear();
        bool cancelled = rc == -2;
        return to_jstring(env, std::string("{\"error\":\"") + (cancelled ? "cancelled" : "decode failed") +
                                   "\",\"finish\":\"" + (cancelled ? "cancelled" : "error") + "\"}");
    }
    g.cached = toks;
    const double prefill_ms = now_ms() - t_pf0;
    const int n_prompt_eval = (int) (toks.size() - n_past);

    common_params_sampling sp;
    sp.temp = temp;
    sp.top_p = top_p;
    sp.top_k = top_k;
    sp.seed = seed < 0 ? LLAMA_DEFAULT_SEED : (uint32_t) seed;
    common_sampler *smpl = common_sampler_init(g.model, sp);

    jclass cbcls = callback ? env->GetObjectClass(callback) : nullptr;
    jmethodID onToken = cbcls ? env->GetMethodID(cbcls, "onToken", "(Ljava/lang/String;)Z") : nullptr;

    const llama_vocab *vocab = llama_model_get_vocab(g.model);
    std::string pending, all;
    std::string finish = "length";
    double t_first = -1;
    int n_gen = 0;
    const double t_dec0 = now_ms();
    int limit = std::min<int>(max_tokens, g.n_ctx - (int) toks.size() - 1);
    common_batch batch(g.ctx);

    for (int i = 0; i < limit; i++) {
        if (g_cancel.load()) { finish = "cancelled"; break; }
        llama_token id = common_sampler_sample(smpl, g.ctx, -1);
        common_sampler_accept(smpl, id, true);
        if (llama_vocab_is_eog(vocab, id)) { finish = "stop"; break; }
        n_gen++;
        std::string piece = common_token_to_piece(g.ctx, id, false);
        pending += piece;
        all += piece;

        bool stop_hit = false;
        for (auto &s : stops) {
            if (!s.empty() && all.size() >= s.size() && all.compare(all.size() - s.size(), s.size(), s) == 0) {
                stop_hit = true;
                size_t cut = std::min(pending.size(), s.size());
                pending.erase(pending.size() - cut);
                break;
            }
        }
        size_t ok = utf8_complete_prefix(pending);
        if (ok > 0 && onToken) {
            if (t_first < 0) t_first = now_ms();
            jstring js = to_jstring(env, pending.substr(0, ok));
            jboolean go = env->CallBooleanMethod(callback, onToken, js);
            env->DeleteLocalRef(js);
            if (env->ExceptionCheck()) { env->ExceptionClear(); go = JNI_FALSE; }
            pending.erase(0, ok);
            if (!go) { finish = "cancelled"; break; }
        }
        if (stop_hit) { finish = "stop"; break; }

        batch.clear();
        batch.add(id, (llama_pos) g.cached.size(), 0, true);
        if (llama_process(g.ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) { finish = "error"; break; }
        g.cached.push_back(id);
    }
    if (!pending.empty() && onToken && finish != "cancelled") {
        jstring js = to_jstring(env, pending);
        env->CallBooleanMethod(callback, onToken, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    common_sampler_free(smpl);
    const double decode_ms = now_ms() - t_dec0;

    std::ostringstream o;
    o << "{\"prompt_tokens\":" << toks.size()
      << ",\"cached_tokens\":" << n_past
      << ",\"prefill_tokens\":" << n_prompt_eval
      << ",\"prefill_ms\":" << prefill_ms
      << ",\"gen_tokens\":" << n_gen
      << ",\"decode_ms\":" << decode_ms
      << ",\"ttft_ms\":" << (t_first < 0 ? -1 : t_first - t_start)
      << ",\"dropped_messages\":" << dropped
      << ",\"n_ctx\":" << g.n_ctx
      << ",\"finish\":\"" << finish << "\"}";
    return to_jstring(env, o.str());
}

// ---------------------------------------------------------------------------
// Device profiling (before any model is downloaded), like Magnitude's
// hardware assessment: RAM read bandwidth and storage read speed.
// ---------------------------------------------------------------------------

// Multi-threaded read bandwidth over a buffer bigger than the caches (GB/s).
JNIEXPORT jdouble JNICALL JNI_FN(memBandwidth)(JNIEnv *, jclass, jint mb, jint threads) {
    size_t n = (size_t) mb << 20;
    uint64_t *buf = nullptr;
    if (posix_memalign((void **) &buf, 4096, n) != 0 || !buf) return 0;
    memset(buf, 1, n);
    const size_t words = n / 8;
    if (threads < 1) threads = 1;
    double best = 0;
    for (int rep = 0; rep < 4; rep++) {
        std::vector<std::thread> ts;
        std::vector<uint64_t> sums(threads);
        double t0 = now_ms();
        for (int t = 0; t < threads; t++) {
            ts.emplace_back([&, t] {
                size_t a = words * t / threads, b = words * (t + 1) / threads;
                uint64_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
                for (size_t i = a; i + 4 <= b; i += 4) { s0 += buf[i]; s1 += buf[i + 1]; s2 += buf[i + 2]; s3 += buf[i + 3]; }
                sums[t] = s0 + s1 + s2 + s3;
            });
        }
        for (auto &th : ts) th.join();
        double sec = (now_ms() - t0) / 1000.0;
        volatile uint64_t sink = 0;
        for (auto v : sums) sink += v;
        (void) sink;
        if (sec > 0) best = std::max(best, (double) n / sec / 1e9);
    }
    free(buf);
    return best;
}

static double read_blocks(int fd, void *buf, size_t block, const std::vector<off_t> &offs) {
    double t0 = now_ms();
    size_t total = 0;
    for (off_t o : offs) {
        ssize_t r = pread(fd, buf, block, o);
        if (r <= 0) return -1;
        total += (size_t) r;
    }
    double sec = (now_ms() - t0) / 1000.0;
    return sec > 0 ? total / sec / 1e6 : -1;  // MB/s
}

// Storage read speed with the page cache bypassed (O_DIRECT) where allowed.
// Writes a probe file of `mb` MB in `dir`, measures, deletes it.
// Returns {"seq_mbs":..,"rand1m_mbs":..,"rand256k_mbs":..,"direct":bool}
JNIEXPORT jstring JNICALL JNI_FN(storageBench)(JNIEnv *env, jclass, jstring jdir, jint mb) {
    std::string path = jstr(env, jdir) + "/.adwen_probe";
    const size_t size = (size_t) mb << 20;
    const size_t chunk = 4 << 20;
    void *buf = nullptr;
    if (posix_memalign(&buf, 4096, chunk) != 0 || !buf) return to_jstring(env, "{\"error\":\"no memory\"}");
    {
        int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) { free(buf); return to_jstring(env, "{\"error\":\"cannot write probe file\"}"); }
        std::mt19937_64 rng(42);
        for (size_t i = 0; i < chunk / 8; i++) ((uint64_t *) buf)[i] = rng();  // incompressible
        for (size_t w = 0; w < size; w += chunk) {
            if (write(fd, buf, chunk) != (ssize_t) chunk) { close(fd); unlink(path.c_str()); free(buf);
                return to_jstring(env, "{\"error\":\"not enough storage for the test\"}"); }
        }
        fsync(fd);
        close(fd);
    }
    bool direct = true;
    int fd = open(path.c_str(), O_RDONLY | O_DIRECT);
    if (fd < 0) {
        direct = false;
        fd = open(path.c_str(), O_RDONLY);
        if (fd >= 0) posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    }
    if (fd < 0) { unlink(path.c_str()); free(buf); return to_jstring(env, "{\"error\":\"cannot read probe file\"}"); }
    std::vector<off_t> seq;
    for (size_t o = 0; o + chunk <= size; o += chunk) seq.push_back((off_t) o);
    double seq_mbs = read_blocks(fd, buf, chunk, seq);
    if (!direct) posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    std::mt19937 rng(7);
    auto rand_offs = [&](size_t block, int count) {
        std::vector<off_t> v;
        size_t slots = size / block;
        for (int i = 0; i < count; i++) v.push_back((off_t) ((rng() % slots) * block));
        return v;
    };
    double r1 = read_blocks(fd, buf, 1 << 20, rand_offs(1 << 20, 96));
    if (!direct) posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    double r256 = read_blocks(fd, buf, 256 << 10, rand_offs(256 << 10, 256));
    close(fd);
    unlink(path.c_str());
    free(buf);
    std::ostringstream o;
    o << "{\"seq_mbs\":" << seq_mbs << ",\"rand1m_mbs\":" << r1 << ",\"rand256k_mbs\":" << r256
      << ",\"direct\":" << (direct ? "true" : "false") << ",\"probe_mb\":" << mb << "}";
    return to_jstring(env, o.str());
}

}  // extern "C"
