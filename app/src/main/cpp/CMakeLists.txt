cmake_minimum_required(VERSION 3.22.1)
project(memscan CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(memscan SHARED memscan.cpp)
target_compile_options(memscan PRIVATE -O2 -Wall)

find_library(log-lib log)
target_link_libraries(memscan ${log-lib})
