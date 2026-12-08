cmake_minimum_required(VERSION 3.22)
project(anlrjni C)

add_library(anlrjni SHARED jni_bridge.c)
target_compile_options(anlrjni PRIVATE -Wall -Wextra)
find_library(log-lib log)
target_link_libraries(anlrjni ${log-lib})
