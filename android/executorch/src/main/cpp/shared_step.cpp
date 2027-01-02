#include "shared_step.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <initializer_list>
#include <stdexcept>
#include <unordered_map>

#include <arm_neon.h>

#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor.h>
#include <executorch/extension/threadpool/threadpool.h>
#include <executorch/runtime/kernel/kernel_includes.h>

#ifdef __ANDROID__
#include <cpuinfo.h>
#include <sched.h>
#ifndef PTHREADPOOL_THREAD_IDS_BELOW_COUNT
#error "Build ExecuTorch with pthreadpool.patch: without it a pool told to use fewer threads skips part of the work."
#endif
#endif

namespace execuserve {
namespace {

using executorch::aten::Tensor;
using executorch::runtime::Error;
using executorch::runtime::KernelRuntimeContext;

void parallel(size_t n, const std::function<void(size_t)>& work) {
  auto* pool = executorch::extension::threadpool::get_threadpool();
  if (pool && n > 1) pool->run(work, n);
  else for (size_t i = 0; i < n; ++i) work(i);
}

int large_cores() {
  // What ExecuTorch starts its pool with, so it is read before anything changes the pool.
  static const int count = static_cast<int>(executorch::extension::threadpool::get_threadpool()->get_thread_count());
  return count;
}

int all_cores() {
#ifdef __ANDROID__
  return static_cast<int>(cpuinfo_get_processors_count());
#else
  return large_cores();
#endif
}

// Nobody chose a number of threads for the pool.
std::atomic<bool> automatic{true};

// Android moves a running app that is not on screen to fewer cores (4 of 8 on a Galaxy S24 Ultra, cpusets "moderate" and
// "abnormal"). Threads beyond them make every operator wait for one that has no core. The pool stays the same object, which
// XNNPACK holds; only how many of its threads work at once changes, between steps.
void set_threads(int tokens) {
#ifdef __ANDROID__
  cpu_set_t cores;
  if (sched_getaffinity(0, sizeof cores, &cores) != 0) return;
  const int allowed = CPU_COUNT(&cores);
  if (pthreadpool_t pool = executorch::extension::threadpool::get_pthreadpool())
    pthreadpool_set_threads_count(pool, automatic ? std::min(allowed, threads_for(tokens, large_cores(), all_cores())) : allowed);
#endif
}

// Pages keep their tokens in fours, laid out for the dot product instruction, which multiplies 16 bytes and adds them up
// in fours. Keys lie as 4 numbers of token 0, 4 of token 1, 2 and 3, then the next 4 numbers: one instruction moves four
// tokens on. Values lie as number 0 of tokens 0 to 3, then number 1 of each: one instruction adds four tokens' share to
// four numbers. Neither needs a sum across a register or a conversion to floating point for each token.
static_assert(kPage % 4 == 0, "pages hold fours of tokens");

inline void put_key(int8_t* page, int slot, const int8_t* key, int d) {
  int8_t* at = page + slot / 4 * 4 * d + slot % 4 * 4;
  for (int i = 0; i < d; i += 4) std::memcpy(at + i * 4, key + i, 4);
}

inline void put_value(int8_t* page, int slot, const int8_t* value, int d) {
  int8_t* at = page + slot / 4 * 4 * d + slot % 4;
  for (int i = 0; i < d; ++i) at[i * 4] = value[i];
}

struct Kernels {
  // out[t] = query . key t, for the kPage tokens of a page
  void (*scores)(const int8_t* query, const int8_t* keys, int d, int32_t* out);
  // out[i] += unit * sum over t of weights[t] * value t [i]
  void (*blend)(const int8_t* weights, const int8_t* values, int d, float unit, float* out);
};

__attribute__((target("dotprod"))) void scores_dotprod(const int8_t* query, const int8_t* keys, int d, int32_t* out) {
  for (int g = 0; g < kPage; g += 4, keys += 4 * d) {
    int32x4_t sum = vdupq_n_s32(0);
    for (int i = 0; i < d; i += 16) {
      const int8x16_t q = vld1q_s8(query + i);
      const int8_t* k = keys + i * 4;
      sum = vdotq_laneq_s32(sum, vld1q_s8(k), q, 0);
      sum = vdotq_laneq_s32(sum, vld1q_s8(k + 16), q, 1);
      sum = vdotq_laneq_s32(sum, vld1q_s8(k + 32), q, 2);
      sum = vdotq_laneq_s32(sum, vld1q_s8(k + 48), q, 3);
    }
    vst1q_s32(out + g, sum);
  }
}

__attribute__((target("dotprod"))) void blend_dotprod(const int8_t* weights, const int8_t* values, int d, float unit, float* out) {
  const int8x16_t w = vld1q_s8(weights);
  static_assert(kPage == 16, "one register of weights");
  const int8_t *a = values, *b = a + 4 * d, *c = b + 4 * d, *e = c + 4 * d;
  for (int i = 0; i < d; i += 4) {
    int32x4_t sum = vdotq_laneq_s32(vdupq_n_s32(0), vld1q_s8(a + i * 4), w, 0);
    sum = vdotq_laneq_s32(sum, vld1q_s8(b + i * 4), w, 1);
    sum = vdotq_laneq_s32(sum, vld1q_s8(c + i * 4), w, 2);
    sum = vdotq_laneq_s32(sum, vld1q_s8(e + i * 4), w, 3);
    vst1q_f32(out + i, vfmaq_n_f32(vld1q_f32(out + i), vcvtq_f32_s32(sum), unit));
  }
}

// For the arm64 phones older than the instruction (before 2018).
void scores_plain(const int8_t* query, const int8_t* keys, int d, int32_t* out) {
  for (int t = 0; t < kPage; ++t) {
    const int8_t* k = keys + t / 4 * 4 * d + t % 4 * 4;
    out[t] = 0;
    for (int i = 0; i < d; ++i) out[t] += query[i] * k[i / 4 * 16 + i % 4];
  }
}

void blend_plain(const int8_t* weights, const int8_t* values, int d, float unit, float* out) {
  for (int i = 0; i < d; ++i) {
    int32_t sum = 0;
    for (int t = 0; t < kPage; ++t) sum += weights[t] * values[t / 4 * 4 * d + i * 4 + t % 4];
    out[i] += unit * sum;
  }
}

Kernels pick_kernels();

// e^x for x <= 0, relative error under 2e-7 above -87 and zero below it: 2^n times a degree-6 polynomial
inline float32x4_t exp_neg(float32x4_t x) {
  const uint32x4_t live = vcgtq_f32(x, vdupq_n_f32(-87.0f));
  const float32x4_t n = vrndnq_f32(vmulq_n_f32(x, 1.44269504f));
  const float32x4_t r = vfmsq_f32(vfmsq_f32(x, n, vdupq_n_f32(0.693145752f)), n, vdupq_n_f32(1.42860677e-6f));
  float32x4_t p = vdupq_n_f32(1.0f / 720);
  for (float c : {1.0f / 120, 1.0f / 24, 1.0f / 6, 0.5f, 1.0f, 1.0f}) p = vfmaq_f32(vdupq_n_f32(c), p, r);
  const int32x4_t e = vshlq_n_s32(vaddq_s32(vcvtq_s32_f32(n), vdupq_n_s32(127)), 23);
  return vreinterpretq_f32_u32(vandq_u32(live, vreinterpretq_u32_f32(vmulq_f32(p, vreinterpretq_f32_s32(e)))));
}

// Symmetric 8 bits, one scale for the vector. Returns the scale.
inline float to_int8(const float* x, int8_t* out, int d) {
  float32x4_t m = vdupq_n_f32(0);
  for (int i = 0; i < d; i += 4) m = vmaxq_f32(m, vabsq_f32(vld1q_f32(x + i)));
  const float top = vmaxvq_f32(m);
  if (!(top > 0)) {
    std::memset(out, 0, d);
    return 0;
  }
  const float inv = 127.0f / top;
  for (int i = 0; i < d; i += 8) {
    const int16x4_t a = vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(x + i), inv)));
    const int16x4_t b = vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(x + i + 4), inv)));
    vst1_s8(out + i, vqmovn_s16(vcombine_s16(a, b)));
  }
  return top / 127.0f;
}

