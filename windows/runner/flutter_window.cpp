#include "flutter_window.h"

#include <optional>
#include <thread>
#include <memory>

#include "dxcore_bridge.h"
#include "system_tray.h"
#include "registry_manager.h"
#include "vpn_channel_handler.h"
#include "flutter/generated_plugin_registrant.h"
#include <flutter/method_channel.h>
#include <flutter/standard_method_codec.h>
#include <string>

FlutterWindow::FlutterWindow(const flutter::DartProject& project,
                             bool tunnel_mode)
    : project_(project), tunnel_mode_(tunnel_mode) {}

FlutterWindow::~FlutterWindow() {}

static DXCoreBridge g_dxcore;
static SystemTray* g_system_tray = nullptr;

// =============================================================================
// OnCreate
// =============================================================================

bool FlutterWindow::OnCreate() {
  if (!Win32Window::OnCreate()) {
    return false;
  }

  RECT frame = GetClientArea();

  flutter_controller_ = std::make_unique<flutter::FlutterViewController>(
      frame.right - frame.left, frame.bottom - frame.top, project_);
  if (!flutter_controller_->engine() || !flutter_controller_->view()) {
    return false;
  }
  RegisterPlugins(flutter_controller_->engine());
  SetChildContent(flutter_controller_->view()->GetNativeWindow());

  // Check if window should start minimized
  RegistryManager registry;
  bool shouldShowWindow = !tunnel_mode_ && !registry.GetStartMinimized();

  flutter_controller_->engine()->SetNextFrameCallback([&, shouldShowWindow]() {
    if (shouldShowWindow) {
      this->Show();
    }
  });

  flutter_controller_->ForceRedraw();

  auto messenger = flutter_controller_->engine()->messenger();

  g_dxcore.Load();

  // ── SystemTray: فقط في الوضع العادي ─────────────────────────────────────
  if (!tunnel_mode_) {
    system_tray_ = std::make_unique<SystemTray>();
    system_tray_->Initialize(
        GetHandle(),
        GetModuleHandle(nullptr),
        [this](SystemTray::TrayAction action) {
          HandleTrayAction(action);
        });

    g_system_tray = system_tray_.get();

    // تحميل الإعدادات من الرجستري
    system_tray_->SetLaunchOnStartup(registry.IsLaunchOnStartupEnabled());
    system_tray_->SetAutoConnect(registry.GetAutoConnect());
    system_tray_->SetStartMinimized(registry.GetStartMinimized());
    system_tray_->SetForceClose(registry.GetForceClose());

    bool soundEffect = registry.GetSoundEffect();
    system_tray_->SetSoundEffect(soundEffect);

    int serviceMode = registry.GetServiceMode();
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
  }

  // ── VPNChannelHandler: مرة واحدة فقط بعد تجهيز system_tray_ ────────────
  vpn_channel_handler_ = std::make_unique<VPNChannelHandler>(
      messenger, GetHandle(), &g_dxcore, g_system_tray);
  vpn_channel_handler_->SetupChannels();

  // ── إشعار Dart بـ soundEffect (مرة واحدة) ──────────────────────────────
  if (system_tray_ && flutter_controller_) {
    auto sound_channel =
        std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
            messenger, "com.defyx.vpn",
            &flutter::StandardMethodCodec::GetInstance());

    flutter::EncodableMap args;
    args[flutter::EncodableValue("value")] =
        flutter::EncodableValue(system_tray_->GetSoundEffect());
    sound_channel->InvokeMethod(
        "setSoundEffect",
        std::make_unique<flutter::EncodableValue>(args));
  }

  // ── AutoConnect بعد ثانية ──────────────────────────────────────────────
  if (system_tray_ && system_tray_->GetAutoConnect()) {
    std::thread([this]() {
      std::this_thread::sleep_for(std::chrono::milliseconds(1000));
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        channel->InvokeMethod("triggerAutoConnect", nullptr);
      }
    }).detach();
  }

  return true;
}

// =============================================================================
// OnDestroy
// =============================================================================

