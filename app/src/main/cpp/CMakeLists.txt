cmake_minimum_required(VERSION 3.22.1)
project(ztpty C)

add_library(ztpty SHARED pty.c ids.c)
target_compile_options(ztpty PRIVATE -Wall -Wextra)
