#include "flutter_window.h"

#include <optional>
#include <thread>
#include <memory>
#include <chrono>
#include <cstdio>

#include "dxcore_bridge.h"
#include "system_tray.h"
#include "registry_manager.h"
#include "vpn_channel_handler.h"
#include "flutter/generated_plugin_registrant.h"
#include <flutter/method_channel.h>
#include <flutter/standard_method_codec.h>
#include <string>

// =============================================================================
// Helpers
// =============================================================================

static void Log(const char* msg) {
  OutputDebugStringA("[flutter_window] ");
  OutputDebugStringA(msg);
  OutputDebugStringA("\n");
  fprintf(stderr, "[flutter_window] %s\n", msg);
  fflush(stderr);
}

// =============================================================================
// Globals
// =============================================================================

static DXCoreBridge g_dxcore;
static SystemTray* g_system_tray = nullptr;

FlutterWindow::FlutterWindow(const flutter::DartProject& project,
                             bool tunnel_mode)
    : project_(project), tunnel_mode_(tunnel_mode) {}

FlutterWindow::~FlutterWindow() {}

// =============================================================================
// OnCreate
// =============================================================================

bool FlutterWindow::OnCreate() {
  Log("OnCreate started");

  if (!Win32Window::OnCreate()) {
    Log("Win32Window::OnCreate FAILED");
    return false;
  }
  Log("Win32Window::OnCreate OK");

  RECT frame = GetClientArea();

  flutter_controller_ = std::make_unique<flutter::FlutterViewController>(
      frame.right - frame.left, frame.bottom - frame.top, project_);
  if (!flutter_controller_->engine() || !flutter_controller_->view()) {
    Log("FlutterViewController FAILED — engine or view null");
    MessageBoxW(nullptr,
                L"فشل تحميل Flutter engine.\n"
                L"تأكد من وجود:\n"
                L"  data\\icudtl.dat\n"
                L"  data\\flutter_assets\\",
                L"خطأ في بدء التشغيل", MB_ICONERROR | MB_OK);
    return false;
  }
  Log("FlutterViewController OK");

  RegisterPlugins(flutter_controller_->engine());
  Log("RegisterPlugins OK");

  SetChildContent(flutter_controller_->view()->GetNativeWindow());
  Log("SetChildContent OK");

  // ── اقرأ إعدادات الرجستري ─────────────────────────────────────────────
  RegistryManager registry;
  const bool startMinimized = registry.GetStartMinimized();
  Log(startMinimized ? "StartMinimized=true" : "StartMinimized=false");

  const bool shouldShowWindow = !tunnel_mode_ && !startMinimized;
  Log(shouldShowWindow ? "will show window on first frame"
                       : "will stay hidden (tray only)");

  flutter_controller_->engine()->SetNextFrameCallback([&, shouldShowWindow]() {
    Log("SetNextFrameCallback fired");
    if (shouldShowWindow) {
      Log("showing window from next-frame callback");
      this->Show();
    }
  });

  flutter_controller_->ForceRedraw();
  Log("ForceRedraw OK");

  auto messenger = flutter_controller_->engine()->messenger();

  // ── تحميل DXCore في خيط منفصل ─────────────────────────────────────────
  Log("scheduling g_dxcore.Load() on background thread...");
  std::thread([]() {
    Log("background: calling g_dxcore.Load()...");
    const bool loaded = g_dxcore.Load();
    if (loaded) {
      Log("background: g_dxcore.Load OK");
    } else {
      Log("background: g_dxcore.Load FAILED — app will run without bridge");
    }
  }).detach();

  // ── SystemTray: فقط في الوضع العادي ───────────────────────────────────
  if (!tunnel_mode_) {
    Log("creating SystemTray...");
    try {
      system_tray_ = std::make_unique<SystemTray>();
      system_tray_->Initialize(
          GetHandle(), GetModuleHandle(nullptr),
          [this](SystemTray::TrayAction action) { HandleTrayAction(action); });
      g_system_tray = system_tray_.get();
      Log("SystemTray initialized");

      system_tray_->SetLaunchOnStartup(registry.IsLaunchOnStartupEnabled());
      system_tray_->SetAutoConnect(registry.GetAutoConnect());
      system_tray_->SetStartMinimized(registry.GetStartMinimized());
      system_tray_->SetForceClose(registry.GetForceClose());

      const bool soundEffect = registry.GetSoundEffect();
      system_tray_->SetSoundEffect(soundEffect);

      const int serviceMode = registry.GetServiceMode();
      if (serviceMode == 0) {
        system_tray_->SetProxyService(true);
        system_tray_->SetSystemProxy(false);
        system_tray_->SetVPNMode(false);
      } else if (serviceMode == 1) {
        system_tray_->SetProxyService(false);
        system_tray_->SetSystemProxy(true);
        system_tray_->SetVPNMode(false);
      } else if (serviceMode == 2) {
        system_tray_->SetProxyService(false);
        system_tray_->SetSystemProxy(false);
        system_tray_->SetVPNMode(true);
      }

      system_tray_->UpdateIcon(SystemTray::TrayIconStatus::Standby);
      system_tray_->UpdateTooltip(L"DefyxVPN - Ready");
      Log("SystemTray configured");
    } catch (const std::exception& e) {
      Log("SystemTray failed — continuing without tray");
    } catch (...) {
      Log("SystemTray failed (unknown) — continuing without tray");
    }
  }

  // ── VPNChannelHandler ──────────────────────────────────────────────────
  Log("creating VPNChannelHandler...");
  try {
    vpn_channel_handler_ = std::make_unique<VPNChannelHandler>(
        messenger, GetHandle(), &g_dxcore, g_system_tray);
    vpn_channel_handler_->SetupChannels();
    Log("VPNChannelHandler setup OK");
  } catch (const std::exception& e) {
    Log("VPNChannelHandler failed — continuing without VPN channel");
  } catch (...) {
    Log("VPNChannelHandler failed (unknown) — continuing");
  }

  // ── إشعار Dart بـ soundEffect ──────────────────────────────────────────
  if (system_tray_ && flutter_controller_) {
    try {
      auto sound_channel =
          std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
              messenger, "com.defyx.vpn",
              &flutter::StandardMethodCodec::GetInstance());

      flutter::EncodableMap args;
      args[flutter::EncodableValue("value")] =
          flutter::EncodableValue(system_tray_->GetSoundEffect());
      sound_channel->InvokeMethod(
          "setSoundEffect", std::make_unique<flutter::EncodableValue>(args));
      Log("soundEffect channel invoked");
    } catch (...) {
      Log("soundEffect channel failed");
    }
  }

  // ── AutoConnect بعد ثانية ──────────────────────────────────────────────
  if (system_tray_ && system_tray_->GetAutoConnect()) {
    Log("scheduling auto-connect after 1s");
    std::thread([this]() {
      std::this_thread::sleep_for(std::chrono::milliseconds(1000));
      if (!flutter_controller_) {
        Log("auto-connect thread: controller gone — abort");
        return;
      }
      auto* engine = flutter_controller_->engine();
      if (!engine) {
        Log("auto-connect thread: engine gone — abort");
        return;
      }
      auto messenger2 = engine->messenger();
      auto channel =
          std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
              messenger2, "com.defyx.vpn",
              &flutter::StandardMethodCodec::GetInstance());
      channel->InvokeMethod("triggerAutoConnect", nullptr);
      Log("auto-connect invoked");
    }).detach();
  }

  // ── FAIL-SAFE: أظهر النافذة بعد 5 ثوانٍ إذا لم تظهر ───────────────────
  if (shouldShowWindow) {
    Log("scheduling fail-safe show after 5s");
    std::thread([this]() {
      std::this_thread::sleep_for(std::chrono::seconds(5));
      HWND hwnd = GetHandle();
      if (!hwnd || !IsWindow(hwnd)) {
        Log("fail-safe: window handle gone — abort");
        return;
      }
      if (!IsWindowVisible(hwnd)) {
        Log("fail-safe: window still hidden — forcing show");
        ShowWindow(hwnd, SW_SHOW);
        SetForegroundWindow(hwnd);
      } else {
        Log("fail-safe: window already visible — nothing to do");
      }
    }).detach();
  }

  Log("OnCreate returning true");
  return true;
}