struct Rotation {  // cos and sin of position * inv_freq
  std::vector<double> freq;
  std::vector<float> cos, sin;
  int upto = 0;
  void reach(int positions) {
    if (positions <= upto) return;
    const int want = std::max(positions, std::max(1024, upto * 2)), h = static_cast<int>(freq.size());
    cos.resize(static_cast<size_t>(want) * h);
    sin.resize(static_cast<size_t>(want) * h);
    for (int p = upto; p < want; ++p)
      for (int i = 0; i < h; ++i) {
        cos[static_cast<size_t>(p) * h + i] = static_cast<float>(std::cos(p * freq[i]));
        sin[static_cast<size_t>(p) * h + i] = static_cast<float>(std::sin(p * freq[i]));
      }
    upto = want;
  }
  void apply(float* x, int position, bool interleaved) const {
    const int h = static_cast<int>(freq.size());
    const float *c = &cos[static_cast<size_t>(position) * h], *s = &sin[static_cast<size_t>(position) * h];
    if (interleaved) {
      for (int i = 0; i < h; ++i) {
        const float a = x[2 * i], b = x[2 * i + 1];
        x[2 * i] = a * c[i] - b * s[i];
        x[2 * i + 1] = a * s[i] + b * c[i];
      }
    } else {
      for (int i = 0; i < h; ++i) {
        const float a = x[i], b = x[i + h];
        x[i] = a * c[i] - b * s[i];
        x[i + h] = b * c[i] + a * s[i];
      }
    }
  }
};

