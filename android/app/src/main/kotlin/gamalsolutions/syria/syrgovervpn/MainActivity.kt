package gamalsolutions.syria.syrgovervpn

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {

    companion object {
        private const val TAG = "VPN_TAG"
        private const val METHOD_CHANNEL = "com.example.myvpn/vpn"
        private const val EVENT_CHANNEL = "com.example.myvpn/vpn_events"
        private const val REQUEST_VPN = 1001
        private const val REQUEST_NOTIF = 1002
        private const val REQUEST_BATTERY_OPT = 1003
        private const val PREFS_BATTERY_OPT = "battery_opt_prompt"
        private const val KEY_BATTERY_ASKED = "asked"
    }

    private var pendingPermissionResult: MethodChannel.Result? = null
    private var pendingNotifResult: MethodChannel.Result? = null
    private var pendingBatteryResult: MethodChannel.Result? = null

    private var permissionRequestInFlight = false
    private var pendingConfArgs: Map<String, Any>? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        Log.d(TAG, "MainActivity.onCreate")
        super.onCreate(savedInstanceState)

        maybeAskBatteryOptimizationOnce()

        // ✅ اقرأ الملف من Intent (إذا فُتح من مدير الملفات)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        Log.d(TAG, "MainActivity.onStart")
        super.onStart()
    }

    override fun onResume() {
        super.onResume()
        Log.d(TAG, "MainActivity.onResume")

        if (pendingBatteryResult != null) {
            val nowIgnoring = isIgnoringBatteryOptimizations()
            Log.d(TAG, "onResume: battery optimization check → ignoring=$nowIgnoring")
            try { pendingBatteryResult?.success(nowIgnoring) } catch (_: Throwable) {}
            pendingBatteryResult = null
        }

        if (pendingPermissionResult != null && !permissionRequestInFlight) {
            Log.w(TAG, "onResume: releasing stale VPN permission result")
            try { pendingPermissionResult?.success(false) } catch (_: Throwable) {}
            pendingPermissionResult = null
        }

        if (pendingNotifResult != null) {
            Log.w(TAG, "onResume: releasing stale notification permission result")
            try { pendingNotifResult?.success(false) } catch (_: Throwable) {}
            pendingNotifResult = null
        }
    }

    override fun onPause() {
        Log.d(TAG, "MainActivity.onPause")
        super.onPause()
    }

    override fun onStop() {
        Log.d(TAG, "MainActivity.onStop")
        super.onStop()
    }

    override fun onDestroy() {
        Log.d(TAG, "MainActivity.onDestroy — VPN service kept alive")

        // ✅ جدول scheduleAlarm(1s) — إذا النظام قتل MyVpnService، سيعود
        try {
            ServiceRestartReceiver.scheduleAlarm(this, 1_000L)
            Log.d(TAG, "MainActivity.onDestroy: alarm(1s) scheduled (safety net)")
        } catch (e: Throwable) {
            Log.w(TAG, "MainActivity.onDestroy: scheduleAlarm failed", e)
        }

        try {
            pendingPermissionResult?.error("DESTROYED", "activity destroyed", null)
            pendingPermissionResult = null
        } catch (_: Throwable) {}
        try {
            pendingNotifResult?.error("DESTROYED", "activity destroyed", null)
            pendingNotifResult = null
        } catch (_: Throwable) {}
        try {
            pendingBatteryResult?.error("DESTROYED", "activity destroyed", null)
            pendingBatteryResult = null
        } catch (_: Throwable) {}

        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Intent handling (.conf)
    // ------------------------------------------------------------------

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return

        val uri = intent.data ?: return
        Log.d(TAG, "handleIntent: URI=$uri")

        val fileName = uri.lastPathSegment ?: ""
        if (!fileName.endsWith(".conf", ignoreCase = true)) {
            Log.w(TAG, "handleIntent: not a .conf file: $fileName")
            return
        }

        try {
            val content = contentResolver.openInputStream(uri)
                ?.bufferedReader()
                ?.use { it.readText() }

            if (content == null) {
                Log.w(TAG, "handleIntent: content is null")
                return
            }

            val args = parseWireGuardConf(content)
            if (args == null) {
                Log.w(TAG, "handleIntent: failed to parse .conf")
                return
            }

            ConfigPersistence.saveSelectedConfig(this, args)
            Log.i(TAG, "handleIntent: saved selected config from .conf")

            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                Log.w(TAG, "handleIntent: VPN permission missing — opening permission screen")
                pendingConfArgs = args
                @Suppress("DEPRECATION")
                startActivityForResult(prepareIntent, REQUEST_VPN)
                return
            }

            try {
                MyVpnService.start(this, args)
                Log.i(TAG, "handleIntent: MyVpnService.start dispatched")
            } catch (e: Throwable) {
                Log.e(TAG, "handleIntent: MyVpnService.start failed", e)
                NotificationErrorLogger.log(this, "handleIntent/start", e)
            }
        } catch (e: java.io.FileNotFoundException) {
            Log.e(TAG, "handleIntent: file not found: $uri", e)
            NotificationErrorLogger.log(this, "handleIntent/fileNotFound", e)
        } catch (e: SecurityException) {
            Log.e(TAG, "handleIntent: permission denied: $uri", e)
            NotificationErrorLogger.log(this, "handleIntent/permissionDenied", e)
        } catch (e: Throwable) {
            Log.e(TAG, "handleIntent failed", e)
            NotificationErrorLogger.log(this, "handleIntent", e)
        }
    }

    private fun parseWireGuardConf(content: String): Map<String, Any>? {
        return try {
            val args = mutableMapOf<String, Any>()
            var section = ""

            content.lines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    return@forEach
                }

                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    section = trimmed.substring(1, trimmed.length - 1).lowercase()
                    return@forEach
                }

                val eq = trimmed.indexOf('=')
                if (eq <= 0) return@forEach

                val key = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()

                when (section) {
                    "interface" -> {
                        when (key.lowercase()) {
                            "privatekey" -> args["privateKey"] = value
                            "address" -> args["address"] = value
                            "dns" -> args["dns"] = value
                            "mtu" -> args["mtu"] = value.toIntOrNull() ?: 1420
                        }
                    }
                    "peer" -> {
                        when (key.lowercase()) {
                            "publickey" -> args["peerPublicKey"] = value
                            "endpoint" -> args["endpoint"] = value
                            "allowedips" -> args["allowedIps"] = value
                            "persistentkeepalive" -> {
                                args["persistentKeepalive"] = value.toIntOrNull() ?: 21
                            }
                        }
                    }
                }
            }

            val required = listOf(
                "privateKey", "address", "peerPublicKey", "endpoint", "allowedIps"
            )
            val missing = required.filter { args[it] == null }
            if (missing.isNotEmpty()) {
                Log.w(TAG, "parseWireGuardConf: missing required fields: $missing")
                return null
            }

            val privateKey = args["privateKey"] as String
            val publicKey = args["peerPublicKey"] as String

            if (privateKey.length != 44 || !privateKey.endsWith("=")) {
                Log.w(TAG, "parseWireGuardConf: invalid privateKey (length=${privateKey.length})")
                return null
            }
            if (publicKey.length != 44 || !publicKey.endsWith("=")) {
                Log.w(TAG, "parseWireGuardConf: invalid publicKey (length=${publicKey.length})")
                return null
            }

            args["configName"] = "conf_file"

            Log.d(TAG, "parseWireGuardConf: parsed successfully, keys=${args.keys}")
            args
        } catch (e: Throwable) {
            Log.e(TAG, "parseWireGuardConf failed", e)
            NotificationErrorLogger.log(this, "parseWireGuardConf", e)
            null
        }
    }

    // ------------------------------------------------------------------
    // Engine setup
    // ------------------------------------------------------------------

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        Log.d(TAG, "configureFlutterEngine")

        try { VpnStateBus.init(this) } catch (_: Throwable) {}

        MethodChannel(engine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler { call, result ->
                Log.d(TAG, "method call: ${call.method} args=${call.arguments}")
                try {
                    when (call.method) {
                        "prepare" -> handlePrepare(result)
                        "connect" -> handleConnect(call, result)
                        "disconnect" -> {
                            Log.d(TAG, "disconnect requested")
                            MyVpnService.stop(this)
                            result.success(null)
                        }
                        "kick" -> {
                            Log.d(TAG, "kick requested")
                            val ok = MyVpnService.kick()
                            Log.d(TAG, "kick → $ok")
                            result.success(ok)
                        }
                        "isConnected" -> {
                            val state = VpnStateBus.snapshot()["state"] as? String
                            val connected = state == "connected"
                            Log.d(TAG, "isConnected → $connected (state=$state)")
                            result.success(connected)
                        }
                        "getState" -> {
                            val snapshot = VpnStateBus.snapshot()
                            Log.d(TAG, "getState → $snapshot")
                            result.success(snapshot)
                        }
                        "getPendingError" -> {
                            val err = VpnStateBus.consumePendingError()
                            Log.d(TAG, "getPendingError → $err")
                            result.success(err)
                        }
                        "peekPendingError" -> {
                            result.success(VpnStateBus.peekPendingError())
                        }
                        "getNotificationErrorLog" -> {
                            val log = NotificationErrorLogger.readAll(this)
                            Log.d(TAG, "getNotificationErrorLog length=${log.length}")
                            result.success(log)
                        }
                        "clearNotificationErrorLog" -> {
                            NotificationErrorLogger.clear(this)
                            Log.d(TAG, "clearNotificationErrorLog done")
                            result.success(true)
                        }
                        "requestNotificationPermission" ->
                            handleRequestNotification(result)
                        "getAutostart" ->
                            result.success(ConfigPersistence.isAutostartEnabled(this))
                        "setAutostart" -> {
                            val enabled = call.argument<Boolean>("enabled") ?: false
                            ConfigPersistence.setAutostart(this, enabled)
                            result.success(null)
                        }
                        "clearLastConfig" -> {
                            ConfigPersistence.clearLastConfig(this)
                            result.success(true)
                        }
                        "getLastConfig" -> {
                            result.success(ConfigPersistence.loadLastConfig(this))
                        }

                        "saveSelectedConfig" -> {
                            val args = call.arguments as? Map<String, Any> ?: emptyMap()
                            ConfigPersistence.saveSelectedConfig(this, args)
                            result.success(true)
                        }
                        "getSelectedConfig" -> {
                            result.success(ConfigPersistence.loadSelectedConfig(this))
                        }
                        "clearSelectedConfig" -> {
                            ConfigPersistence.clearSelectedConfig(this)
                            result.success(true)
                        }

                        "openAlwaysOnSettings" -> handleOpenAlwaysOn(result)
                        "openBatteryOptimizationSettings" ->
                            handleBatteryOptimization(result)
                        "isIgnoringBatteryOptimizations" -> {
                            result.success(isIgnoringBatteryOptimizations())
                        }
                        "openAppSettings" -> handleOpenAppSettings(result)

                        "probeHealth" -> {
                            val health = MyVpnHealth.probeHealth()
                            Log.d(TAG, "probeHealth → $health")
                            result.success(health)
                        }
                        "setKillSwitch" -> {
                            val enabled = call.argument<Boolean>("enabled") ?: false
                            Log.d(TAG, "setKillSwitch → $enabled")
                            MyVpnHealth.setKillSwitch(applicationContext, enabled)
                            result.success(null)
                        }
                        "isKillSwitchActive" -> {
                            val active = MyVpnHealth.isKillSwitchActive(applicationContext)
                            Log.d(TAG, "isKillSwitchActive → $active")
                            result.success(active)
                        }

                        "scheduleJobWatchdog" -> {
                            Log.d(TAG, "scheduleJobWatchdog")
                            val ok = (application as? MyVpnApp)?.ensureWatchdogScheduled() ?: false
                            Log.d(TAG, "scheduleJobWatchdog → $ok")
                            result.success(ok)
                        }
                        "cancelJobWatchdog" -> {
                            Log.d(TAG, "cancelJobWatchdog")
                            (application as? MyVpnApp)?.cancelWatchdog()
                            result.success(true)
                        }

                        "scheduleRestart" -> {
                            val minutes = call.argument<Int>("minutes") ?: 15
                            val delayMs = minutes * 60_000L
                            Log.d(TAG, "scheduleRestart minutes=$minutes (delayMs=$delayMs)")
                            ServiceRestartReceiver.scheduleAlarm(this, delayMs)
                            result.success(true)
                        }
                        "cancelRestart" -> {
                            Log.d(TAG, "cancelRestart")
                            ServiceRestartReceiver.cancelAlarm(this)
                            result.success(true)
                        }

                        "openAutoStartSettings" -> {
                            Log.d(TAG, "openAutoStartSettings")
                            result.success(openAutoStartSettingsInternal())
                        }

                        "requestIgnoreBatteryOptimization" -> {
                            Log.d(TAG, "requestIgnoreBatteryOptimization")
                            handleBatteryOptimization(result)
                        }

                        "setAutoStartUnified" -> {
                            val enabled = call.argument<Boolean>("enabled") ?: true
                            (application as? MyVpnApp)?.setAutoStart(enabled)
                            result.success(true)
                        }
                        "getAutoStartUnified" -> {
                            result.success(
                                (application as? MyVpnApp)?.isAutoStartEnabled() ?: true
                            )
                        }

                        "getLogDirectory" -> {
                            val path = VpnLogger.getLogDirectoryPath()
                            Log.d(TAG, "getLogDirectory → $path")
                            result.success(path)
                        }
                        "listLogFiles" -> {
                            val files = VpnLogger.listLogFiles().map { f ->
                                mapOf(
                                    "name" to f.name,
                                    "size" to f.length(),
                                    "lastModified" to f.lastModified(),
                                    "path" to f.absolutePath
                                )
                            }
                            Log.d(TAG, "listLogFiles → ${files.size} files")
                            result.success(files)
                        }
                        "readLogFile" -> {
                            val name = call.argument<String>("name")
                            if (name == null) {
                                result.error("BAD_ARGS", "missing 'name'", null)
                                return@setMethodCallHandler
                            }
                            val content = readLogFileSafe(name)
                            Log.d(TAG, "readLogFile $name → ${content?.length ?: 0} chars")
                            result.success(content)
                        }
                        "deleteLogFile" -> {
                            val name = call.argument<String>("name")
                            if (name == null) {
                                result.error("BAD_ARGS", "missing 'name'", null)
                                return@setMethodCallHandler
                            }
                            result.success(deleteLogFileSafe(name))
                        }
                        "deleteAllLogs" -> {
                            val count = deleteAllLogsSafe()
                            Log.d(TAG, "deleteAllLogs → deleted $count")
                            result.success(count)
                        }
                        "shareLogFiles" -> {
                            val names = call.argument<List<String>>("names") ?: emptyList()
                            result.success(shareLogFiles(names))
                        }
                        "shareLatestSession" -> {
                            result.success(shareLatestSession())
                        }

                        else -> {
                            Log.w(TAG, "unknown method: ${call.method}")
                            result.notImplemented()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "method ${call.method} failed", e)
                    NotificationErrorLogger.log(this, "MethodChannel/${call.method}", e)
                    try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
                    result.error("METHOD_ERROR", e.message, null)
                }
            }

        EventChannel(engine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(args: Any?, sink: EventChannel.EventSink?) {
                    Log.d(TAG, "EventChannel onListen")
                    VpnStateBus.attachSink(sink)
                }
                override fun onCancel(args: Any?) {
                    Log.d(TAG, "EventChannel onCancel")
                    VpnStateBus.attachSink(null)
                }
            })
    }

    // ------------------------------------------------------------------
    // Permission results
    // ------------------------------------------------------------------

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN) {
            permissionRequestInFlight = false
            val granted = resultCode == Activity.RESULT_OK
            Log.d(TAG, "VPN permission result: granted=$granted")

            if (granted && pendingConfArgs != null) {
                try {
                    MyVpnService.start(this, pendingConfArgs!!)
                    Log.i(TAG, "onActivityResult: MyVpnService.start dispatched (from .conf)")
                } catch (e: Throwable) {
                    Log.e(TAG, "onActivityResult: start failed", e)
                    NotificationErrorLogger.log(this, "onActivityResult/start", e)
                }
                pendingConfArgs = null
            }

            if (!granted) {
                NotificationErrorLogger.log(
                    this, "onActivityResult/REQUEST_VPN", null, "VPN permission denied"
                )
            }
            pendingPermissionResult?.success(granted)
            pendingPermissionResult = null
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIF) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            Log.d(TAG, "POST_NOTIFICATIONS granted=$granted")
            NotificationErrorLogger.log(
                this, "onRequestPermissionsResult/REQUEST_NOTIF", null,
                if (granted) "granted" else "denied by user"
            )
            pendingNotifResult?.success(granted)
            pendingNotifResult = null
        }
    }

    // ============================================================
    // Handlers
    // ============================================================

    private fun handlePrepare(result: MethodChannel.Result) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            Log.d(TAG, "VPN permission already granted")
            result.success(true)
            return
        }
        if (pendingPermissionResult != null) {
            Log.w(TAG, "prepare called while another permission request is pending")
            result.error("BUSY", "permission request already in flight", null)
            return
        }
        Log.d(TAG, "requesting VPN permission")
        pendingPermissionResult = result
        permissionRequestInFlight = true
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_VPN)
        } catch (e: Exception) {
            Log.e(TAG, "failed to launch permission intent", e)
            NotificationErrorLogger.log(this, "handlePrepare/startActivityForResult", e)
            pendingPermissionResult = null
            permissionRequestInFlight = false
            result.error("PERMISSION_LAUNCH_FAILED", e.message, null)
        }
    }

    private fun handleConnect(call: MethodCall, result: MethodChannel.Result) {
        @Suppress("UNCHECKED_CAST")
        val args = call.arguments as? Map<String, Any>
        if (args == null) {
            Log.e(TAG, "connect called without args map")
            result.error("BAD_ARGS", "connect requires a map", null)
            return
        }
        Log.d(TAG, "connect args keys=${args.keys}")

        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            Log.w(TAG, "connect called without VPN permission")
            NotificationErrorLogger.log(
                this, "handleConnect/noVpnPermission", null, "VpnService.prepare != null"
            )
            result.error("NO_PERMISSION", "VPN permission not granted", null)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                Log.w(TAG, "connect called but POST_NOTIFICATIONS not granted")
                NotificationErrorLogger.log(
                    this, "handleConnect/noNotifPermission", null, "POST_NOTIFICATIONS not granted"
                )
                result.error(
                    "NO_NOTIFICATION_PERMISSION",
                    "صلاحية الإشعارات مطلوبة لتشغيل VPN. اذهب للإعدادات واسمح بها.",
                    null
                )
                return
            }
        }

        try {
            MyVpnService.start(this, args)
            result.success(null)
        } catch (e: Exception) {
            Log.e(TAG, "MyVpnService.start failed", e)
            NotificationErrorLogger.log(this, "handleConnect/MyVpnService.start", e)
            try { VpnStateBus.emit("error", e.message ?: e.toString()) } catch (_: Throwable) {}
            result.error("START_FAILED", e.message, null)
            return
        }

        if (!isIgnoringBatteryOptimizations() && AppLifecycle.isForeground) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Throwable) {
                Log.w(TAG, "handleConnect: failed to request ignore battery optimizations", e)
            }
        } else {
            Log.d(TAG, "handleConnect: battery optimization already ignored ✅")
        }

        if (AppLifecycle.isForeground) {
            try {
                if (openAutoStartSettingsInternal()) {
                    Log.d(TAG, "handleConnect: autostart settings opened")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "handleConnect: autostart settings failed", e)
            }
        }
    }

    private fun handleRequestNotification(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            result.success(true)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            Log.d(TAG, "POST_NOTIFICATIONS already granted")
            result.success(true)
            return
        }
        if (pendingNotifResult != null) {
            Log.w(TAG, "notification permission already in flight")
            result.error("BUSY", "notification request already in flight", null)
            return
        }
        Log.d(TAG, "requesting POST_NOTIFICATIONS")
        pendingNotifResult = result
        try {
            @Suppress("DEPRECATION")
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIF
            )
        } catch (e: Exception) {
            Log.e(TAG, "failed to launch notification permission", e)
            NotificationErrorLogger.log(this, "handleRequestNotification/requestPermissions", e)
            pendingNotifResult = null
            result.error("NOTIF_LAUNCH_FAILED", e.message, null)
        }
    }

    private fun handleOpenAlwaysOn(result: MethodChannel.Result) {
        try {
            startActivity(Intent("android.net.vpn.SETTINGS"))
            result.success(true)
            return
        } catch (e: Exception) {
            Log.w(TAG, "android.net.vpn.SETTINGS not available: ${e.message}")
        }
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Settings.ACTION_VPN_SETTINGS not available", e)
            NotificationErrorLogger.log(this, "handleOpenAlwaysOn", e)
            result.success(false)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "isIgnoringBatteryOptimizations failed", e)
            false
        }
    }

    private fun handleBatteryOptimization(result: MethodChannel.Result) {
        try {
            if (isIgnoringBatteryOptimizations()) {
                Log.d(TAG, "already ignoring battery optimizations")
                result.success(true)
                return
            }

            pendingBatteryResult = result

            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
                Log.d(TAG, "handleBatteryOptimization: launched REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
                return
            } catch (e: Exception) {
                Log.w(TAG, "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS failed: ${e.message}", e)
                NotificationErrorLogger.log(this, "handleBatteryOptimization/requestIgnore", e)
            }

            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                Log.d(TAG, "handleBatteryOptimization: launched IGNORE_BATTERY_OPTIMIZATION_SETTINGS")
                return
            } catch (e: Exception) {
                Log.w(TAG, "IGNORE_BATTERY_OPTIMIZATION_SETTINGS failed: ${e.message}", e)
                NotificationErrorLogger.log(this, "handleBatteryOptimization/settings", e)
            }

            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
                Log.d(TAG, "handleBatteryOptimization: launched APPLICATION_DETAILS_SETTINGS")
                return
            } catch (e: Exception) {
                Log.e(TAG, "all battery optimization intents failed", e)
                NotificationErrorLogger.log(this, "handleBatteryOptimization/allFailed", e)
            }

            pendingBatteryResult = null
            result.success(false)
        } catch (e: Exception) {
            Log.e(TAG, "battery optimization intent failed", e)
            NotificationErrorLogger.log(this, "handleBatteryOptimization", e)
            pendingBatteryResult = null
            result.success(false)
        }
    }

    private fun maybeAskBatteryOptimizationOnce() {
        try {
            if (isIgnoringBatteryOptimizations()) return

            val prefs = getSharedPreferences(PREFS_BATTERY_OPT, MODE_PRIVATE)
            if (prefs.getBoolean(KEY_BATTERY_ASKED, false)) return

            prefs.edit().putBoolean(KEY_BATTERY_ASKED, true).apply()

            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    if (isFinishing || isDestroyed) {
                        Log.d(TAG, "maybeAskBatteryOptimizationOnce: activity destroyed — skip")
                        return@postDelayed
                    }
                    if (!isIgnoringBatteryOptimizations()) {
                        Log.d(TAG, "maybeAskBatteryOptimizationOnce: launching intent")
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "maybeAskBatteryOptimizationOnce fallback failed", e)
                }
            }, 2500L)
        } catch (e: Throwable) {
            Log.w(TAG, "maybeAskBatteryOptimizationOnce failed", e)
        }
    }

    private fun handleOpenAppSettings(result: MethodChannel.Result) {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "openAppSettings failed", e)
            NotificationErrorLogger.log(this, "handleOpenAppSettings", e)
            result.success(false)
        }
    }

    private fun openAutoStartSettingsInternal(): Boolean {
        val componentNames = listOf(
            "com.miui.securitycenter" to
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.miui.securitycenter" to
                "com.miui.powercenter.PowerSettings",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.optimize.process.ProtectActivity",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oppo.safe" to
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            "com.iqoo.secure" to
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            "com.letv.android.letvsafe" to
                "com.letv.android.letvsafe.AutobootManageActivity",
            "com.asus.mobilemanager" to
                "com.asus.mobilemanager.entry.FunctionActivity",
            "com.meizu.safe" to
                "com.meizu.safe.permission.SmartBGActivity",
            "com.samsung.android.lool" to
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            "com.samsung.android.sm" to
                "com.samsung.android.sm.ui.battery.BatteryActivity"
        )

        for ((pkg, cls) in componentNames) {
            try {
                val intent = Intent().apply {
                    component = android.content.ComponentName(pkg, cls)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (packageManager.resolveActivity(intent, 0) != null) {
                    startActivity(intent)
                    Log.d(TAG, "opened autostart: $pkg/$cls")
                    return true
                }
            } catch (_: Exception) {
            }
        }

        return try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            Log.d(TAG, "opened app details (autostart fallback)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "openAutoStartSettingsInternal failed", e)
            NotificationErrorLogger.log(this, "openAutoStartSettingsInternal", e)
            false
        }
    }

    // ============================================================
    // دوال السجلات
    // ============================================================

    private fun readLogFileSafe(name: String): String? {
        return try {
            val dir = VpnLogger.getLogDirectory()
            val file = File(dir, name)
            if (!file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                Log.w(TAG, "readLogFileSafe: path traversal attempt blocked: $name")
                return null
            }
            if (!file.exists() || !file.isFile) {
                Log.w(TAG, "readLogFileSafe: file not found: $name")
                return null
            }
            file.readText()
        } catch (e: Throwable) {
            Log.e(TAG, "readLogFileSafe failed: $name", e)
            VpnLogger.error(TAG, "readLogFileSafe failed: $name", e)
            null
        }
    }

    private fun deleteLogFileSafe(name: String): Boolean {
        return try {
            val dir = VpnLogger.getLogDirectory()
            val file = File(dir, name)
            if (!file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                Log.w(TAG, "deleteLogFileSafe: path traversal blocked: $name")
                return false
            }
            if (file.exists() && file.delete()) {
                Log.d(TAG, "deleteLogFileSafe: deleted $name")
                VpnLogger.log(TAG, "Deleted log file: $name")
                true
            } else {
                Log.w(TAG, "deleteLogFileSafe: failed to delete $name")
                false
            }
        } catch (e: Throwable) {
            Log.e(TAG, "deleteLogFileSafe failed: $name", e)
            VpnLogger.error(TAG, "deleteLogFileSafe failed: $name", e)
            false
        }
    }

    private fun deleteAllLogsSafe(): Int {
        return try {
            val dir = VpnLogger.getLogDirectory()
            val files = dir.listFiles() ?: return 0
            var count = 0
            for (f in files) {
                if (f.isFile && f.delete()) count++
            }
            VpnLogger.log(TAG, "Deleted $count log files")
            count
        } catch (e: Throwable) {
            Log.e(TAG, "deleteAllLogsSafe failed", e)
            VpnLogger.error(TAG, "deleteAllLogsSafe failed", e)
            0
        }
    }

    private fun shareLogFiles(names: List<String>): Boolean {
        return try {
            val dir = VpnLogger.getLogDirectory()
            val files: List<File> = if (names.isEmpty()) {
                dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
                    ?: emptyList()
            } else {
                names.mapNotNull { n ->
                    val f = File(dir, n)
                    if (f.exists() && f.isFile &&
                        f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) f else null
                }
            }
            if (files.isEmpty()) {
                Log.w(TAG, "shareLogFiles: no files to share")
                return false
            }

            val toShare = files.take(20)

            val uris = ArrayList<Uri>()
            for (f in toShare) {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    f
                )
                uris.add(uri)
            }

            val shareIntent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uris[0])
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/plain"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }

            val chooser = Intent.createChooser(shareIntent, "مشاركة سجلات VPN")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(chooser)
            Log.d(TAG, "shareLogFiles: shared ${uris.size} files")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "shareLogFiles failed", e)
            VpnLogger.error(TAG, "shareLogFiles failed", e)
            false
        }
    }

    private fun shareLatestSession(): Boolean {
        return try {
            val dir = VpnLogger.getLogDirectory()
            val latest = dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("session_") }
                ?.maxByOrNull { it.lastModified() }
            if (latest == null) {
                Log.w(TAG, "shareLatestSession: no session file found")
                return false
            }
            shareLogFiles(listOf(latest.name))
        } catch (e: Throwable) {
            Log.e(TAG, "shareLatestSession failed", e)
            false
        }
    }
}