// =============================================================================
// OnDestroy — ✅ لا PostQuitMessage هنا مباشرة
// =============================================================================

void FlutterWindow::OnDestroy() {
  Log("OnDestroy started");

  if (g_dxcore.IsLoaded()) {
    Log("OnDestroy: stopping VPN");
    g_dxcore.StopVPN();
    g_dxcore.Stop();
  }

  g_system_tray = nullptr;

  if (vpn_channel_handler_) {
    vpn_channel_handler_.reset();
    Log("OnDestroy: channel handler reset");
  }

  if (system_tray_) {
    system_tray_->Cleanup();
    system_tray_ = nullptr;
    Log("OnDestroy: system tray cleaned");
  }

  if (flutter_controller_) {
    flutter_controller_ = nullptr;
    Log("OnDestroy: flutter controller reset");
  }

  Win32Window::OnDestroy();
  Log("OnDestroy: Win32Window::OnDestroy done");

  // ✅ PostQuitMessage يُستدعى فقط عند الإغلاق الحقيقي
  // (وليس عند SW_HIDE — لأن OnDestroy لا يُستدعى عند SW_HIDE)
  // هذا صحيح: OnDestroy يُستدعى فقط من DestroyWindow.
  // عند SW_HIDE، لا OnDestroy → لا PostQuitMessage → يبقى في الخلفية.
  PostQuitMessage(0);
  Log("OnDestroy: PostQuitMessage posted");
}

