cmake_minimum_required(VERSION 3.22.1)

project("hamburger_native")

# 添加 C++ 源文件
add_library(
        hamburger_native
        SHARED
        native_file_scanner.cpp
)

# 查找并链接 Android 日志库
find_library(
        log-lib
        log
)

# 链接库
target_link_libraries(
        hamburger_native
        ${log-lib}
)
