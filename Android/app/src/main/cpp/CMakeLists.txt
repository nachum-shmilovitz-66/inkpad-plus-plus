# libinkpad.so: Inkpad's Android half of Scintilla (drawing, windows, input) and its JNI entry points,
# linked with the engine scripts/build-deps-android.sh builds from vendor/.
cmake_minimum_required(VERSION 3.22)
project(inkpad CXX)

set(SCINTILLA ${INKPAD_REPOSITORY}/vendor/upstream/scintilla)
set(DEPS ${INKPAD_REPOSITORY}/build/android-deps)
if(NOT EXISTS ${DEPS}/${ANDROID_ABI}/libscintilla.a)
  message(FATAL_ERROR "The engine is not built for ${ANDROID_ABI}: run scripts/build-deps-android.sh")
endif()

add_library(inkpad SHARED Bridge.cpp PlatAndroid.cpp ScintillaAndroid.cpp Jni.cpp)
target_compile_features(inkpad PRIVATE cxx_std_17)
target_compile_options(inkpad PRIVATE -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden -fstack-protector-strong
  -ftrivial-auto-var-init=zero -D_LIBCPP_HARDENING_MODE=_LIBCPP_HARDENING_MODE_FAST -include stdint.h)
target_include_directories(inkpad PRIVATE ${DEPS}/include)
target_include_directories(inkpad SYSTEM PRIVATE ${SCINTILLA}/include ${SCINTILLA}/src)
# BoostRegexLocale.o runs from a global constructor nothing refers to, so the archive is taken whole.
target_link_libraries(inkpad PRIVATE
  -Wl,--whole-archive ${DEPS}/${ANDROID_ABI}/libscintilla.a -Wl,--no-whole-archive
  ${DEPS}/${ANDROID_ABI}/liblexilla.a ${DEPS}/${ANDROID_ABI}/libuchardet.a log)
# 16 KB pages: required of new devices' libraries.
target_link_options(inkpad PRIVATE -Wl,-z,max-page-size=16384 -Wl,--gc-sections)
