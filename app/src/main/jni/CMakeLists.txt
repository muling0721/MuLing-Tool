cmake_minimum_required(VERSION 3.22.1)

# 静态链接 C++ 运行时：libc++_shared.so 会跟 ffmpeg-kit 自带的那份重名，
# 打包时被 NDK 版本覆盖会让 ffmpeg 的库加载失败（缺 __gxx_personality_v0）
set(ANDROID_STL c++_static CACHE STRING "Android STL" FORCE)

project(ncmdump)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(ncmdump SHARED
    ncmcrypt.cpp
    aes.cpp
    cJSON.cpp
    ncm_jni.cpp
    preload.cpp
)

target_include_directories(ncmdump PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

find_library(log-lib log)
find_library(dl-lib dl)
target_link_libraries(ncmdump ${log-lib} ${dl-lib})
