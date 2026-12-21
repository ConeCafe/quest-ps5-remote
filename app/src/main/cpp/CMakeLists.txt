cmake_minimum_required(VERSION 3.22.1)
project(quest_ps5_xr LANGUAGES CXX)

find_package(OpenXR REQUIRED CONFIG)

add_library(quest_ps5_xr SHARED
    xr_cinema.cpp
)

target_link_libraries(quest_ps5_xr
    android
    EGL
    GLESv3
    log
    OpenXR::openxr_loader
)