struct Place {  // where a layer's part of a page or of a state begins
  size_t keys = 0, values = 0, key_scales = 0, value_scales = 0, state = 0;
};

constexpr int kMostHead = 512;  // numbers in a head
constexpr int kMostHeads = 1024, kMostDim = 1 << 16, kMostTaps = 64;  // above every model there is; page and state sizes cannot overflow below them
constexpr int kGroup = 16;       // queries that go over a history together

struct Row {
  int run, position;
};

// What the running step needs; the operators read it. One step runs at a time in a process (SharedStep::step holds the lock).
struct Context {
  const std::vector<Layer>* layers;
  const std::vector<Place>* places;
  const std::vector<Run>* runs;
  const std::vector<Keep>* keeps;
  std::vector<Row> rows;
  std::vector<char*>* pages;
  std::vector<float*>* states;
  std::unordered_map<const void*, Rotation>* rotations;
  Kernels kernels;
};
Context* running = nullptr;

// Whether `t` is a flat array of floats of these sizes, row by row. A model file is input like any other: nothing it hands to an
// operator is read or written before it was found to be what the operator takes it for.
bool floats(const Tensor& t, std::initializer_list<int64_t> sizes) {
  return t.scalar_type() == executorch::aten::ScalarType::Float && t.dim() == static_cast<ssize_t>(sizes.size()) &&
         std::equal(sizes.begin(), sizes.end(), t.sizes().begin()) &&
         executorch::runtime::is_contiguous_dim_order(t.dim_order().data(), t.dim_order().size()) && t.const_data_ptr() != nullptr;
}

// The layer an operator says it is, as the file's own list describes it; null when there is none of its kind by that number.
const Layer* layer_at(const Context* c, int64_t layer, bool conv) {
  if (!c || layer < 0 || layer >= static_cast<int64_t>(c->layers->size()) || (*c->layers)[layer].conv != conv) return nullptr;
  return &(*c->layers)[layer];
}

