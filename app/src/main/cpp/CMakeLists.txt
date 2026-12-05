cmake_minimum_required(VERSION 3.22.1)
project(oanvision CXX)

add_library(oanvision SHARED vision.cpp)

find_library(log-lib log)
target_link_libraries(oanvision ${log-lib})

# 16 КБ сторінки (Android 15+ на нових пристроях, у т.ч. Xiaomi 17)
target_link_options(oanvision PRIVATE "-Wl,-z,max-page-size=16384")
