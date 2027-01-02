"""Build ExecuTorch v1.6.0's Android native libraries with XNNPACK, Vulkan and QNN on Modal,
with patch_qnn.py applied, the way scripts/build_android_library.sh builds them (its native
half; the Java classes do not change and come from the published AAR). Then the app's own
libexecuserve_shared.so (android/executorch/src/main/cpp) against the same installed build.

    modal run --detach build_libs.py
    modal volume get execuserve-executorch aar-libs/v1.6.0-execuserve ./out

Or on any x86_64 Linux host with Docker, without Modal: docker.py.
"""

from __future__ import annotations

import pathlib
import shutil
import subprocess

import modal

TAG = "v1.6.0"
# The PyTorch the tag pins (torch_pin.py); the build runs its code generators.
TORCH = "2.15.0"
# The QNN headers the backend compiles against. 1.6.0 pins QAIRT 2.51 for its own builds
# (backends/qualcomm/scripts/qnn_config.sh); this stays at 2.37 with the HTP drivers the app
# ships (qnn-runtime 2.39) and the context binaries already exported, so the upgrade changes
# ExecuTorch and not the Qualcomm SDK. 1.6.0 still builds against older SDKs: version guards
# turn off its Flexible Context Binaries (QnnSdkCompatibility.h) and HTP graph splitting
# (HtpContextCustomConfig.cpp), neither of which an export here uses.
QAIRT = "2.37.0.250724"
NDK = "r26c"
VULKAN_SDK = "1.4.341.1"
# XNNPACK's KleidiAI pin at the v1.6.0 tag, whose XNNPACK commit is 1.5.1's
# (backends/xnnpack/third-party/XNNPACK/cmake/DownloadKleidiAI.cmake).
KLEIDIAI = "b87ef9c94f45f11c81a6b1fdaed1b2b45ea58c0c"
HERE = pathlib.Path(__file__).parent

image = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("git", "cmake", "ninja-build", "build-essential", "unzip", "wget", "curl", "xz-utils")
    .run_commands(
        "pip install --upgrade pip",
        f"pip install torch=={TORCH} --index-url https://download.pytorch.org/whl/cpu",
        "pip install pyyaml ruamel.yaml zstd certifi tomli setuptools wheel requests tqdm",
        # ExecuTorch 1.5's CMake uses $<BUILD_LOCAL_INTERFACE:...>, which needs CMake 3.26;
        # Debian bookworm's is 3.25. These land in /usr/local/bin, ahead of /usr/bin.
        "pip install 'cmake>=3.29,<4' ninja && cmake --version | head -1",
        f"curl -sSfL -o /tmp/ndk.zip https://dl.google.com/android/repository/android-ndk-{NDK}-linux.zip"
        f" && unzip -q /tmp/ndk.zip -d /opt && rm /tmp/ndk.zip",
        f"curl -sSfL -o /tmp/qairt.zip https://softwarecenter.qualcomm.com/api/download/software/sdks/"
        f"Qualcomm_AI_Runtime_Community/All/{QAIRT}/v{QAIRT}.zip"
        f" && unzip -q /tmp/qairt.zip -d /opt/qairt-zip && rm /tmp/qairt.zip"
        f" && ls /opt/qairt-zip/qairt/{QAIRT}/include/QNN | head -3",
        # The Vulkan shaders need LunarG's glslc; the NDK's lacks GL_EXT_integer_dot_product.
        # Same source and version floor as ExecuTorch's CI (.ci/scripts/setup-vulkan-linux-deps.sh).
        f"curl -sSfL --retry 3 -o /tmp/vk.tar.xz https://sdk.lunarg.com/sdk/download/{VULKAN_SDK}/linux/"
        f"vulkansdk-linux-x86_64-{VULKAN_SDK}.tar.xz && mkdir -p /opt/vulkansdk"
        f" && tar -C /opt/vulkansdk -xJf /tmp/vk.tar.xz && rm /tmp/vk.tar.xz"
        f" && /opt/vulkansdk/{VULKAN_SDK}/x86_64/bin/glslc --version | head -1",
        # XNNPACK fetches KleidiAI from gitlab.arm.com at configure time, which has answered 502
        # and 504; ARM's GitHub mirror serves the same commit (XNNPACK's pin), handed over as
        # KLEIDIAI_SOURCE_DIR.
        f"curl -sSfL --retry 3 -o /tmp/kai.zip https://github.com/ARM-software/kleidiai/archive/{KLEIDIAI}.zip"
        f" && unzip -q /tmp/kai.zip -d /opt && mv /opt/kleidiai-{KLEIDIAI} /opt/kleidiai && rm /tmp/kai.zip",
    )
    .env({"PATH": f"/opt/vulkansdk/{VULKAN_SDK}/x86_64/bin:/usr/local/bin:/usr/bin:/bin"})
    .add_local_file(HERE / "patch_qnn.py", "/root/patch_qnn.py", copy=True)
    .add_local_dir(HERE / "../../android/executorch/src/main/cpp", "/root/shared_step", copy=True)
)
app = modal.App("execuserve-executorch-android", image=image)
volume = modal.Volume.from_name("execuserve-executorch", create_if_missing=True)
# Google Play refuses a library a 16 KB-page phone cannot map. NDK r26c links with 4 KB pages
# (r28 and later default to 16 KB, but QAIRT 2.37 is tested against r26c). r26c's toolchain file
# appends its own linker flags (--build-id, --no-undefined) to CMAKE_SHARED_LINKER_FLAGS and
# ignores LDFLAGS on a first configure, so the flag goes in as a cache variable (measured on
# r26c: LDFLAGS gave 0x1000, the cache variable 0x4000 with the NDK's flags kept).
PAGE_SIZE_FLAG = "-Wl,-z,max-page-size=16384"


