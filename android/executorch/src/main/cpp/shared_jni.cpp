// org.experimentalmachines.execuserve.sharedstep.Native: SharedStep and a tokenizer behind one handle.
#include <jni.h>

#include <algorithm>
#include <functional>
#include <stdexcept>
#include <unordered_set>

#include <executorch/extension/llm/runner/llm_runner_helper.h>
#include <executorch/extension/module/module.h>
#include <executorch/extension/threadpool/threadpool.h>

#include "shared_step.h"

using execuserve::SharedStep;

namespace {

struct Held {
  std::unique_ptr<SharedStep> step;
  std::unique_ptr<tokenizers::Tokenizer> words;
};

Held& of(jlong handle) { return *reinterpret_cast<Held*>(handle); }

// Runs `work`, turning a C++ failure into a Java one: an exception that crossed the border would end the process.
template <class T>
T guarded(JNIEnv* env, T otherwise, const std::function<T()>& work) {
  try {
    return work();
  } catch (const std::exception& e) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    return otherwise;
  }
}
void guarded(JNIEnv* env, const std::function<void()>& work) { guarded<int>(env, 0, [&] { work(); return 0; }); }

std::string text(JNIEnv* env, jstring s) {
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string out(c);
  env->ReleaseStringUTFChars(s, c);
  return out;
}

std::vector<jint> ints(JNIEnv* env, jintArray a) {
  std::vector<jint> out(env->GetArrayLength(a));
  env->GetIntArrayRegion(a, 0, static_cast<jsize>(out.size()), out.data());
  return out;
}

template <class C>
jintArray array(JNIEnv* env, const C& values) {
  const std::vector<jint> v(values.begin(), values.end());
  jintArray out = env->NewIntArray(static_cast<jsize>(v.size()));
  if (out) env->SetIntArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
  return out;
}

}  // namespace

#define NATIVE(type, name) extern "C" JNIEXPORT type JNICALL Java_org_experimentalmachines_execuserve_sharedstep_Native_##name

NATIVE(jint, contextOf)(JNIEnv* env, jobject, jstring model) {
  return guarded<jint>(env, 0, [&]() -> jint {
    executorch::extension::Module m(text(env, model), executorch::extension::Module::LoadMode::Mmap);
    // As SharedStep does, and before anything else: what comes after a failed load would load the file again unchecked.
    if (m.load(executorch::runtime::Program::Verification::InternalConsistency) != executorch::runtime::Error::Ok) throw std::runtime_error("This file is damaged or not a model.");
    auto names = m.method_names();
    if (!names.ok()) throw std::runtime_error("This file is damaged or not a model.");
    if (!names->count("get_shared_step")) return 0;
    auto length = m.execute("get_max_context_len");
    if (!length.ok()) throw std::runtime_error("This model does not say how much it can read.");
    const auto n = length->at(0).tryToInt();
    if (!n.ok() || *n < 1 || *n > INT32_MAX) throw std::runtime_error("This file is damaged: its get_max_context_len cannot be.");
    return static_cast<jint>(*n);
  });
}

NATIVE(jlong, open)(JNIEnv* env, jobject, jstring model, jstring tokenizer, jint threads) {
  return guarded<jlong>(env, 0, [&] {
    auto held = std::make_unique<Held>();
    held->words = executorch::extension::llm::load_tokenizer(text(env, tokenizer));
    if (!held->words) throw std::runtime_error("The tokenizer could not be read.");
    held->step = std::make_unique<SharedStep>(text(env, model), threads);
    return reinterpret_cast<jlong>(held.release());
  });
}

NATIVE(void, close)(JNIEnv*, jobject, jlong handle) { delete &of(handle); }

NATIVE(jlongArray, facts)(JNIEnv* env, jobject, jlong handle) {
  const SharedStep& s = *of(handle).step;
  const jlong v[] = {execuserve::kPage, s.page_bytes(), s.state_bytes(), s.max_tokens(), s.max_rows(), static_cast<jlong>(executorch::extension::threadpool::get_threadpool()->get_thread_count())};
  jlongArray out = env->NewLongArray(std::size(v));
  if (out) env->SetLongArrayRegion(out, 0, std::size(v), v);
  return out;
}

