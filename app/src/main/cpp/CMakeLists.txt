cmake_minimum_required(VERSION 3.22.1)
project(mika_native)

# Build 75: encoder PNG nativo da foto da tela virtual.
# O mikarun segue pré-compilado em jniLibs/arm64-v8a; esta é a primeira lib
# compilada no build.
add_library(mika_screen_encoder SHARED
    screen_encoder/fast_png_encoder.cpp
)

target_compile_options(mika_screen_encoder PRIVATE
    -O3
    -fvisibility=hidden
)

# Alinhamento de página 16 KB (Android 15+).
if(CMAKE_VERSION VERSION_GREATER_EQUAL "3.13")
    target_link_options(mika_screen_encoder PRIVATE
        "-Wl,-z,max-page-size=16384"
    )
else()
    set_target_properties(mika_screen_encoder PROPERTIES
        LINK_FLAGS "-Wl,-z,max-page-size=16384"
    )
endif()

target_link_libraries(mika_screen_encoder
    jnigraphics
    z
)
