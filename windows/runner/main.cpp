#include <flutter/dart_project.h>
#include <flutter/flutter_view_controller.h>
#include <windows.h>
#include <shellapi.h>

#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>

#include "flutter_window.h"
#include "utils.h"

#pragma comment(lib, "Shell32.lib")

// =============================================================================
// Helpers
// =============================================================================

static bool HasArg(const std::vector<std::string>& args, const char* flag) {
  return std::find(args.begin(), args.end(), flag) != args.end();
}

static void Log(const char* msg) {
  OutputDebugStringA("[main.cpp] ");
  OutputDebugStringA(msg);
  OutputDebugStringA("\n");
  fprintf(stderr, "[main.cpp] %s\n", msg);
  fflush(stderr);
}

static bool FileExists(const wchar_t* path) {
  const DWORD attrs = GetFileAttributesW(path);
  return attrs != INVALID_FILE_ATTRIBUTES &&
         !(attrs & FILE_ATTRIBUTE_DIRECTORY);
}

static bool IsRunningAsAdmin() {
  BOOL isAdmin = FALSE;
  PSID adminGroup = nullptr;
  SID_IDENTIFIER_AUTHORITY ntAuthority = SECURITY_NT_AUTHORITY;
  if (AllocateAndInitializeSid(&ntAuthority, 2, SECURITY_BUILTIN_DOMAIN_RID,
                                DOMAIN_ALIAS_RID_ADMINS, 0, 0, 0, 0, 0, 0,
                                &adminGroup)) {
    CheckTokenMembership(nullptr, adminGroup, &isAdmin);
    FreeSid(adminGroup);
  }
  return isAdmin != FALSE;
}

// =============================================================================
// wWinMain
// =============================================================================

