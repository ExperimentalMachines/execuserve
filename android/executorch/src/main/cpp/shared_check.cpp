// Checks and timings for SharedStep without an app: runs on a Mac or under adb shell.
//   shared_check logits <model> <ids.i64> <out.f32>       every token's logits, prompt fed in chunks of 64
//   shared_check mix <model> <ids.i64> <requests> <seed>  the same requests alone and mixed at random must agree
//   shared_check bench <model> <threads> <history> <steps> <n,n,...>
//   shared_check legacy-logits <model> <ids.i64> <out.f32>  the same logits from a one-conversation export, a token at a time
//   shared_check soak <model> <threads> <history> <seconds> <n>   n replies without a pause, a line every five seconds: heat
//   shared_check pool <threads> <fewer>   a pool told to use fewer threads must still do every part of a job once
//   shared_check legacy <model> <threads> <history> <steps>   a one-conversation export, for the before in a comparison
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <random>
#include <sstream>
#include <stdexcept>

#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor.h>
#include <executorch/extension/threadpool/threadpool.h>

#include "shared_step.h"

using namespace execuserve;
using Clock = std::chrono::steady_clock;

static std::vector<int64_t> read_ids(const char* path) {
  std::ifstream f(path, std::ios::binary);
  std::vector<int64_t> v;
  for (int64_t x; f.read(reinterpret_cast<char*>(&x), 8);) v.push_back(x);
  if (v.empty()) throw std::runtime_error("no tokens");
  return v;
}

struct Request {
  std::vector<int64_t> ids;
  int done = 0, state = -1;
  std::vector<int32_t> pages;
  std::vector<std::vector<float>> logits;
};

static Run take_run(SharedStep& m, Request& r, int n) {
  while (static_cast<int>(r.pages.size()) * kPage < r.done + n) r.pages.push_back(m.new_page());
  if (m.state_bytes() && r.state < 0) r.state = m.new_state();
  Run run{n, r.done, r.state, r.pages};
  return run;
}

static void feed(SharedStep& m, std::vector<std::pair<Request*, int>> work, bool keep) {
  std::vector<int64_t> tokens;
  std::vector<Run> runs;
  std::vector<Pick> picks;
  std::vector<Request*> owner;
  for (auto& [r, n] : work) {
    runs.push_back(take_run(m, *r, n));
    for (int i = 0; i < n; ++i) {
      if (keep) { picks.push_back({static_cast<int>(tokens.size()), 0, 1, 0}); owner.push_back(r); }
      tokens.push_back(r->ids[r->done + i]);
    }
    r->done += n;
  }
  for (int token : m.step(tokens, runs, {}, picks)) if (token == kNotANumber) throw std::runtime_error("the model computed something that is not a number");
  for (size_t i = 0; i < owner.size(); ++i) owner[i]->logits.emplace_back(m.logits() + i * m.vocab(), m.logits() + (i + 1) * m.vocab());
}

