#include <flutter/dart_project.h>
#include <flutter/flutter_view_controller.h>
#include <windows.h>

#include <algorithm>
#include <string>
#include <vector>

#include "flutter_window.h"
#include "utils.h"

// مؤشر عام للنافذة الرئيسية للوصول إليها من خارج الحلقة
static HWND g_main_window = nullptr;

int APIENTRY wWinMain(_In_ HINSTANCE instance, _In_opt_ HINSTANCE prev,
                      _In_ wchar_t *command_line, _In_ int show_command)
{
  std::vector<std::string> command_line_arguments = GetCommandLineArguments();

  const bool tunnel_mode =
      std::find(command_line_arguments.begin(), command_line_arguments.end(),
                "--tun") != command_line_arguments.end();

  HANDLE hMutex = CreateMutexW(nullptr, TRUE,
                               tunnel_mode ? L"DefyxVPN_TunnelInstance"
                                           : L"DefyxVPN_SingleInstance");
  if (GetLastError() == ERROR_ALREADY_EXISTS)
  {
    if (!tunnel_mode)
    {
      // إظهار النسخة الموجودة بدلاً من تشغيل نسخة جديدة
      HWND hwnd = FindWindowW(nullptr, L"DefyxVPN");
      if (hwnd)
      {
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
      }
    }
    CloseHandle(hMutex);   // ← مهم: أغلق المقبض قبل الخروج
    return 0;
  }

  if (!::AttachConsole(ATTACH_PARENT_PROCESS) && ::IsDebuggerPresent())
  {
    CreateAndAttachConsole();
  }

  ::CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

  flutter::DartProject project(L"data");
  project.set_dart_entrypoint_arguments(std::move(command_line_arguments));

  FlutterWindow window(project, tunnel_mode);
  Win32Window::Point origin(10, 10);
  Win32Window::Size size(400, 700);

  const wchar_t* window_title = tunnel_mode ? L"DefyxVPN Tunnel" : L"DefyxVPN";
  if (!window.Create(window_title, origin, size))
  {
    ReleaseMutex(hMutex);
    CloseHandle(hMutex);
    return EXIT_FAILURE;
  }

  g_main_window = window.GetHandle();

  // ✅ الأهم: لا تغلق التطبيق عند إغلاق النافذة الرئيسية
  // سيتم التحكم بالإغلاق من Flutter عبر tray_manager
  window.SetQuitOnClose(false);

  ::MSG msg;
  while (::GetMessage(&msg, nullptr, 0, 0))
  {
    ::TranslateMessage(&msg);
    ::DispatchMessage(&msg);
  }

  ::CoUninitialize();
  ReleaseMutex(hMutex);
  CloseHandle(hMutex);
  return EXIT_SUCCESS;
}