int APIENTRY wWinMain(_In_ HINSTANCE instance, _In_opt_ HINSTANCE prev,
                      _In_ wchar_t* command_line, _In_ int show_command) {
  std::vector<std::string> command_line_arguments = GetCommandLineArguments();

  const bool tunnel_mode = HasArg(command_line_arguments, "--tun");
  const bool elevated_mode = HasArg(command_line_arguments, "--elevated");

  Log("wWinMain started");
  if (tunnel_mode) Log("mode: tunnel");
  if (elevated_mode) Log("mode: elevated");

  // ── فحص الصلاحيات — قبل أي شيء آخر ──────────────────────────────────────
  // ⚠️ ملاحظة: الـ manifest يحتوي requireAdministrator، لذا UAC يظهر تلقائياً.
  // هذا الفحص احتياطي فقط إذا تم تعطيل UAC أو تشغيل الـ exe من CMD مرفوع.
  if (!elevated_mode && !IsRunningAsAdmin()) {
    Log("not running as admin — requesting elevation via ShellExecute");

    wchar_t exePath[MAX_PATH];
    GetModuleFileNameW(nullptr, exePath, MAX_PATH);

    SHELLEXECUTEINFOW sei = { sizeof(sei) };
    sei.lpVerb = L"runas";
    sei.lpFile = exePath;
    sei.lpParameters = L"--elevated";
    sei.hwnd = nullptr;
    sei.nShow = SW_NORMAL;

    if (ShellExecuteExW(&sei)) {
      Log("elevation requested — parent exiting");
      return 0;
    } else {
      DWORD err = GetLastError();
      if (err == ERROR_CANCELLED) {
        Log("user cancelled UAC");
        MessageBoxW(nullptr,
                    L"التطبيق يحتاج صلاحيات مسؤول للتشغيل.\n"
                    L"شغّله بزر الفأرة الأيمن → \"Run as administrator\".",
                    L"صلاحيات مطلوبة", MB_ICONWARNING | MB_OK);
      } else {
        Log("ShellExecuteEx failed");
        MessageBoxW(nullptr,
                    L"فشل طلب الصلاحيات.\n"
                    L"شغّل التطبيق كمسؤول يدوياً.",
                    L"خطأ", MB_ICONERROR | MB_OK);
      }
      return EXIT_FAILURE;
    }
  }

  Log(elevated_mode ? "running as elevated" : "running as admin");

  // ── فحص ملفات Flutter ──────────────────────────────────────────────────
  if (!FileExists(L"data\\icudtl.dat")) {
    Log("FATAL: data\\icudtl.dat missing");
    MessageBoxW(nullptr,
                L"ملفات التطبيق ناقصة (data\\icudtl.dat).\n"
                L"أعد بناء التطبيق: flutter build windows --release",
                L"خطأ في بدء التشغيل", MB_ICONERROR | MB_OK);
    return EXIT_FAILURE;
  }
  if (!FileExists(L"flutter_windows.dll")) {
    Log("FATAL: flutter_windows.dll missing");
    MessageBoxW(nullptr,
                L"ملف flutter_windows.dll ناقص.\n"
                L"أعد بناء التطبيق.",
                L"خطأ في بدء التشغيل", MB_ICONERROR | MB_OK);
    return EXIT_FAILURE;
  }
  Log("required files present");

  // ── Single-instance Mutex ──────────────────────────────────────────────
  HANDLE hMutex = CreateMutexW(
      nullptr, TRUE,
      tunnel_mode ? L"DefyxVPN_TunnelInstance" : L"DefyxVPN_SingleInstance");

  const DWORD last_error = GetLastError();
  Log("Mutex created");

  if (!elevated_mode && last_error == ERROR_ALREADY_EXISTS) {
    Log("ERROR_ALREADY_EXISTS — existing instance detected");
    if (!tunnel_mode) {
      HWND hwnd = FindWindowW(nullptr, L"DefyxVPN");
      if (hwnd) {
        Log("found existing window — restoring");
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
        if (hMutex) CloseHandle(hMutex);
        return 0;
      } else {
        Log("existing window NOT found — continuing anyway");
        // لا نخرج — نكمل. قد يكون Mutex قديماً من تشغيل سابق.
      }
    }
    // لا نخرج — نكمل
  }

  if (elevated_mode) {
    Log("elevated mode: skipping single-instance check");
  }

  // ── Console attach ─────────────────────────────────────────────────────
  if (!::AttachConsole(ATTACH_PARENT_PROCESS) && ::IsDebuggerPresent()) {
    CreateAndAttachConsole();
    Log("console attached for debugger");
  }

  // ── COM init ───────────────────────────────────────────────────────────
  HRESULT hr = ::CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
  if (FAILED(hr)) {
    Log("CoInitializeEx FAILED");
  } else {
    Log("CoInitializeEx OK");
  }

  // ── Dart project ───────────────────────────────────────────────────────
  flutter::DartProject project(L"data");
  project.set_dart_entrypoint_arguments(std::move(command_line_arguments));
  Log("DartProject created");

  // ── Window ─────────────────────────────────────────────────────────────
  FlutterWindow window(project, tunnel_mode);
  Win32Window::Point origin(10, 10);
  Win32Window::Size size(400, 700);

  const wchar_t* window_title =
      tunnel_mode ? L"DefyxVPN Tunnel" : L"DefyxVPN";

  Log("calling window.Create...");
  if (!window.Create(window_title, origin, size)) {
    Log("window.Create FAILED — exiting");
    MessageBoxW(nullptr,
                L"فشل إنشاء نافذة التطبيق.\n"
                L"راجع السجلات أو أعد بناء التطبيق.",
                L"خطأ في بدء التشغيل", MB_ICONERROR | MB_OK);
    ::CoUninitialize();
    if (hMutex) {
      ReleaseMutex(hMutex);
      CloseHandle(hMutex);
    }
    return EXIT_FAILURE;
  }
  Log("window.Create OK");

  window.SetQuitOnClose(false);
  Log("SetQuitOnClose(false) done — entering message loop");

  // ── Message loop ───────────────────────────────────────────────────────
  ::MSG msg;
  while (::GetMessage(&msg, nullptr, 0, 0)) {
    ::TranslateMessage(&msg);
    ::DispatchMessage(&msg);
  }
  Log("message loop exited");

  // ── Cleanup ────────────────────────────────────────────────────────────
  ::CoUninitialize();
  if (hMutex) {
    ReleaseMutex(hMutex);
    CloseHandle(hMutex);
  }
  Log("cleanup done — exiting");
  return EXIT_SUCCESS;
}
