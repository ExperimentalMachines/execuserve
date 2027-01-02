// One forward pass shared by any number of requests, on the CPU.
//
// The exported graph (tools/executorch/shared) keeps no history. Its two operators, execuserve::attend and
// execuserve::short_conv, find what each token may see here: pages of 8-bit keys and values, and the last inputs of each
// convolution. Which page belongs to which request, what is reused and what is dropped is decided above, in Kotlin
// (shared/engine PagePool); this file only stores and computes. The split is vLLM's: a scheduler that hands the worker page
// numbers (vllm/v1/core/kv_cache_manager.py), without its attention over gathered pages, which a CPU does not need: a
// request's pages are simply visited in order.
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <unordered_set>
#include <vector>

namespace execuserve {

constexpr int kPage = 16;  // tokens a page holds; vLLM's default block size
constexpr int kNotANumber = -1;  // in place of a token; SharedSession.NOT_A_NUMBER

struct Layer {
  bool conv = false;
  int kv_heads = 0, head_dim = 0, window = 0;  // attention; window 0 keeps everything
  int dim = 0, taps = 0;                       // convolution
};

// Consecutive tokens of one request inside a step.
struct Run {
  int count = 0;
  int position = 0;             // of its first token
  int state = -1;               // the request's convolution state, -1 for models without one
  std::vector<int32_t> pages;   // covering positions [0, position + count)
};

struct Keep {  // copy the convolution state as it stands after token `row` of the step into `state`
  int row, state;
};

struct Pick {  // choose the next token after `row`
  int row;
  float temperature, top_p;
  float coin;  // uniform in [0, 1), drawn by the caller so that a seed gives the same text in any batch
};

// Threads for a step when nobody chose a number: one for each large core, as ExecuTorch counts them, which is the fastest
// where they are most of a phone's cores (Galaxy S24 Ultra, 6 of 8, hot: 135 tokens/s for eight replies, 122 on all 8).
// Where they are fewer than half, the small ones add more than they hold up (Galaxy A16, 2 of 8: 59 with 8 threads, 48 with
// 2), but for a single token (17 and 19).
inline int threads_for(int tokens, int large, int all) { return large * 2 < all && tokens > 1 ? all : large; }

class SharedStep {
 public:
  // threads 0 chooses by threads_for, another number is the number; either may replace the process's pool, so no other model
  // may be open. A negative number leaves the pool as it is, for a model beside others.
  // It is the most: a step uses fewer when Android allows the process fewer cores. Throws std::runtime_error, also for a
  // file whose description of itself cannot be true.
  SharedStep(const std::string& model, int threads);
  ~SharedStep();

  int page_bytes() const;
  int state_bytes() const;   // 0 for models without convolution layers
  int vocab() const;
  int max_tokens() const;
  int max_rows() const;
  const std::vector<Layer>& layers() const;
  const std::unordered_set<int64_t>& end_tokens() const;  // as the export names them; may be empty

  int new_page();                 // throws when memory runs out
  void free_page(int page);
  int new_state();                // zeroed: the state before a first token
  void copy_state(int from, int to);
  void free_state(int state);

  // Runs `tokens`, the runs' tokens one after another, and returns one token per pick, or kNotANumber where the model computed
  // something that is not one: that concerns its request alone.
  std::vector<int32_t> step(const std::vector<int64_t>& tokens, const std::vector<Run>& runs, const std::vector<Keep>& keeps, const std::vector<Pick>& picks);
  // The logits behind the last step's picks, [picks, vocab], valid until the next step.
  const float* logits() const;

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};

}  // namespace execuserve
