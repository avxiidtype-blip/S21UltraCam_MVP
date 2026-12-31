cmake_minimum_required(VERSION 3.22.1)
project("ultracam_isp" LANGUAGES CXX)

add_library(ultracam_isp SHARED ultracam_isp.cpp ultracam_raw.cpp)

target_compile_options(ultracam_isp PRIVATE -O3 -ffast-math -std=c++17)

find_library(log-lib log)
target_link_libraries(ultracam_isp ${log-lib})