Tensor& attend_out(KernelRuntimeContext& ctx, const Tensor& q, const Tensor& k, const Tensor& v, const Tensor& inv_freq, int64_t layer, int64_t n_heads,
                   int64_t n_kv_heads, int64_t window, bool interleaved, Tensor& out) {
  Context* c = running;
  const Layer* l = layer_at(c, layer, false);
  ET_KERNEL_CHECK_MSG(ctx, l && n_kv_heads == l->kv_heads && n_heads > 0 && n_heads <= kMostHeads && n_heads % n_kv_heads == 0 && window == l->window, InvalidArgument, out, "attend outside a shared step, or not as the file describes its layer");
  const int s = static_cast<int>(c->rows.size()), d = l->head_dim, kvh = l->kv_heads, nh = static_cast<int>(n_heads);
  ET_KERNEL_CHECK_MSG(ctx, floats(q, {1, s, nh * d}) && floats(k, {1, s, kvh * d}) && floats(v, {1, s, kvh * d}) && floats(inv_freq, {d / 2}), InvalidArgument, out, "attend with inputs of another size than its layer");
  ET_KERNEL_CHECK(ctx, executorch::runtime::resize_tensor(out, q.sizes()) == Error::Ok && floats(out, {1, s, nh * d}), InvalidArgument, out);
  Rotation& turn = (*c->rotations)[inv_freq.const_data_ptr()];
  if (turn.freq.empty()) turn.freq.assign(inv_freq.const_data_ptr<float>(), inv_freq.const_data_ptr<float>() + d / 2);
  ET_KERNEL_CHECK_MSG(ctx, static_cast<int>(turn.freq.size()) == d / 2, InvalidArgument, out, "layers with heads of different sizes share their frequencies");
  int last = 0;
  for (const Row& r : c->rows) last = std::max(last, r.position);
  turn.reach(last + 1);
  const Place& at = (*c->places)[layer];
  const float *qs = q.const_data_ptr<float>(), *ks = k.const_data_ptr<float>(), *vs = v.const_data_ptr<float>();
  float* y = out.mutable_data_ptr<float>();

  // Every token's key and value goes into its page first: tokens of one prompt in this step see each other.
  parallel(s, [&](size_t i) {
    const Row& r = c->rows[i];
    char* page = (*c->pages)[(*c->runs)[r.run].pages[r.position / kPage]];
    const int slot = r.position % kPage;
    float key[kMostHead];
    int8_t small[kMostHead];
    for (int h = 0; h < kvh; ++h) {
      std::memcpy(key, ks + (i * kvh + h) * d, d * sizeof(float));
      turn.apply(key, r.position, interleaved);
      const size_t cell = static_cast<size_t>(h) * kPage;
      reinterpret_cast<float*>(page + at.key_scales)[cell + slot] = to_int8(key, small, d);
      put_key(reinterpret_cast<int8_t*>(page + at.keys) + cell * d, slot, small, d);
      reinterpret_cast<float*>(page + at.value_scales)[cell + slot] = to_int8(vs + (i * kvh + h) * d, small, d);
      put_value(reinterpret_cast<int8_t*>(page + at.values) + cell * d, slot, small, d);
    }
  });

  // Heads of a request that read the same keys, of one token or of several, go over them together: a page is then in the
  // nearest cache for all but the first. Groups are small enough to keep every thread busy to the end.
  struct Group {
    int run, kv_head, first, count;  // of the run's rows times the heads that share kv_head
  };
  const int shares = nh / kvh;
  auto* pool = executorch::extension::threadpool::get_threadpool();
  const int threads = pool ? static_cast<int>(pthreadpool_get_threads_count(executorch::extension::threadpool::get_pthreadpool())) : 1;  // at work in this step, not all there are
  const int most = std::clamp(s * nh / (threads * 4), 1, kGroup);
  std::vector<Group> groups;
  std::vector<int> begins;
  for (int r = 0, begin = 0; r < static_cast<int>(c->runs->size()); begin += (*c->runs)[r++].count) {
    begins.push_back(begin);
    const int all = (*c->runs)[r].count * shares;
    for (int h = 0; h < kvh; ++h)
      for (int u = 0; u < all; u += most) groups.push_back({r, h, u, std::min(most, all - u)});
  }
  const float root = 1.0f / std::sqrt(static_cast<float>(d));
  parallel(groups.size(), [&](size_t g) {
    const Group& group = groups[g];
    const std::vector<int32_t>& table = (*c->runs)[group.run].pages;
    int8_t queries[kGroup][kMostHead];
    float units[kGroup], tops[kGroup];
    int begin[kGroup], end[kGroup];
    float* sums[kGroup];
    int first = INT32_MAX, last = 0;
    for (int u = 0; u < group.count; ++u) {
      const int row = begins[group.run] + (group.first + u) / shares, head = group.kv_head * shares + (group.first + u) % shares;
      const Row& r = c->rows[row];
      float query[kMostHead];
      const size_t cell = (static_cast<size_t>(row) * nh + head) * d;
      std::memcpy(query, qs + cell, d * sizeof(float));
      turn.apply(query, r.position, interleaved);
      units[u] = to_int8(query, queries[u], d) * root;
      tops[u] = -INFINITY;
      sums[u] = y + cell;
      std::memset(sums[u], 0, d * sizeof(float));
      end[u] = r.position + 1;
      begin[u] = window > 0 ? std::max(0, end[u] - static_cast<int>(window)) : 0;
      first = std::min(first, begin[u] / kPage);
      last = std::max(last, r.position / kPage);
    }
    const int count = last - first + 1;
    const size_t cell = static_cast<size_t>(group.kv_head) * kPage;
    auto ahead = [&](int p, size_t offset) {  // the pages of a history are far apart, which hides them from the hardware's own guesses
      if (p + 2 < count) for (int i = 0; i < kPage * d; i += 64) __builtin_prefetch((*c->pages)[table[first + p + 2]] + offset + cell * d + i);
    };
    thread_local std::vector<float> weights;
    weights.resize(static_cast<size_t>(group.count) * count * kPage);
    for (int p = 0; p < count; ++p) {
      const char* page = (*c->pages)[table[first + p]];
      const int8_t* keys = reinterpret_cast<const int8_t*>(page + at.keys) + cell * d;
      const float32_t* scale = reinterpret_cast<const float*>(page + at.key_scales) + cell;
      ahead(p, at.keys);
      for (int u = 0; u < group.count; ++u) {
        int32_t score[kPage];
        c->kernels.scores(queries[u], keys, d, score);
        float* w = &weights[(static_cast<size_t>(u) * count + p) * kPage];
        for (int t = 0; t < kPage; t += 4) vst1q_f32(w + t, vmulq_n_f32(vmulq_f32(vcvtq_f32_s32(vld1q_s32(score + t)), vld1q_f32(scale + t)), units[u]));
        const int from = begin[u] - (first + p) * kPage, to = end[u] - (first + p) * kPage;
        for (int t = 0; t < std::min(from, kPage); ++t) w[t] = -INFINITY;
        for (int t = std::max(to, 0); t < kPage; ++t) w[t] = -INFINITY;
        for (int t = 0; t < kPage; t += 4) tops[u] = std::max(tops[u], vmaxvq_f32(vld1q_f32(w + t)));
      }
    }
    for (int u = 0; u < group.count; ++u) {
      float* w = &weights[static_cast<size_t>(u) * count * kPage];
      float32x4_t total = vdupq_n_f32(0);
      const float32x4_t top = vdupq_n_f32(tops[u]);
      for (int t = 0; t < count * kPage; t += 4) {
        const float32x4_t e = exp_neg(vsubq_f32(vld1q_f32(w + t), top));
        total = vaddq_f32(total, e);
        vst1q_f32(w + t, e);
      }
      units[u] = 1.0f / vaddvq_f32(total);
    }
    for (int p = 0; p < count; ++p) {
      const char* page = (*c->pages)[table[first + p]];
      const int8_t* values = reinterpret_cast<const int8_t*>(page + at.values) + cell * d;
      const float* scale = reinterpret_cast<const float*>(page + at.value_scales) + cell;
      ahead(p, at.values);
      for (int u = 0; u < group.count; ++u) {
        float* w = &weights[(static_cast<size_t>(u) * count + p) * kPage];
        for (int t = 0; t < kPage; t += 4) vst1q_f32(w + t, vmulq_n_f32(vmulq_f32(vld1q_f32(w + t), vld1q_f32(scale + t)), units[u]));
        // The page's shares in 8 bits of their own, as the values are. Its largest decides how fine.
        int8_t share[kPage];
        const float unit = to_int8(w, share, kPage);
        if (unit > 0) c->kernels.blend(share, values, d, unit, sums[u]);
      }
    }
  });
  return out;
}