int main(int argc, char** argv) try {
  if (argc < 4) return 2;
  const std::string what = argv[1];
  if (what == "logits") {
    SharedStep m(argv[2], 0);
    Request r{read_ids(argv[3])};
    std::ofstream out(argv[4], std::ios::binary);
    while (r.done < static_cast<int>(r.ids.size())) {
      feed(m, {{&r, std::min<int>(m.max_rows(), r.ids.size() - r.done)}}, true);
      for (auto& l : r.logits) out.write(reinterpret_cast<char*>(l.data()), l.size() * 4);
      r.logits.clear();
    }
    printf("%zu tokens, page %d bytes, state %d bytes\n", r.ids.size(), m.page_bytes(), m.state_bytes());
  } else if (what == "mix") {
    SharedStep m(argv[2], 0);
    const auto ids = read_ids(argv[3]);
    const int n = atoi(argv[4]);
    std::mt19937 rng(atoi(argv[5]));
    std::vector<Request> alone, mixed;
    for (int i = 0; i < n; ++i) {
      const int len = 5 + rng() % 90, at = rng() % (ids.size() - len);
      alone.push_back({{ids.begin() + at, ids.begin() + at + len}});
      mixed.push_back(alone.back());
    }
    for (auto& r : alone) while (r.done < static_cast<int>(r.ids.size())) feed(m, {{&r, std::min<int>(40, r.ids.size() - r.done)}}, true);
    int steps = 0;
    for (;; ++steps) {
      std::vector<std::pair<Request*, int>> work;
      int left = m.max_rows();
      for (auto& r : mixed) {
        const int rest = static_cast<int>(r.ids.size()) - r.done;
        if (rest == 0 || left == 0 || rng() % 3 == 0) continue;
        const int k = std::min({rest, left, 1 + static_cast<int>(rng() % 12)});
        work.push_back({&r, k});
        left -= k;
      }
      std::shuffle(work.begin(), work.end(), rng);
      if (!work.empty()) feed(m, work, true);
      if (std::all_of(mixed.begin(), mixed.end(), [](Request& r) { return r.done == static_cast<int>(r.ids.size()); })) break;
    }
    double worst = 0;
    int differ = 0, total = 0;
    for (int i = 0; i < n; ++i)
      for (size_t t = 0; t < alone[i].logits.size(); ++t, ++total) {
        auto &a = alone[i].logits[t], &b = mixed[i].logits[t];
        for (size_t j = 0; j < a.size(); ++j) worst = std::max(worst, std::fabs(double(a[j]) - b[j]));
        differ += std::max_element(a.begin(), a.end()) - a.begin() != std::max_element(b.begin(), b.end()) - b.begin();
      }
    printf("%d requests, %d tokens, %d mixed steps: largest logit difference %.6f, %d different next tokens\n", n, total, steps, worst, differ);
    return differ != 0;
  } else if (what == "bench") {
    SharedStep m(argv[2], atoi(argv[3]));
    const int history = atoi(argv[4]) / kPage * kPage, steps = atoi(argv[5]);
    std::mt19937 rng(1);
    std::stringstream list(argv[6]);
    double one = 0;
    for (std::string item; std::getline(list, item, ',');) {
      const int n = atoi(item.c_str());
      std::vector<Request> all(n);
      for (auto& r : all) for (int i = 0; i < history + steps + 1; ++i) r.ids.push_back(1000 + rng() % 20000);
      auto t = Clock::now();
      while (all[0].done < history) feed(m, {{&all[0], std::min(m.max_tokens() / 2, history - all[0].done)}}, false);
      const double read = std::chrono::duration<double>(Clock::now() - t).count();
      // The others start from the same pages, as requests with a common beginning do; each writes into pages of its own.
      for (int i = 1; i < n; ++i) {
        all[i].done = history;
        all[i].pages = all[0].pages;
        if (m.state_bytes()) m.copy_state(all[0].state, all[i].state = m.new_state());
      }
      std::vector<double> ms;
      for (int s = 0; s < steps; ++s) {
        std::vector<int64_t> tokens;
        std::vector<Run> runs;
        std::vector<Pick> picks;
        for (auto& r : all) {
          runs.push_back(take_run(m, r, 1));
          picks.push_back({static_cast<int>(tokens.size()), 0, 1, 0});
          tokens.push_back(r.ids[r.done++]);
        }
        t = Clock::now();
        m.step(tokens, runs, {}, picks);
        ms.push_back(std::chrono::duration<double, std::milli>(Clock::now() - t).count());
      }
      std::sort(ms.begin(), ms.end());
      const double mid = ms[ms.size() / 2], rate = n * 1000 / mid;
      if (one == 0) one = rate;
      printf("{\"writing\": %d, \"history\": %d, \"read_tps\": %.1f, \"step_ms\": %.1f, \"p90_ms\": %.1f, \"total_tps\": %.1f, \"each_tps\": %.1f, \"gain\": %.2f}\n", n, history, history ? history / read : 0.0, mid, ms[ms.size() * 9 / 10], rate, 1000 / mid, rate / one);
      fflush(stdout);
      for (int i = 0; i < n; ++i) {
        for (size_t p = i ? history / kPage : 0; p < all[i].pages.size(); ++p) m.free_page(all[i].pages[p]);
        if (all[i].state >= 0) m.free_state(all[i].state);
      }
    }
  } else if (what == "soak") {
    SharedStep m(argv[2], atoi(argv[3]));
    const int history = atoi(argv[4]) / kPage * kPage, n = atoi(argv[6]), reply = 256;
    std::mt19937 rng(1);
    std::vector<Request> all(n);
    for (auto& r : all) for (int i = 0; i < history + reply; ++i) r.ids.push_back(1000 + rng() % 20000);
    for (auto& r : all) while (r.done < history) feed(m, {{&r, std::min(m.max_tokens() / 2, history - r.done)}}, false);
    const auto begin = Clock::now();
    auto since = begin;
    std::vector<double> ms;
    for (double at = 0; at < atof(argv[5]);) {
      std::vector<int64_t> tokens;
      std::vector<Run> runs;
      std::vector<Pick> picks;
      for (auto& r : all) {
        if (r.done == history + reply) r.done = history;  // writes over its last reply
        runs.push_back(take_run(m, r, 1));
        picks.push_back({static_cast<int>(tokens.size()), 0, 1, 0});
        tokens.push_back(r.ids[r.done++]);
      }
      const auto t = Clock::now();
      m.step(tokens, runs, {}, picks);
      ms.push_back(std::chrono::duration<double, std::milli>(Clock::now() - t).count());
      const double passed = std::chrono::duration<double>(Clock::now() - since).count();
      if (passed < 5) continue;
      at = std::chrono::duration<double>(Clock::now() - begin).count();
      std::sort(ms.begin(), ms.end());
      printf("{\"t\": %.0f, \"writing\": %d, \"tps\": %.1f, \"p50_ms\": %.1f, \"p90_ms\": %.1f}\n", at, n, ms.size() * n / passed, ms[ms.size() / 2], ms[ms.size() * 9 / 10]);
      fflush(stdout);
      ms.clear();
      since = Clock::now();
    }
  } else if (what == "pool") {
    pthreadpool_t pool = pthreadpool_create(atoi(argv[2]));
    pthreadpool_set_threads_count(pool, atoi(argv[3]));
    int wrong = 0;
    for (int job = 0; job < 20000; ++job) {
      std::atomic<int> done[64] = {};
      pthreadpool_parallelize_1d_tile_1d_dynamic(pool, [](void* all, size_t first, size_t n) {
        for (size_t i = first; i < first + n; ++i) static_cast<std::atomic<int>*>(all)[i]++;
        for (volatile int k = 0; k < 2000; k = k + 1) {}
      }, done, 64, 1, 0);
      wrong += std::any_of(std::begin(done), std::end(done), [](const auto& d) { return d != 1; });
    }
    printf("%d of 20000 jobs wrong\n", wrong);
    // Large cores of all: Galaxy A16, S24 Ultra, Pixel 9, and one where every core is large.
    const bool rule = threads_for(1, 2, 8) == 2 && threads_for(2, 2, 8) == 8 && threads_for(64, 6, 8) == 6 && threads_for(64, 4, 8) == 4 && threads_for(64, 8, 8) == 8;
    if (!rule) printf("the number of threads is wrong\n");
    return wrong > 0 || !rule;
  } else if (what == "legacy-logits") {
    using namespace executorch::extension;
    Module m(argv[2], Module::LoadMode::Mmap);
    auto ids = read_ids(argv[3]);
    std::ofstream out(argv[4], std::ios::binary);
    for (int64_t at = 0; at < static_cast<int64_t>(ids.size()); ++at) {
      auto r = m.execute("forward", {from_blob(&ids[at], {1, 1}, executorch::aten::ScalarType::Long), from_blob(&at, {1}, executorch::aten::ScalarType::Long)});
      if (!r.ok()) throw std::runtime_error("the step failed");
      out.write(static_cast<const char*>(r->at(0).toTensor().const_data_ptr()), r->at(0).toTensor().nbytes());
    }
  } else if (what == "legacy") {
    using namespace executorch::extension;
    if (atoi(argv[3]) > 0) threadpool::get_threadpool()->_unsafe_reset_threadpool(atoi(argv[3]));
    Module m(argv[2], Module::LoadMode::Mmap);
    const int history = atoi(argv[4]), steps = atoi(argv[5]);
    std::mt19937 rng(1);
    int64_t at = 0;
    auto run = [&](int n) {
      std::vector<int64_t> ids(n);
      for (auto& i : ids) i = 1000 + rng() % 20000;
      auto t = from_blob(ids.data(), {1, n}, executorch::aten::ScalarType::Long), p = from_blob(&at, {1}, executorch::aten::ScalarType::Long);
      const auto begin = Clock::now();
      if (!m.execute("forward", {t, p}).ok()) throw std::runtime_error("the step failed");
      at += n;
      return std::chrono::duration<double, std::milli>(Clock::now() - begin).count();
    };
    run(1);
    at = 0;
    double read = 0;
    while (at < history) read += run(std::min<int>(128, history - at));
    std::vector<double> ms;
    for (int i = 0; i < steps; ++i) ms.push_back(run(1));
    std::sort(ms.begin(), ms.end());
    printf("{\"writing\": 1, \"history\": %d, \"read_tps\": %.1f, \"step_ms\": %.1f, \"p90_ms\": %.1f, \"total_tps\": %.1f, \"legacy\": true}\n", history, history * 1000 / read, ms[steps / 2], ms[steps * 9 / 10], 1000 / ms[steps / 2]);
  }
  return 0;
} catch (const std::exception& e) {
  fprintf(stderr, "%s\n", e.what());
  return 1;
}
