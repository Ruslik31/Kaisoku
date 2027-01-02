cmake_minimum_required(VERSION 3.22.1)
project(kaisoku_quickjs LANGUAGES C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set_property(GLOBAL APPEND PROPERTY JOB_POOLS kaisoku_compile=1 kaisoku_link=1)
set(CMAKE_JOB_POOL_COMPILE kaisoku_compile)
set(CMAKE_JOB_POOL_LINK kaisoku_link)

if(ANDROID)
    set(_kaisoku_ndk_revision "28.2.13676358")
    if(CMAKE_ANDROID_NDK)
        set(_kaisoku_ndk_root "${CMAKE_ANDROID_NDK}")
    else()
        set(_kaisoku_ndk_root "${ANDROID_NDK}")
    endif()
    file(STRINGS "${_kaisoku_ndk_root}/source.properties" _kaisoku_ndk_property
        REGEX "^Pkg.Revision[ \t]*=")
    string(REGEX REPLACE "^Pkg.Revision[ \t]*=[ \t]*" "" _kaisoku_actual_ndk "${_kaisoku_ndk_property}")
    string(STRIP "${_kaisoku_actual_ndk}" _kaisoku_actual_ndk)
    if(NOT _kaisoku_actual_ndk STREQUAL _kaisoku_ndk_revision)
        message(FATAL_ERROR "QuickJS requires Android NDK ${_kaisoku_ndk_revision}; found ${_kaisoku_actual_ndk}")
    endif()
elseif(NOT CMAKE_SYSTEM_NAME STREQUAL "Linux")
    message(FATAL_ERROR "This source build supports Android and Linux JNI hosts")
endif()

file(READ "${CMAKE_CURRENT_SOURCE_DIR}/quickjs/VERSION" _kaisoku_quickjs_version)
string(STRIP "${_kaisoku_quickjs_version}" _kaisoku_quickjs_version)
if(NOT _kaisoku_quickjs_version STREQUAL "2024-02-14")
    message(FATAL_ERROR "Unexpected QuickJS engine version: ${_kaisoku_quickjs_version}")
endif()

add_library(kaisoku_quickjs SHARED
    quickjs/cutils.c
    quickjs/libbf.c
    quickjs/libregexp.c
    quickjs/libunicode.c
    quickjs/quickjs.c
    common/quickjs_version.c
    jni/binding_bridge.c
    jni/exception_util.c
    jni/jni_globals.c
    jni/jni_globals_generated.c
    jni/js_value_util.c
    jni/promise_rejection_handler.c
    jni/quickjs_jni.c
    jni/mapping/jni_types_util.c
    jni/mapping/jobject_to_js_value.c
    jni/mapping/js_value_to_jobject.c
    kaisoku_runtime_revision.c
)

target_include_directories(kaisoku_quickjs PRIVATE quickjs common c-vector jni jni/mapping)
target_compile_definitions(kaisoku_quickjs PRIVATE CONFIG_BIGNUM CONFIG_VERSION="${_kaisoku_quickjs_version}")
set_target_properties(kaisoku_quickjs PROPERTIES
    OUTPUT_NAME quickjs
    NO_SONAME TRUE
    POSITION_INDEPENDENT_CODE ON
)
# Preserve the published Kotlin binding's expected native runtime filename and SONAME.
target_link_options(kaisoku_quickjs PRIVATE "-Wl,-soname,libquickjs.so")

if(ANDROID)
    target_compile_definitions(kaisoku_quickjs PRIVATE CONFIG_ANDROID)
    target_link_libraries(kaisoku_quickjs PRIVATE log m)
    target_link_options(kaisoku_quickjs PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
    )
else()
    find_package(JNI REQUIRED)
    find_package(Threads REQUIRED)
    target_include_directories(kaisoku_quickjs PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(kaisoku_quickjs PRIVATE Threads::Threads m)
endif()
