cmake_minimum_required(VERSION 3.22.1)
project(mpf_runtime C)

# MPF_LUAJIT_SRC points at the vendored LuaJIT tree (third_party/luajit).
# The mpf CLI passes it at build time and cross-compiles LuaJIT per ABI
# using LuaJIT's own Makefile (TARGET_SYS=Android), producing
# libluajit.a which this target links. Building LuaJIT's sources directly
# here is avoided on purpose: its headers (lj_bcdef.h etc.) are generated
# by buildvm during its own build.
if(NOT DEFINED MPF_LUAJIT_LIB)
    message(FATAL_ERROR
        "MPF_LUAJIT_LIB not set. Build via the mpf CLI "
        "(mpf build android), which cross-compiles LuaJIT first.")
endif()

add_library(luajit STATIC IMPORTED)
set_target_properties(luajit PROPERTIES IMPORTED_LOCATION "${MPF_LUAJIT_LIB}")

add_library(mpf_runtime SHARED mpf_runtime.c)
target_include_directories(mpf_runtime PRIVATE "${MPF_LUAJIT_SRC}/src")
target_link_libraries(mpf_runtime luajit log)
