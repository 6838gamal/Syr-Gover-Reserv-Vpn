package gamalsolutions.syria.syrgovervpn

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * نظام تسجيل شامل:
 * - ملف session_log_<timestamp>.txt  (كل شيء)
 * - ملف network_log_<timestamp>.txt  (أحداث الشبكة فقط)
 * - ملف errors_log_<timestamp>.txt   (الأخطاء فقط)
 * - ملف vpn_state_<timestamp>.txt    (تغييرات حالة VPN)
 *
 * يُحفظ في مكانين:
 *  1) filesDir/logs/  (داخلي)
 *  2) getExternalFilesDir("logs")/  (خارجي — يظهر في مدير الملفات)
 */
object VpnLogger {

    private const val TAG = "VpnLogger"
    private const val MAX_FILE_SIZE = 2 * 1024 * 1024L  // 2MB
    private const val MAX_FILES_PER_TYPE = 20

    private val tsFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val lineFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private lateinit var appContext: Context
    private lateinit var sessionStamp: String
    private var initialized = false

    private val lock = Any()

    // ملفات الجلسة الحالية
    private var sessionFile: File? = null
    private var networkFile: File? = null
    private var errorsFile: File? = null
    private var stateFile: File? = null

    /**
     * يجب استدعاؤها مرة واحدة عند بدء التطبيق (من MyVpnApp.onCreate)
     */
    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            appContext = context.applicationContext
            sessionStamp = tsFormat.format(Date())
            initialized = true

            sessionFile = createLogFile("session_$sessionStamp.txt")
            networkFile = createLogFile("network_$sessionStamp.txt")
            errorsFile = createLogFile("errors_$sessionStamp.txt")
            stateFile = createLogFile("vpn_state_$sessionStamp.txt")

            cleanupOldFiles()