Tensor& short_conv_out(KernelRuntimeContext& ctx, const Tensor& x, const Tensor& weight, int64_t layer, Tensor& out) {
  Context* c = running;
  const Layer* l = layer_at(c, layer, true);
  ET_KERNEL_CHECK_MSG(ctx, l, InvalidArgument, out, "short_conv outside a shared step, or not as the file describes its layer");
  const int s = static_cast<int>(c->rows.size()), d = l->dim, taps = l->taps, past = taps - 1;
  ET_KERNEL_CHECK_MSG(ctx, floats(x, {1, s, d}) && floats(weight, {d, taps}), InvalidArgument, out, "short_conv with inputs of another size than its layer");
  ET_KERNEL_CHECK(ctx, executorch::runtime::resize_tensor(out, x.sizes()) == Error::Ok && floats(out, {1, s, d}), InvalidArgument, out);
  const float *in = x.const_data_ptr<float>(), *w = weight.const_data_ptr<float>();
  float* y = out.mutable_data_ptr<float>();
  const size_t at = (*c->places)[layer].state;
  std::vector<int> begins(c->runs->size());
  for (int i = 0, r = 0; r < static_cast<int>(c->runs->size()); i += (*c->runs)[r].count, ++r) begins[r] = i;
  // The input `back` tokens before row i of a run, from this step or from the request's state.
  auto input = [&](int run, int i, int back) {
    const int j = i - back;
    return j >= begins[run] ? in + static_cast<size_t>(j) * d : (*c->states)[(*c->runs)[run].state] + at + static_cast<size_t>(past + j - begins[run]) * d;
  };
  parallel(s, [&](size_t i) {
    const int run = c->rows[i].run;
    float* o = y + i * d;
    std::memset(o, 0, d * sizeof(float));
    for (int t = 0; t < taps; ++t) {
      const float* a = input(run, static_cast<int>(i), past - t);
      for (int j = 0; j < d; ++j) o[j] += a[j] * w[j * taps + t];
    }
  });
  auto save = [&](int run, int row, float* to) {
    std::vector<float> now(static_cast<size_t>(past) * d);  // the source and the target may be the same state
    for (int t = 0; t < past; ++t) std::memcpy(&now[static_cast<size_t>(t) * d], input(run, row, past - 1 - t), d * sizeof(float));
    std::memcpy(to + at, now.data(), now.size() * sizeof(float));
  };
  for (const Keep& k : *c->keeps) save(c->rows[k.row].run, k.row, (*c->states)[k.state]);
  for (size_t r = 0; r < c->runs->size(); ++r) save(static_cast<int>(r), begins[r] + (*c->runs)[r].count - 1, (*c->states)[(*c->runs)[r].state]);
  return out;
}

