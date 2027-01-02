# The shared-step engine and its command-line check. Needs an installed ExecuTorch (tools/executorch/shared/README.md):
#   cmake -B build -DEXECUTORCH_INSTALL=<prefix> [-DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake ...]
cmake_minimum_required(VERSION 3.24)
project(execuserve_shared CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()
list(APPEND CMAKE_FIND_ROOT_PATH ${EXECUTORCH_INSTALL})
find_package(executorch CONFIG REQUIRED PATHS ${EXECUTORCH_INSTALL} NO_CMAKE_FIND_ROOT_PATH)

add_library(shared_step STATIC shared_step.cpp)
set_target_properties(shared_step PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_options(shared_step PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(shared_step PUBLIC executorch extension_module_static extension_tensor extension_data_loader extension_threadpool)
# ExecuTorch's own package keeps the whole archive of its kernel libraries, whose static initialisers register them.
target_link_libraries(shared_step PUBLIC optimized_native_cpu_ops_lib quantized_ops_lib xnnpack_backend)

add_executable(shared_check shared_check.cpp)
# custom_ops: the attention of one-conversation exports, which the legacy mode times.
target_link_libraries(shared_check PRIVATE $<LINK_LIBRARY:WHOLE_ARCHIVE,shared_step> $<LINK_LIBRARY:WHOLE_ARCHIVE,custom_ops>)

# What the app and the desktop server load: only the JNI entry points are visible, so a second ExecuTorch in the same
# process (the AAR's, for one-conversation models) keeps its own registry and thread pool.
add_library(execuserve_shared SHARED shared_jni.cpp)
if(NOT ANDROID)
  find_package(JNI REQUIRED)
  target_include_directories(execuserve_shared PRIVATE ${JNI_INCLUDE_DIRS})
endif()
target_link_libraries(execuserve_shared PRIVATE $<LINK_LIBRARY:WHOLE_ARCHIVE,shared_step> extension_llm_runner tokenizers::tokenizers)
set_target_properties(execuserve_shared PROPERTIES CXX_VISIBILITY_PRESET hidden)
if(ANDROID)
  target_link_libraries(execuserve_shared PRIVATE log)
  target_link_options(execuserve_shared PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -Wl,--gc-sections -s)
endif()
