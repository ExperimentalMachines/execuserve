# Shared-step models

A shared step serves any number of conversations from one file (see `docs/many-users.md`). This folder exports one, and the C++ side is in `android/executorch/src/main/cpp`.

## Export

```sh
PYTHONPATH=<ExecuPack checkout> python export_shared.py <Hugging Face snapshot folder> Llama-3.2-1B-Instruct-shared-8da4w-gptq.pte --codes llama-codes-gptq.pt
```

Without `--codes` the weights are rounded instead of calibrated. `shared` in the file's name is how the app tells it from a one-conversation export; put `tokenizer.json` beside it. Exported so far: SmolLM2, Llama 3.2, Gemma 3, Qwen3 and LFM2.5.

## Native library

ExecuTorch v1.6.0 first, installed to a prefix, then ours against it. Before that, `git -C executorch/backends/xnnpack/third-party/pthreadpool apply $PWD/android/executorch/src/main/cpp/pthreadpool.patch`: it is google/pthreadpool d9ecbfe94, which ExecuTorch does not have yet. The engine uses as many threads as Android allows the app cores, and without the fix a pool told to use fewer skips part of the work. An Android build against an unpatched ExecuTorch stops with an error. With `T="-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31"`:

```sh
cmake -S executorch -B et -G Ninja $T -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=$PWD/et/install \
  -DEXECUTORCH_ENABLE_PROGRAM_VERIFICATION=ON -DEXECUTORCH_ENABLE_LOGGING=ON \
  -DEXECUTORCH_BUILD_XNNPACK=ON -DEXECUTORCH_BUILD_KERNELS_OPTIMIZED=ON -DEXECUTORCH_BUILD_KERNELS_QUANTIZED=ON -DEXECUTORCH_BUILD_KERNELS_LLM=ON \
  -DEXECUTORCH_BUILD_EXTENSION_MODULE=ON -DEXECUTORCH_BUILD_EXTENSION_TENSOR=ON -DEXECUTORCH_BUILD_EXTENSION_DATA_LOADER=ON \
  -DEXECUTORCH_BUILD_EXTENSION_FLAT_TENSOR=ON -DEXECUTORCH_BUILD_EXTENSION_NAMED_DATA_MAP=ON -DEXECUTORCH_BUILD_EXTENSION_RUNNER_UTIL=ON \
  -DEXECUTORCH_BUILD_EXTENSION_LLM=ON -DEXECUTORCH_BUILD_EXTENSION_LLM_RUNNER=ON
cmake --build et --target install
cmake -S android/executorch/src/main/cpp -B shared -G Ninja $T -DANDROID_STL=c++_static -DEXECUTORCH_INSTALL=$PWD/et/install
cmake --build shared
```

A model file is input like any other. Our operators check every number and size in it before they touch memory, and with `EXECUTORCH_ENABLE_PROGRAM_VERIFICATION` ExecuTorch checks the program itself before it follows it; without the option a damaged program can crash the app.

`shared/libexecuserve_shared.so` goes to `android/executorch/src/main/jniLibs/arm64-v8a/`. For a release `build_libs.py` builds it beside the other libraries, from the same pinned sources, and `assemble.sh` puts it there. The patch is then in the library for one-conversation models too: give that a new version in `assemble.sh` and `gradle/libs.versions.toml`, and check such a model again. Without `$T` the same commands build it for the desktop, where `jvm/devserver --native` loads it.

## Checks

```sh
shared/shared_check mix <model.pte> <ids.i64> 12 1      # twelve requests alone and mixed at random must give the same numbers
shared/shared_check pool 4 2                            # a pool told to use fewer threads must do all of the work once
adb shell 'cd /data/local/tmp && taskset 3 ./shared_check mix <model.pte> <ids.i64> 12 1'  # the first again on a phone, with two cores
shared/shared_check logits <model.pte> <ids.i64> <out.f32>  # every token's logits, to compare with Hugging Face
python tools/executorch/shared/check_damaged.py shared/shared_check <model.pte> --flips 200  # damaged copies must be refused, not crash
```