// Whether a file calls an operator with what it takes: T a tensor, i a number, b a bool. ExecuTorch unpacks arguments without
// looking, and ends the process at one of another kind.
using Arguments = executorch::runtime::Span<executorch::runtime::EValue*>;
bool takes(Arguments a, const char* kinds) {
  if (a.size() < std::strlen(kinds)) return false;
  for (size_t i = 0; kinds[i]; ++i) if (!(kinds[i] == 'T' ? a[i]->isTensor() : kinds[i] == 'b' ? a[i]->isBool() : a[i]->isInt())) return false;
  return true;
}

const executorch::runtime::Kernel operators[] = {
    executorch::runtime::Kernel("execuserve::attend.out", [](KernelRuntimeContext& ctx, Arguments a) {
      if (!takes(a, "TTTTiiiibT")) return ctx.fail(Error::InvalidArgument);
      attend_out(ctx, a[0]->toTensor(), a[1]->toTensor(), a[2]->toTensor(), a[3]->toTensor(), a[4]->toInt(), a[5]->toInt(), a[6]->toInt(), a[7]->toInt(), a[8]->toBool(), a[9]->toTensor());
    }),
    executorch::runtime::Kernel("execuserve::short_conv.out", [](KernelRuntimeContext& ctx, Arguments a) {
      if (!takes(a, "TTiT")) return ctx.fail(Error::InvalidArgument);
      short_conv_out(ctx, a[0]->toTensor(), a[1]->toTensor(), a[2]->toInt(), a[3]->toTensor());
    }),
};
const Error registered = executorch::runtime::register_kernels({operators, sizeof(operators) / sizeof(*operators)});

// {"kind": "attention", "kv_heads": 8, "head_dim": 64, "window": 0} or {"kind": "conv", "dim": 2048, "taps": 3}, as the
// exporter writes them: flat objects with integer values. Throws for a layer no page or state could be laid out for.
std::vector<Layer> parse_layers(const std::string& json) {
  std::vector<Layer> out;
  auto number = [](const std::string& o, const char* key) {
    const auto at = o.find("\"" + std::string(key) + "\"");
    const auto colon = at == std::string::npos ? at : o.find(':', at);
    const long long n = colon == std::string::npos ? 0 : std::strtoll(o.c_str() + colon + 1, nullptr, 10);  // out of range gives the nearest it has
    return static_cast<int>(std::clamp<long long>(n, -1, INT32_MAX));
  };
  for (size_t a = json.find('{'); a != std::string::npos; a = json.find('{', a + 1)) {
    const std::string o = json.substr(a, json.find('}', a) - a);
    Layer l;
    l.conv = o.find("\"conv\"") != std::string::npos;
    l.kv_heads = number(o, "kv_heads");
    l.head_dim = number(o, "head_dim");
    l.window = number(o, "window");
    l.dim = number(o, "dim");
    l.taps = number(o, "taps");
    const bool sane = l.conv ? l.dim > 0 && l.dim <= kMostDim && l.taps > 1 && l.taps <= kMostTaps
                             : l.kv_heads > 0 && l.kv_heads <= kMostHeads && l.head_dim > 0 && l.head_dim % 16 == 0 && l.head_dim <= kMostHead && l.window >= 0;
    if (!sane) throw std::runtime_error("This file is damaged: it describes a layer that cannot be.");
    out.push_back(l);
  }
  return out;
}

int choose(float* logits, int n, const Pick& p) {
  const int best = static_cast<int>(std::max_element(logits, logits + n) - logits);
  // Not a number anywhere before the best hides what follows it, so all are looked at.
  if (!std::all_of(logits, logits + n, [](float x) { return std::isfinite(x); })) return kNotANumber;
  if (!(p.temperature > 0)) return best;
  // Tokens more than 20 below the best at this temperature have less than a billionth of its probability.
  std::vector<std::pair<float, int>> c;
  const float top = logits[best];
  for (int i = 0; i < n; ++i) {
    const float z = (logits[i] - top) / p.temperature;
    if (z > -20) c.emplace_back(std::exp(z), i);
  }
  double sum = 0;
  for (auto& e : c) sum += e.first;
  if (p.top_p < 1) {
    std::sort(c.begin(), c.end(), [](auto& a, auto& b) { return a.first > b.first; });
    double kept = 0;
    size_t m = 0;
    while (m < c.size() && kept < p.top_p * sum) kept += c[m++].first;
    c.resize(std::max<size_t>(m, 1));
    sum = kept;
  }
  double left = p.coin * sum;
  for (auto& e : c)
    if ((left -= e.first) < 0) return e.second;
  return c.back().second;
}

}  // namespace
}  // namespace execuserve

#include <cpuinfo.h>
#include <mutex>

