cmake_minimum_required(VERSION 3.22.1)
project(lg_magic_daemon C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

# Build PIE executable named liblg_magic_daemon.so and copy it to jniLibs/<ABI>/
# so Android PackageManager extracts it into nativeLibraryDir with execute permissions
# even on Android 14 (avoiding SELinux W^X restrictions on app_data_file).
add_executable(lg_magic_daemon
    main.c
    lg_protocol.c
    airmouse.c
    hidraw_scanner.c
    uinput_device.c
)

target_compile_options(lg_magic_daemon PRIVATE
    -Wall
    -Wextra
    -O2
    -fPIE
)

target_link_options(lg_magic_daemon PRIVATE -pie)
target_link_libraries(lg_magic_daemon PRIVATE m)