// =============================================================================
// MessageHandler
// =============================================================================

LRESULT
FlutterWindow::MessageHandler(HWND hwnd, UINT const message,
                              WPARAM const wparam,
                              LPARAM const lparam) noexcept {
  if (system_tray_ && system_tray_->HandleMessage(message, wparam, lparam)) {
    return 0;
  }

  if (flutter_controller_) {
    std::optional<LRESULT> result =
        flutter_controller_->HandleTopLevelWindowProc(hwnd, message, wparam,
                                                      lparam);
    if (result) {
      return *result;
    }
  }

  switch (message) {
    case WM_CLOSE:
      Log("WM_CLOSE received");
      if (tunnel_mode_) {
        Log("WM_CLOSE: tunnel mode — destroying window");
        DestroyWindow(hwnd);
        return 0;
      }
      // ✅ الإصلاح: إذا ForceClose = false → إخفاء فقط (يبقى في الخلفية)
      if (system_tray_ && !system_tray_->GetForceClose()) {
        Log("WM_CLOSE: hiding to tray — app stays in background");
        ShowWindow(hwnd, SW_HIDE);
        return 0;
      }
      Log("WM_CLOSE: ForceClose=true — destroying window (app exits)");
      DestroyWindow(hwnd);
      return 0;

    case WM_FONTCHANGE:
      if (flutter_controller_) {
        flutter_controller_->engine()->ReloadSystemFonts();
      }
      break;

    case WM_PING_RESULT: {
      const int ping_value = static_cast<int>(lparam);
      if (vpn_channel_handler_) {
        vpn_channel_handler_->HandlePingResult(ping_value);
      }
      return 0;
    }
    case WM_PROGRESS_RESULT: {
      std::unique_ptr<std::string> msg_ptr(
          reinterpret_cast<std::string*>(lparam));
      if (vpn_channel_handler_) {
        const std::string msg = msg_ptr ? *msg_ptr : std::string();
        vpn_channel_handler_->HandleProgressResult(msg);
      }
      return 0;
    }
    case WM_STATUS_RESULT: {
      std::unique_ptr<std::string> status_ptr(
          reinterpret_cast<std::string*>(lparam));
      if (vpn_channel_handler_) {
        const std::string status = status_ptr ? *status_ptr : std::string();
        vpn_channel_handler_->HandleStatusResult(status);
      }
      return 0;
    }
  }

  return Win32Window::MessageHandler(hwnd, message, wparam, lparam);
}

// =============================================================================
// HandleTrayAction
// =============================================================================