void FlutterWindow::OnDestroy() {
  // ✅ إيقاف VPN قبل الإغلاق — يضمن عدم بقاء VPN عالقاً
  if (g_dxcore.IsLoaded()) {
    g_dxcore.StopVPN();
    g_dxcore.Stop();
  }

  g_system_tray = nullptr;

  if (vpn_channel_handler_) {
    vpn_channel_handler_.reset();
  }

  if (system_tray_) {
    system_tray_->Cleanup();
    system_tray_ = nullptr;
  }

  if (flutter_controller_) {
    flutter_controller_ = nullptr;
  }

  Win32Window::OnDestroy();

  // ✅ دائماً: أنهِ حلقة الرسائل (بغض النظر عن quit_on_close_)
  // هذا ضروري لأن main.cpp يستدعي SetQuitOnClose(false)
  PostQuitMessage(0);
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
      // ✅ tunnel mode: إغلاق حقيقي دائماً
      if (tunnel_mode_) {
        DestroyWindow(hwnd);
        return 0;
      }
      // الوضع العادي: إخفاء أو إغلاق حسب ForceClose
      if (system_tray_ && !system_tray_->GetForceClose()) {
        ShowWindow(hwnd, SW_HIDE);
        return 0;
      }
      DestroyWindow(hwnd);
      return 0;

    case WM_FONTCHANGE:
      flutter_controller_->engine()->ReloadSystemFonts();
      break;

    case WM_PING_RESULT: {
      int ping_value = static_cast<int>(lparam);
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
// HandleTrayAction — كل الـ 16 action
// =============================================================================

void FlutterWindow::HandleTrayAction(SystemTray::TrayAction action) {
  HWND hwnd = GetHandle();
  if (!hwnd) return;

  switch (action) {
    // ── ShowWindow ────────────────────────────────────────────────────────
    case SystemTray::TrayAction::ShowWindow:
      ShowWindow(hwnd, SW_RESTORE);
      SetForegroundWindow(hwnd);
      break;

    // ── ToggleWindow ──────────────────────────────────────────────────────
    case SystemTray::TrayAction::ToggleWindow:
      if (IsWindowVisible(hwnd)) {
        ShowWindow(hwnd, SW_HIDE);
      } else {
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
      }
      break;

    // ── Exit — إيقاف VPN + إنهاء نظيف ─────────────────────────────────────
    case SystemTray::TrayAction::Exit:
      if (g_dxcore.IsLoaded()) {
        g_dxcore.StopVPN();
        g_dxcore.Stop();
      }
      DestroyWindow(hwnd);
      // PostQuitMessage من OnDestroy
      break;

    // ── LaunchOnStartup ───────────────────────────────────────────────────
    case SystemTray::TrayAction::LaunchOnStartup: {
      if (!system_tray_) break;
      RegistryManager registry;
      bool isEnabled = registry.IsLaunchOnStartupEnabled();
      registry.SetLaunchOnStartup(!isEnabled);
      system_tray_->SetLaunchOnStartup(!isEnabled);

      // ✅ إشعار Dart بالتغيير
      if (flutter_controller_) {
        auto messenger = flutter_controller_->engine()->messenger();
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                messenger, "com.defyx.vpn",
                &flutter::StandardMethodCodec::GetInstance());
        flutter::EncodableMap args;
        args[flutter::EncodableValue("value")] =
            flutter::EncodableValue(!isEnabled);
        channel->InvokeMethod(
            "setLaunchOnStartup",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    // ── AutoConnect ───────────────────────────────────────────────────────
    case SystemTray::TrayAction::AutoConnect: {
      if (!system_tray_) break;
      RegistryManager registry;
      bool currentValue = system_tray_->GetAutoConnect();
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
        channel->InvokeMethod(
            "setAutoConnect",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    // ── StartMinimized ────────────────────────────────────────────────────
    case SystemTray::TrayAction::StartMinimized: {
      if (!system_tray_) break;
      RegistryManager registry;
      bool currentValue = system_tray_->GetStartMinimized();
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
        channel->InvokeMethod(
            "setStartMinimized",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    // ── ForceClose ────────────────────────────────────────────────────────
    case SystemTray::TrayAction::ForceClose: {
      if (!system_tray_) break;
      RegistryManager registry;
      bool currentValue = system_tray_->GetForceClose();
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
        channel->InvokeMethod(
            "setForceClose",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    // ── SoundEffect ───────────────────────────────────────────────────────
    case SystemTray::TrayAction::SoundEffect: {
      if (!system_tray_) break;
      RegistryManager registry;
      bool currentValue = system_tray_->GetSoundEffect();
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
        channel->InvokeMethod(
            "setSoundEffect",
            std::make_unique<flutter::EncodableValue>(args));
      }
      break;
    }

    // ── ProxyService ──────────────────────────────────────────────────────
    case SystemTray::TrayAction::ProxyService: {
      RegistryManager registry;
      registry.SetServiceMode(0);
      break;
    }

    // ── SystemProxy ───────────────────────────────────────────────────────
    case SystemTray::TrayAction::SystemProxy: {
      RegistryManager registry;
      registry.SetServiceMode(1);
      break;
    }

    // ── VPNMode ───────────────────────────────────────────────────────────
    case SystemTray::TrayAction::VPNMode: {
      RegistryManager registry;
      registry.SetServiceMode(2);
      break;
    }

    // ── OpenIntroduction ──────────────────────────────────────────────────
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

    // ── OpenSpeedTest ─────────────────────────────────────────────────────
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

    // ── OpenLogs ──────────────────────────────────────────────────────────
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

    // ── OpenPreferences ───────────────────────────────────────────────────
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

    // ── ConnectionStatusClick ─────────────────────────────────────────────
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

        int size_needed =
            WideCharToMultiByte(CP_UTF8, 0, wideStatus.c_str(),
                                (int)wideStatus.length(), NULL, 0, NULL, NULL);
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
