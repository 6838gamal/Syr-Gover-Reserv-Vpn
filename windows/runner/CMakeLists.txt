cmake_minimum_required(VERSION 3.14)
project(runner LANGUAGES CXX)

add_executable(${BINARY_NAME} WIN32
  "flutter_window.cpp"
  "dxcore_bridge.cpp"
  "registry_manager.cpp"
  "vpn_channel_handler.cpp"
  "main.cpp"
  "utils.cpp"
  "win32_window.cpp"
  "system_tray.cpp"
  "${FLUTTER_MANAGED_DIR}/generated_plugin_registrant.cc"
  "Runner.rc"
)

# ✅ تضمين المانيفست قبل التوقيع
set_target_properties(${BINARY_NAME} PROPERTIES
  LINK_FLAGS "/MANIFEST:EMBED /MANIFESTINPUT:${CMAKE_CURRENT_LIST_DIR}/runner.exe.manifest"
)

apply_standard_settings(${BINARY_NAME})

target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION=\"${FLUTTER_VERSION}\"")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_MAJOR=${FLUTTER_VERSION_MAJOR}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_MINOR=${FLUTTER_VERSION_MINOR}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_PATCH=${FLUTTER_VERSION_PATCH}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_BUILD=${FLUTTER_VERSION_BUILD}")

target_compile_definitions(${BINARY_NAME} PRIVATE "NOMINMAX")

target_link_libraries(${BINARY_NAME} PRIVATE flutter flutter_wrapper_app)
target_link_libraries(${BINARY_NAME} PRIVATE "dwmapi.lib")
target_link_libraries(${BINARY_NAME} PRIVATE "bcrypt.lib")
target_include_directories(${BINARY_NAME} PRIVATE "${CMAKE_SOURCE_DIR}")

add_dependencies(${BINARY_NAME} flutter_assemble)

set(DXCORE_DLL_PATH "${CMAKE_CURRENT_LIST_DIR}/DXcore.dll")
if (EXISTS "${DXCORE_DLL_PATH}")
  add_custom_command(TARGET ${BINARY_NAME} POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
      "${DXCORE_DLL_PATH}"
      "$<TARGET_FILE_DIR:${BINARY_NAME}>/DXcore.dll"
  )
else()
  message(WARNING "DXcore.dll not found at ${DXCORE_DLL_PATH}; skipping copy.")
endif()

set(GATEWAY_KEY_FILE "${CMAKE_CURRENT_LIST_DIR}/WINDOWS_KEY.txt")
if(EXISTS "${GATEWAY_KEY_FILE}")
  file(READ "${GATEWAY_KEY_FILE}" _GATEWAY_KEY_RAW)
  string(REGEX REPLACE "[ \t\r\n]+" "" WINDOWS_GATEWAY_KEY_STRIPPED "${_GATEWAY_KEY_RAW}")
  configure_file(
    "${CMAKE_CURRENT_LIST_DIR}/windows_key_generated.h.in"
    "${CMAKE_CURRENT_BINARY_DIR}/windows_key_generated.h"
    @ONLY
  )
else()
  message(WARNING "WINDOWS_KEY.txt not found; gateway key will be empty.")
  file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/windows_key_generated.h"
    "#pragma once\nstatic const char kWindowsGatewayKey[] = \"\";\n")
endif()
target_include_directories(${BINARY_NAME} PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
