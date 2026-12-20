cmake_minimum_required(VERSION 3.22.1)
project(aethervm_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    aethervm_native
    SHARED
    native_probe.cpp
    native_launcher.cpp
    native_display.cpp
    native_audio.cpp
)

find_library(log-lib log)
find_library(android-lib android)
find_library(egl-lib EGL)
find_library(glesv3-lib GLESv3)
find_library(aaudio-lib aaudio)

# Android 15/16 16KB page-size alignment compliance
target_link_options(aethervm_native PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(
    aethervm_native
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${glesv3-lib}
    ${aaudio-lib}
)
