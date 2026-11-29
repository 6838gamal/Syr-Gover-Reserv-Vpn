#include <flutter/dart_project.h>
#include <flutter/flutter_view_controller.h>
#include <windows.h>

#include <algorithm>
#include <string>
#include <vector>

#include "flutter_window.h"
#include "utils.h"

// =============================================================================
// Helpers
// =============================================================================

static bool HasArg(const std::vector<std::string>& args, const char* flag) {
  return std::find(args.begin(), args.end(), flag) != args.end();
}

// =============================================================================
// wWinMain
// =============================================================================

int APIENTRY wWinMain(_In_ HINSTANCE instance, _In_opt_ HINSTANCE prev,
                      _In_ wchar_t* command_line, _In_ int show_command) {
  std::vector<std::string> command_line_arguments = GetCommandLineArguments();

  const bool tunnel_mode = HasArg(command_line_arguments, "--tun");
  const bool elevated_mode = HasArg(command_line_arguments, "--elevated");

  // ── Single-instance Mutex ────────────────────────────────────────────────
  HANDLE hMutex = CreateMutexW(
      nullptr, TRUE,
      tunnel_mode ? L"DefyxVPN_TunnelInstance" : L"DefyxVPN_SingleInstance");

  const DWORD last_error = GetLastError();

  // تخطَّ فحص الـ single-instance عند الرفع (elevated) لأن العملية الأصلية
  // قد لا تكون قد انتهت بعد
  if (!elevated_mode && last_error == ERROR_ALREADY_EXISTS) {
    if (!tunnel_mode) {
      HWND hwnd = FindWindowW(nullptr, L"DefyxVPN");
      if (hwnd) {
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
      }
    }
    if (hMutex) CloseHandle(hMutex);
    return 0;
  }

  // ── Console attach (للتشخيص) ─────────────────────────────────────────────
  if (!::AttachConsole(ATTACH_PARENT_PROCESS) && ::IsDebuggerPresent()) {
    CreateAndAttachConsole();
  }

  // ── COM init ─────────────────────────────────────────────────────────────
  ::CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

  // ── Dart project ─────────────────────────────────────────────────────────
  flutter::DartProject project(L"data");
  project.set_dart_entrypoint_arguments(std::move(command_line_arguments));

  // ── Window ───────────────────────────────────────────────────────────────
  FlutterWindow window(project, tunnel_mode);
  Win32Window::Point origin(10, 10);
  Win32Window::Size size(400, 700);

  const wchar_t* window_title =
      tunnel_mode ? L"DefyxVPN Tunnel" : L"DefyxVPN";

  if (!window.Create(window_title, origin, size)) {
    ::CoUninitialize();
    if (hMutex) {
      ReleaseMutex(hMutex);
      CloseHandle(hMutex);
    }
    return EXIT_FAILURE;
  }

  // ✅ لا تُغلق العملية عند إغلاق النافذة — التحكم من Dart عبر window_manager
  window.SetQuitOnClose(false);

  // ── Message loop ─────────────────────────────────────────────────────────
  ::MSG msg;
  while (::GetMessage(&msg, nullptr, 0, 0)) {
    ::TranslateMessage(&msg);
    ::DispatchMessage(&msg);
  }

  // ── Cleanup ──────────────────────────────────────────────────────────────
  ::CoUninitialize();
  if (hMutex) {
    ReleaseMutex(hMutex);
    CloseHandle(hMutex);
  }
  return EXIT_SUCCESS;
}