NATIVE(jintArray, endTokens)(JNIEnv* env, jobject, jlong handle) {
  std::unordered_set<int64_t> ends = of(handle).step->end_tokens();
  if (ends.empty()) ends.insert(static_cast<int64_t>(of(handle).words->eos_tok()));
  return array(env, ends);
}

NATIVE(jintArray, encode)(JNIEnv* env, jobject, jlong handle, jbyteArray utf8) {
  return guarded<jintArray>(env, nullptr, [&] {
    std::string s(env->GetArrayLength(utf8), '\0');
    env->GetByteArrayRegion(utf8, 0, static_cast<jsize>(s.size()), reinterpret_cast<jbyte*>(s.data()));
    auto ids = of(handle).words->encode(s, 0, 0);
    if (!ids.ok()) throw std::runtime_error("The text could not be split into tokens.");
    // Gemma 3's tokenizer has one more token than its text model, <image_soft_token>. In a step it would stop everyone.
    const uint64_t known = of(handle).step->vocab();
    if (std::any_of(ids->begin(), ids->end(), [&](uint64_t id) { return id >= known; })) throw std::runtime_error("The text holds a special token this model does not know.");
    return array(env, *ids);
  });
}

NATIVE(jbyteArray, decode)(JNIEnv* env, jobject, jlong handle, jint previous, jint token) {
  return guarded<jbyteArray>(env, nullptr, [&] {
    auto s = of(handle).words->decode(previous, token);
    if (!s.ok()) throw std::runtime_error("The model wrote a token its tokenizer does not know.");
    jbyteArray out = env->NewByteArray(static_cast<jsize>(s->size()));
    if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(s->size()), reinterpret_cast<const jbyte*>(s->data()));
    return out;
  });
}

NATIVE(jint, newPage)(JNIEnv* env, jobject, jlong handle) { return guarded<jint>(env, -1, [&] { return of(handle).step->new_page(); }); }
NATIVE(void, freePage)(JNIEnv* env, jobject, jlong handle, jint page) { guarded(env, [&] { of(handle).step->free_page(page); }); }
NATIVE(jint, newState)(JNIEnv* env, jobject, jlong handle) { return guarded<jint>(env, -1, [&] { return of(handle).step->new_state(); }); }
NATIVE(void, copyState)(JNIEnv* env, jobject, jlong handle, jint from, jint to) { guarded(env, [&] { of(handle).step->copy_state(from, to); }); }
NATIVE(void, freeState)(JNIEnv* env, jobject, jlong handle, jint state) { guarded(env, [&] { of(handle).step->free_state(state); }); }

NATIVE(jintArray, step)(JNIEnv* env, jobject, jlong handle, jintArray tokens, jintArray pages, jintArray shape, jfloatArray picks) {
  return guarded<jintArray>(env, nullptr, [&] {
    const auto ids = ints(env, tokens), table = ints(env, pages), shapes = ints(env, shape);
    std::vector<jfloat> wants(env->GetArrayLength(picks));
    env->GetFloatArrayRegion(picks, 0, static_cast<jsize>(wants.size()), wants.data());
    const size_t n = shapes.size() / 6;
    if (wants.size() != n * 2) throw std::invalid_argument("runs and picks disagree");
    std::vector<execuserve::Run> runs(n);
    std::vector<execuserve::Keep> keeps;
    std::vector<execuserve::Pick> chosen;
    int row = 0;
    size_t page = 0;
    for (size_t i = 0; i < n; ++i) {
      const jint* s = &shapes[i * 6];  // tokens, position, pages, state, keepAfter, keepIn
      if (s[2] < 0 || page + s[2] > table.size()) throw std::invalid_argument("runs and pages disagree");
      runs[i].count = s[0];
      runs[i].position = s[1];
      runs[i].pages.assign(table.begin() + page, table.begin() + page + s[2]);
      runs[i].state = s[3];
      if (s[4] > 0) keeps.push_back({row + s[4] - 1, s[5]});
      row += s[0];
      page += s[2];
      if (wants[i * 2 + 1] >= 0) chosen.push_back({row - 1, wants[i * 2], 1.0f, wants[i * 2 + 1]});
    }
    return array(env, of(handle).step->step({ids.begin(), ids.end()}, runs, keeps, chosen));
  });
}
