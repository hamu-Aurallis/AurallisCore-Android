cmake_minimum_required(VERSION 3.22.1)
project(aurallis_android LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(aurallis_android SHARED
    android_jni.cpp
    dr_flac_impl.cpp
    uac2_usb_driver.cpp
    aurallis/amp_model.cpp
    aurallis/cuda_fir_stub.cpp
    aurallis/dsp.cpp
    aurallis/fft_fir.cpp
    aurallis/modulation.cpp
    aurallis/nonuniform_fir.cpp
    aurallis/reference_fir.cpp
)

target_include_directories(aurallis_android PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/aurallis
)

target_compile_options(aurallis_android PRIVATE
    -O3
    -fno-fast-math
    -fvisibility=hidden
    -Wall
    -Wno-unused-parameter
)

find_library(log-lib log)
find_library(aaudio-lib aaudio)
target_link_libraries(aurallis_android PRIVATE ${log-lib} ${aaudio-lib})

# Android 15+ 16 KB ELF page-size alignment compliance
target_link_options(aurallis_android PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