            writeHeader()
            Log.i(TAG, "VpnLogger initialized — session=$sessionStamp")
        }
    }

    /**
     * كتابة ترويسة الجهاز في بداية كل ملف session
     */
    private fun writeHeader() {
        val header = buildString {
            appendLine("=".repeat(70))
            appendLine("VPN SESSION LOG")
            appendLine("=".repeat(70))
            appendLine("Session start : ${lineFormat.format(Date())}")
            appendLine("Package       : ${appContext.packageName}")
            appendLine("Version       : ${getAppVersion()}")
            appendLine("Android SDK   : ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
            appendLine("Device        : ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Brand/Product : ${Build.BRAND} / ${Build.PRODUCT}")
            appendLine("ABI           : ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("=".repeat(70))
            appendLine()
        }
        sessionFile?.appendText(header)
        // نسخ الترويسة أيضاً إلى ملفات أخرى للسياق
        networkFile?.appendText(header)
        errorsFile?.appendText(header)
        stateFile?.appendText(header)
    }

    private fun getAppVersion(): String {
        return try {
            val pi = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            "${pi.versionName} (${pi.longVersionCode})"
        } catch (_: Throwable) { "unknown" }
    }

    // ==========================================================
    // ✅ واجهات التسجيل العامة
    // ==========================================================

    /**
     * سجل حدثاً عاماً (session فقط)
     */
    fun log(tag: String, message: String) {
        if (!initialized) return
        val line = "[${lineFormat.format(Date())}] [$tag] $message"
        synchronized(lock) {
            sessionFile?.appendLineSafe(line)
        }
        Log.d(TAG, line)
    }

    /**
     * سجل حدث شبكة (session + network)
     */
    fun network(tag: String, message: String) {
        if (!initialized) return
        val line = "[${lineFormat.format(Date())}] [$tag] $message"
        synchronized(lock) {
            sessionFile?.appendLineSafe(line)
            networkFile?.appendLineSafe(line)
        }
        Log.d(TAG, line)
    }

    /**
     * سجل خطأ (session + errors + stacktrace)
     */
    fun error(tag: String, message: String, throwable: Throwable? = null) {
        if (!initialized) return
        val line = buildString {
            append("[${lineFormat.format(Date())}] [$tag] $message")
            if (throwable != null) {
                appendLine()
                appendLine("---- STACK TRACE ----")
                appendLine(throwable.stackTraceToString())
                appendLine("---------------------")
            }
        }
        synchronized(lock) {
            sessionFile?.appendLineSafe(line)
            errorsFile?.appendLineSafe(line)
        }
        Log.e(TAG, line, throwable)
    }

    /**
     * سجل تغيير حالة VPN (session + vpn_state)
     */
    fun state(previous: String, current: String, reason: String = "") {
        if (!initialized) return
        val line = buildString {
            append("[${lineFormat.format(Date())}] ")
            append("STATE: $previous → $current")
            if (reason.isNotBlank()) append(" | reason=$reason")
        }
        synchronized(lock) {
            sessionFile?.appendLineSafe(line)
            stateFile?.appendLineSafe(line)
        }
        Log.i(TAG, line)
    }

    // ==========================================================
    // إدارة الملفات
    // ==========================================================

    /**
     * ينشئ الملف في المكانين (داخلي + خارجي) ويكتب فيهما معاً.
     * لكن File API لا يدعم الكتابة المزدوجة، لذا نستخدم ملفاً داخلياً
     * وننسخه دورياً إلى الخارجي (أو نستخدم نسختين).
     *
     * ✅ الحل: نكتب مباشرة إلى الخارجي إن أمكن (يظهر في مدير الملفات)،
     *          وإلا نستخدم الداخلي.
     */
    private fun createLogFile(name: String): File? {
        val dir = getLogDirectory()
        return try {
            val f = File(dir, name)
            f.parentFile?.mkdirs()
            if (!f.exists()) f.createNewFile()
            f
        } catch (e: Throwable) {
            Log.e(TAG, "createLogFile failed for $name", e)
            null
        }
    }

    /**
     * يعيد مجلد السجلات:
     * - الخارجي إن أمكن (أسهل وصولاً)
     * - وإلا الداخلي
     */
    fun getLogDirectory(): File {
        val external = appContext.getExternalFilesDir("logs")
        return external ?: File(appContext.filesDir, "logs")
    }

    /**
     * التنظيف: احتفظ بآخر MAX_FILES_PER_TYPE ملف لكل نوع
     */
    private fun cleanupOldFiles() {
        try {
            val dir = getLogDirectory()
            val files = dir.listFiles() ?: return
            val grouped = files.groupBy { f ->
                when {
                    f.name.startsWith("session_") -> "session"
                    f.name.startsWith("network_") -> "network"
                    f.name.startsWith("errors_") -> "errors"
                    f.name.startsWith("vpn_state_") -> "state"
                    else -> "other"
                }
            }
            grouped.forEach { (_, list) ->
                val sorted = list.sortedByDescending { it.lastModified() }
                sorted.drop(MAX_FILES_PER_TYPE).forEach { it.delete() }
            }
            // حذف الملفات الأكبر من الحد
            files.filter { it.length() > MAX_FILE_SIZE }.forEach { it.delete() }
        } catch (e: Throwable) {
            Log.w(TAG, "cleanupOldFiles failed", e)
        }
    }

    /**
     * يعيد قائمة بكل ملفات السجل الحالية
     */
    fun listLogFiles(): List<File> {
        return getLogDirectory().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /**
     * يعيد مسار مجلد السجلات كنص (للعرض في التطبيق)
     */
    fun getLogDirectoryPath(): String = getLogDirectory().absolutePath

    private fun File.appendLineSafe(line: String) {
        try {
            if (length() > MAX_FILE_SIZE) {
                // تدوير: احذف أقدم نصف
                val text = readText()
                writeText(text.substring(text.length / 2))
            }
            appendText(line + "\n")
        } catch (e: Throwable) {
            Log.e(TAG, "appendLineSafe failed", e)
        }
    }
}