void FlutterWindow::HandleTrayAction(SystemTray::TrayAction action) {
  HWND hwnd = GetHandle();
  if (!hwnd) return;

  switch (action) {
    case SystemTray::TrayAction::ShowWindow:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      break;

    case SystemTray::TrayAction::ToggleWindow:
      if (IsWindowVisible(hwnd)) {
        ShowWindow(hwnd, SW_HIDE);
      } else {
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
      }
      break;

    case SystemTray::TrayAction::Exit:
      Log("tray Exit action — destroying window (app exits)");
      if (g_dxcore.IsLoaded()) {
        g_dxcore.StopVPN();
        g_dxcore.Stop();
      }
      DestroyWindow(hwnd);
      break;

    case SystemTray::TrayAction::LaunchOnStartup: {
      if (!system_tray_) break;
      RegistryManager registry;
      const bool isEnabled = registry.IsLaunchOnStartupEnabled();
      registry.SetLaunchOnStartup(!isEnabled);
      system_tray_->SetLaunchOnStartup(!isEnabled);

      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(!isEnabled);
        channel->InvokeMethod("setLaunchOnStartup",
                              std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    case SystemTray::TrayAction::AutoConnect: {
      if (!system_tray_) break;
      RegistryManager registry;
      const bool currentValue = system_tray_->GetAutoConnect();
      registry.SetAutoConnect(currentValue);

      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(currentValue);
        channel->InvokeMethod("setAutoConnect",
                              std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    case SystemTray::TrayAction::StartMinimized: {
      if (!system_tray_) break;
      RegistryManager registry;
      const bool currentValue = system_tray_->GetStartMinimized();
      registry.SetStartMinimized(currentValue);

      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(currentValue);
        channel->InvokeMethod("setStartMinimized",
                              std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    case SystemTray::TrayAction::ForceClose: {
      if (!system_tray_) break;
      RegistryManager registry;
      const bool currentValue = system_tray_->GetForceClose();
      registry.SetForceClose(currentValue);

      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(currentValue);
        channel->InvokeMethod("setForceClose",
                              std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    case SystemTray::TrayAction::SoundEffect: {
      if (!system_tray_) break;
      RegistryManager registry;
      const bool currentValue = system_tray_->GetSoundEffect();
      registry.SetSoundEffect(currentValue);

      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(currentValue);
        channel->InvokeMethod("setSoundEffect",
                              std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    case SystemTray::TrayAction::ProxyService:
      RegistryManager().SetServiceMode(0);
      break;

    case SystemTray::TrayAction::SystemProxy:
      RegistryManager().SetServiceMode(1);
      break;

    case SystemTray::TrayAction::VPNMode:
      RegistryManager().SetServiceMode(2);
      break;

    case SystemTray::TrayAction::OpenIntroduction:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        channel->InvokeMethod("openIntroduction", nullptr);
      }
      break;

    case SystemTray::TrayAction::OpenSpeedTest:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        channel->InvokeMethod("openSpeedTest", nullptr);
      }
      break;

    case SystemTray::TrayAction::OpenLogs:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        channel->InvokeMethod("openLogs", nullptr);
      }
      break;

    case SystemTray::TrayAction::OpenPreferences:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        channel->InvokeMethod("openPreferences", nullptr);
      }
      break;

    case SystemTray::TrayAction::ConnectionStatusClick:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      if (flutter_controller_ && system_tray_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());

        flutter::EncodableMap args;
        std::wstring wideStatus = system_tray_->GetConnectionStatusText();

        const int size_needed = WideCharToMultiByte(
            CP_UTF8, 0, wideStatus.c_str(), (int)wideStatus.length(), NULL, 0,
            NULL, NULL);
        std::string statusStr(size_needed, 0);
        WideCharToMultiByte(CP_UTF8, 0, wideStatus.c_str(),
                            (int)wideStatus.length(), &statusStr[0],
                            size_needed, NULL, NULL);

        args[flutter::EncodableValue("status")] =
            flutter::EncodableValue(statusStr);
        channel->InvokeMethod(
            "handleConnectionStatusClick",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
  }
}
