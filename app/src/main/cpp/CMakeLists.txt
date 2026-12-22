cmake_minimum_required(VERSION 3.22.1)
project(betterairplay C CXX)

# -O2 auch im Debug-Build, sonst kostet der ALAC-Decoder auf schwachen Sticks spürbar Rechenzeit.
# Die übernommenen Quellen erzeugen harmlose Warnungen, daher -w.
add_compile_options(-O2 -w -fvisibility=hidden)
add_link_options(-Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--exclude-libs,ALL)

# FairPlay-Schlüssel (playfair aus RPiPlay, GPL-3.0)
add_library(playfair SHARED
    fairplay_jni.c
    playfair/playfair.c
    playfair/omg_hax.c
    playfair/hand_garble.c
    playfair/modified_md5.c
    playfair/sap_hash.c)
target_compile_options(playfair PRIVATE -fno-strict-aliasing)

# ALAC-Decoder von Apple (Apache-2.0)
add_library(alac SHARED
    alac_jni.cpp
    alac/ALACDecoder.cpp
    alac/ALACBitUtilities.c
    alac/ag_dec.c
    alac/dp_dec.c
    alac/matrix_dec.c
    alac/EndianPortable.c)
target_compile_options(alac PRIVATE -fno-strict-aliasing)
target_include_directories(alac PRIVATE alac)
