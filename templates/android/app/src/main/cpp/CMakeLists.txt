cmake_minimum_required(VERSION 3.22.1)
project(mpf_runtime C)

# MPF_LUAJIT_SRC points at the headers dir prepared by the mpf CLI
# (flat *.h from the LuaJIT build, including buildvm-generated headers);
# MPF_LUAJIT_LIB points at the cross-compiled libluajit.a for this ABI.
# LuaJIT is cross-compiled per ABI with its own Makefile; building its
# sources directly here is avoided on purpose.
if(NOT DEFINED MPF_LUAJIT_LIB)
    message(FATAL_ERROR
        "MPF_LUAJIT_LIB not set. Build via the mpf CLI "
        "(mpf build android), which cross-compiles LuaJIT first.")
endif()

add_library(luajit STATIC IMPORTED)
set_target_properties(luajit PROPERTIES IMPORTED_LOCATION "${MPF_LUAJIT_LIB}")

add_library(mpf_runtime SHARED mpf_runtime.c)
target_include_directories(mpf_runtime PRIVATE "${MPF_LUAJIT_SRC}")
target_link_libraries(mpf_runtime luajit log dl m)
