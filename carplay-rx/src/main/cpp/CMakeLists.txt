cmake_minimum_required(VERSION 3.22)
project(carbridge_apac LANGUAGES CXX)

# Upstream's standalone channel decoder only. No platform hooks or reference binaries.
file(GLOB APAC_SOURCES CONFIGURE_DEPENDS apac_decoder/src/*.cpp)
add_library(carbridge_apac SHARED ApacJni.cpp ${APAC_SOURCES})
target_compile_features(carbridge_apac PRIVATE cxx_std_11)
target_include_directories(carbridge_apac PRIVATE apac_decoder/include)
target_compile_options(carbridge_apac PRIVATE -O2 -fno-exceptions -fno-rtti -fvisibility=hidden)
target_link_options(carbridge_apac PRIVATE -Wl,-z,max-page-size=16384)