namespace execuserve {
namespace {
Kernels pick_kernels() { return cpuinfo_initialize() && cpuinfo_has_arm_neon_dot() ? Kernels{scores_dotprod, blend_dotprod} : Kernels{scores_plain, blend_plain}; }
std::mutex one_step;
}  // namespace

struct SharedStep::Impl {
  std::unique_ptr<executorch::extension::Module> module;
  std::vector<Layer> layers;
  std::vector<Place> places;
  size_t page_bytes = 0, state_floats = 0;
  int vocab = 0, max_tokens = 0, max_rows = 0;
  std::unordered_set<int64_t> ends;
  std::vector<char*> pages;
  std::vector<float*> states;
  std::vector<int> spare_pages, spare_states;
  std::unordered_map<const void*, Rotation> rotations;
  std::vector<executorch::runtime::EValue> result;
  Kernels kernels = pick_kernels();

  ~Impl() {
    for (char* p : pages) std::free(p);
    for (float* s : states) std::free(s);
  }
  int constant(const char* name) {
    auto r = module->execute(name);
    if (!r.ok()) throw std::runtime_error(std::string("not a shared-step model: no ") + name);
    const auto n = r->at(0).tryToInt();
    if (!n.ok() || *n < 1 || *n > INT32_MAX) throw std::runtime_error(std::string("This file is damaged: its ") + name + " cannot be.");
    return static_cast<int>(*n);
  }
};

SharedStep::SharedStep(const std::string& model, int threads) : impl_(new Impl) {
  Impl& m = *impl_;
  const int large = large_cores();
  if (threads >= 0) {
    automatic = threads == 0;
    // For a step of many tokens: the most it will need.
    executorch::extension::threadpool::get_threadpool()->_unsafe_reset_threadpool(threads > 0 ? threads : threads_for(2, large, all_cores()));
  }
  m.module = std::make_unique<executorch::extension::Module>(model, executorch::extension::Module::LoadMode::Mmap);
  // Looks the whole program over before anything in it is followed, if ExecuTorch was built to (README.md, check_damaged.py).
  if (m.module->load(executorch::runtime::Program::Verification::InternalConsistency) != Error::Ok) throw std::runtime_error("could not read " + model);
  m.vocab = m.constant("get_vocab_size");
  m.max_tokens = m.constant("get_max_step_tokens");
  m.max_rows = m.constant("get_max_step_rows");
  auto json = m.module->execute("get_layers");
  if (!json.ok()) throw std::runtime_error("not a shared-step model: no get_layers");
  const auto layers = json->at(0).tryToString();
  if (!layers.ok()) throw std::runtime_error("This file is damaged: its get_layers cannot be.");
  m.layers = parse_layers(std::string(*layers));
  for (const Layer& l : m.layers) {
    Place p;
    if (l.conv) {
      p.state = m.state_floats;
      m.state_floats += static_cast<size_t>(l.taps - 1) * l.dim;
    } else {
      const size_t cells = static_cast<size_t>(l.kv_heads) * kPage;
      p.keys = m.page_bytes;
      p.values = p.keys + cells * l.head_dim;
      p.key_scales = p.values + cells * l.head_dim;
      p.value_scales = p.key_scales + cells * sizeof(float);
      m.page_bytes = p.value_scales + cells * sizeof(float);
    }
    m.places.push_back(p);
  }
  if (m.page_bytes == 0 || m.page_bytes > INT32_MAX || m.state_floats > INT32_MAX / sizeof(float)) throw std::runtime_error("This file is damaged: its layers need no memory, or too much.");
  if (auto names = m.module->method_names(); names.ok() && names->count("get_eos_ids"))
    if (auto ends = m.module->execute("get_eos_ids"); ends.ok()) for (const auto& e : *ends)
        if (const auto id = e.tryToInt(); id.ok() && *id >= 0 && *id < m.vocab) m.ends.insert(*id);
  if (m.module->load_method("forward") != Error::Ok) throw std::runtime_error("could not prepare " + model);
}

SharedStep::~SharedStep() = default;
int SharedStep::page_bytes() const { return static_cast<int>(impl_->page_bytes); }
int SharedStep::state_bytes() const { return static_cast<int>(impl_->state_floats * sizeof(float)); }
int SharedStep::vocab() const { return impl_->vocab; }
int SharedStep::max_tokens() const { return impl_->max_tokens; }
int SharedStep::max_rows() const { return impl_->max_rows; }
const std::vector<Layer>& SharedStep::layers() const { return impl_->layers; }
const std::unordered_set<int64_t>& SharedStep::end_tokens() const { return impl_->ends; }

namespace {
template <class T>
int take(std::vector<T*>& all, std::vector<int>& spare, size_t bytes) {
  void* p = nullptr;
  if (bytes == 0 || posix_memalign(&p, 64, bytes) != 0) throw std::bad_alloc();
  std::memset(p, 0, bytes);
  if (spare.empty()) {
    all.push_back(static_cast<T*>(p));
    return static_cast<int>(all.size()) - 1;
  }
  const int id = spare.back();
  spare.pop_back();
  all[id] = static_cast<T*>(p);
  return id;
}
template <class T>
void give_back(std::vector<T*>& all, std::vector<int>& spare, int id) {
  if (id < 0 || id >= static_cast<int>(all.size()) || !all[id]) throw std::out_of_range("no such page or state");
  std::free(all[id]);
  all[id] = nullptr;
  spare.push_back(id);
}
}  // namespace

int SharedStep::new_page() { return take(impl_->pages, impl_->spare_pages, impl_->page_bytes); }
void SharedStep::free_page(int page) { give_back(impl_->pages, impl_->spare_pages, page); }
int SharedStep::new_state() { return take(impl_->states, impl_->spare_states, impl_->state_floats * sizeof(float)); }
void SharedStep::free_state(int state) { give_back(impl_->states, impl_->spare_states, state); }
void SharedStep::copy_state(int from, int to) { std::memcpy(impl_->states.at(to), impl_->states.at(from), impl_->state_floats * sizeof(float)); }

std::vector<int32_t> SharedStep::step(const std::vector<int64_t>& tokens, const std::vector<Run>& runs, const std::vector<Keep>& keeps, const std::vector<Pick>& picks) {
  Impl& m = *impl_;
  const int s = static_cast<int>(tokens.size());
  if (s == 0 || s > m.max_tokens || static_cast<int>(picks.size()) > m.max_rows) throw std::invalid_argument("a step this model cannot take");
  Context c{&m.layers, &m.places, &runs, &keeps, {}, &m.pages, &m.states, &m.rotations, m.kernels};
  auto live = [](const auto& all, int id) { return id >= 0 && id < static_cast<int>(all.size()) && all[id]; };
  for (size_t r = 0; r < runs.size(); ++r) {
    const Run& run = runs[r];
    if (run.count <= 0 || run.position < 0 || static_cast<int>(run.pages.size()) * kPage < run.position + run.count) throw std::invalid_argument("a run without room for its tokens");
    for (int p : run.pages) if (!live(m.pages, p)) throw std::invalid_argument("a run names a page that is not there");
    if (m.state_floats && !live(m.states, run.state)) throw std::invalid_argument("a run without its state");
    for (int i = 0; i < run.count; ++i) c.rows.push_back({static_cast<int>(r), run.position + i});
  }
  for (int64_t t : tokens) if (t < 0 || t >= m.vocab) throw std::invalid_argument("a token this model does not know");
  if (static_cast<int>(c.rows.size()) != s) throw std::invalid_argument("runs and tokens disagree");
  for (const Keep& k : keeps) if (k.row < 0 || k.row >= s || !live(m.states, k.state)) throw std::invalid_argument("a kept state that is not there");
  std::vector<int64_t> ids = tokens, rows;
  for (const Pick& p : picks) {
    if (p.row < 0 || p.row >= s) throw std::invalid_argument("a pick outside the step");
    rows.push_back(p.row);
  }
  if (rows.empty()) rows.push_back(s - 1);  // the graph computes at least one row; nobody reads this one
  auto t = executorch::extension::from_blob(ids.data(), {1, s}, executorch::aten::ScalarType::Long);
  auto w = executorch::extension::from_blob(rows.data(), {static_cast<int>(rows.size())}, executorch::aten::ScalarType::Long);
  std::lock_guard<std::mutex> alone(one_step);
  set_threads(s);  // under the lock: XNNPACK plans a step for one count
  struct Now {
    explicit Now(Context* c) { running = c; }
    ~Now() { running = nullptr; }
  };
  auto r = [&] {
    Now now(&c);
    return m.module->execute("forward", {t, w});
  }();
  if (!r.ok()) throw std::runtime_error("the step failed with ExecuTorch error " + std::to_string(static_cast<int>(r.error())));
  if (r->empty() || !r->at(0).isTensor() || !floats(r->at(0).toTensor(), {static_cast<int64_t>(rows.size()), m.vocab})) throw std::runtime_error("This file is damaged: its result has another size than it says.");
  m.result = std::move(*r);
  float* out = m.result.at(0).toTensor().mutable_data_ptr<float>();
  std::vector<int32_t> chosen(picks.size());
  for (size_t i = 0; i < picks.size(); ++i) chosen[i] = choose(out + i * m.vocab, m.vocab, picks[i]);
  return chosen;
}

const float* SharedStep::logits() const { return impl_->result.at(0).toTensor().const_data_ptr<float>(); }

}  // namespace execuserve