def require_16k(readelf: str, lib: pathlib.Path) -> None:
    """Stops the build when a LOAD segment of [lib] is aligned below 16 KB."""
    headers = subprocess.run([readelf, "-lW", str(lib)], check=True, capture_output=True, text=True).stdout
    aligns = [int(line.split()[-1], 16) for line in headers.splitlines() if line.split()[:1] == ["LOAD"]]
    if not aligns or min(aligns) < 0x4000:
        raise RuntimeError(f"{lib.name}: LOAD alignment {[hex(a) for a in aligns]}, below 16 KB")
    print(f"==> {lib.name}: LOAD alignment {hex(min(aligns))}", flush=True)


@app.function(cpu=(16.0, 16.0), memory=(32 * 1024, 48 * 1024), timeout=3 * 3600, volumes={"/vol": volume}, retries=0)
def build() -> list[str]:
    src = pathlib.Path("/root/executorch")
    run = lambda cmd, **kw: subprocess.run(cmd, check=True, **kw)  # noqa: E731
    run(["git", "clone", "--depth", "1", "--branch", TAG, "--recurse-submodules", "--shallow-submodules",
         "https://github.com/pytorch/executorch.git", str(src)])
    run(["python", "/root/patch_qnn.py", str(src)])
    # The upstream fix that lets a loaded model use fewer threads (shared_step.cpp); ExecuTorch still pins the copy before it.
    run(["git", "apply", "/root/shared_step/pthreadpool.patch"], cwd=src / "backends/xnnpack/third-party/pthreadpool")
    ndk = f"/opt/android-ndk-{NDK}"
    out = "cmake-out-android-arm64-v8a"
    configure = ["cmake", ".", f"-DCMAKE_INSTALL_PREFIX={out}",
         f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake",
         "-DPYTHON_EXECUTABLE=python", "--preset", "android-arm64-v8a", "-DANDROID_PLATFORM=android-26",
         "-DEXECUTORCH_BUILD_EXTENSION_LLM=ON", "-DEXECUTORCH_BUILD_EXTENSION_LLM_RUNNER=ON",
         "-DEXECUTORCH_BUILD_EXTENSION_ASR_RUNNER=ON", "-DEXECUTORCH_BUILD_EXTENSION_TRAINING=ON",
         "-DEXECUTORCH_BUILD_LLAMA_JNI=ON", "-DEXECUTORCH_BUILD_NEURON=OFF",
         "-DEXECUTORCH_BUILD_QNN=ON", f"-DQNN_SDK_ROOT=/opt/qairt-zip/qairt/{QAIRT}",
         "-DEXECUTORCH_BUILD_VULKAN=ON", "-DXNNPACK_ENABLE_ARM_SME2=ON", "-DFLATCC_ALLOW_WERROR=OFF",
         "-DSUPPORT_REGEX_LOOKAHEAD=ON", "-DCMAKE_BUILD_TYPE=Release", "-DKLEIDIAI_SOURCE_DIR=/opt/kleidiai",
         # Checks a model's program before following it (80 to 220 KB of each file); only debug builds do by default.
         "-DEXECUTORCH_ENABLE_PROGRAM_VERIFICATION=ON",
         f"-DCMAKE_SHARED_LINKER_FLAGS={PAGE_SIZE_FLAG}", f"-B{out}"]
    # Configure downloads third-party sources (KleidiAI from gitlab.arm.com answered 504 once);
    # a transient failure there is retried rather than costing the build.
    for attempt in range(3):
        if subprocess.run(configure, cwd=src).returncode == 0:
            break
        print(f"==> configure failed (attempt {attempt + 1}); retrying", flush=True)
    else:
        raise RuntimeError("cmake configure failed three times")
    run(["cmake", "--build", out, "-j", "16", "--target", "install", "--config", "Release"], cwd=src)
    # Its own C++ runtime and the app's minSdk (BuildConfig.MIN_SDK); its CMakeLists.txt asks for 16 KB pages.
    shared = pathlib.Path("/root/shared_step-build")
    run(["cmake", "-S", "/root/shared_step", "-B", str(shared),
         f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake", "-DANDROID_ABI=arm64-v8a",
         "-DANDROID_PLATFORM=android-31", "-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release",
         f"-DEXECUTORCH_INSTALL={src / out}"])
    run(["cmake", "--build", str(shared), "-j", "16"])
    dest = pathlib.Path(f"/vol/aar-libs/{TAG}-execuserve/arm64-v8a")
    dest.mkdir(parents=True, exist_ok=True)
    strip = f"{ndk}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
    built = []
    jni = sorted((src / out / "extension/android").glob("*.so"))
    pairs = [(jni[0], "libexecutorch.so"),
             (src / out / "lib/executorch/backends/qualcomm/libqnn_executorch_backend.so", "libqnn_executorch_backend.so"),
             (shared / "libexecuserve_shared.so", "libexecuserve_shared.so")]
    for path, name in pairs:
        run([strip, "--strip-unneeded", "-o", str(dest / name), str(path)])
        require_16k(f"{ndk}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf", dest / name)
        built.append(f"{name} {(dest / name).stat().st_size}")
    shutil.copy2("/root/patch_qnn.py", dest.parent / "patch_qnn.py")
    (dest.parent / "SOURCE.txt").write_text(
        f"pytorch/executorch {TAG} + patch_qnn.py + pthreadpool.patch; NDK {NDK} with {PAGE_SIZE_FLAG}; QAIRT {QAIRT} headers; "
        "XNNPACK, Vulkan, QNN, LLM JNI; libexecuserve_shared.so from android/executorch/src/main/cpp\n")
    volume.commit()
    print("==> built", built, flush=True)
    return built


@app.local_entrypoint()
def main():
    print(build.remote())
