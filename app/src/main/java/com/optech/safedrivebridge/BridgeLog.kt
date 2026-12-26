package com.optech.safedrivebridge

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실차 검증용 로그.
 *  - 설정의 "로그 기록 사용"이 켜져 있을 때만 남는다. (꺼져 있으면 logcat·파일 모두 기록 안 함)
 *  - 앱 내부 저장소(files/logs)에 하루 한 파일(safedrive_log_20261223.txt)로 쌓고,
 *    설정 화면의 "로그 파일 다운로드"로 날짜 순서대로 합쳐 내보낸다.
 *  - **최근 7일(오늘 포함)치만 보관**한다. 그보다 오래된 날짜 파일은 앱 시작·날짜가 바뀔 때·
 *    내보내기 전에 자동으로 지운다.
 *  - 하루 파일이 10MB 를 넘으면 그날은 더 쓰지 않는다. (최대 약 70MB)
 *  - PC 에서는 `adb logcat -s SafeDriveBridge` 로도 볼 수 있다.
 */
object BridgeLog {
    private const val TAG = "SafeDriveBridge"
    private const val LOG_DIRECTORY_NAME = "logs"
    private const val DAILY_LOG_FILE_PREFIX = "safedrive_log_"
    private const val DAILY_LOG_FILE_SUFFIX = ".txt"

    /** 예전 방식(날짜 없이 한 파일 + 이전 파일)으로 남은 로그. 마지막 수정 시각으로 보관 기간을 판단한다. */
    private val LEGACY_LOG_FILE_NAMES = listOf("safedrive_log.1.txt", "safedrive_log.txt")

    /** 보관 일수 (오늘 포함) */
    const val RETENTION_DAYS = 7

    private const val MAX_DAILY_LOG_FILE_BYTES = 10L * 1024 * 1024
    /** 상세 로그를 켰을 때 하루 최대 용량 (1초마다 기록해 1시간에 약 2MB) */
    private const val MAX_DAILY_VERBOSE_LOG_FILE_BYTES = 30L * 1024 * 1024
    private const val FLUSH_WAIT_SECONDS = 3L

    @Volatile private var isEnabled: Boolean = false
    @Volatile private var isVerboseEnabled: Boolean = false

    /** 상세 로그를 남길지 (로그 기록 + 상세 로그 둘 다 켜져 있을 때). 상세 로그 문자열을 만들기 전에 확인한다 */
    val isVerbose: Boolean
        get() = isEnabled && isVerboseEnabled

    private val maxDailyLogFileBytes: Long
        get() = if (isVerboseEnabled) MAX_DAILY_VERBOSE_LOG_FILE_BYTES else MAX_DAILY_LOG_FILE_BYTES
    @Volatile private var isCrashLoggerInstalled = false
    @Volatile private var logDirectory: File? = null

    /** 마지막으로 오래된 로그를 정리한 날 (yyyyMMdd). 날짜가 바뀌면 다시 정리한다. 쓰기 스레드에서만 사용. */
    private var lastPrunedDayKey: String = ""

    /** 하루 용량을 넘겨 기록을 멈춘 날 (yyyyMMdd). 쓰기 스레드에서만 사용. */
    private var sizeLimitReachedDayKey: String = ""

    /** 파일 쓰기는 한 스레드에서 순서대로 처리 (호출 스레드를 막지 않음) */
    private val fileWriteExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "SafeDriveBridge-Log").apply { isDaemon = true }
        }
    }
    private val logTimestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.KOREA)
    private val dayKeyFormat = SimpleDateFormat("yyyyMMdd", Locale.KOREA)

    /** 앱 화면·서비스 시작 시 호출. 저장된 "로그 기록 사용" 설정을 읽고 오래된 로그를 정리한다. */
    fun init(context: Context) {
        val targetDirectory = File(context.applicationContext.filesDir, LOG_DIRECTORY_NAME).apply { mkdirs() }
        logDirectory = targetDirectory
        val bridgePrefs = BridgePrefs(context)
        isEnabled = bridgePrefs.logEnabled
        isVerboseEnabled = bridgePrefs.verboseLogEnabled
        runOnWriteThread { pruneOldLogFiles(targetDirectory, System.currentTimeMillis()) }
        installCrashLogger()
    }

    /**
     * 앱이 비정상 종료("앱에 버그가 있어…")될 때 원인(스택 트레이스)을 로그 파일에 남긴다.
     * 원인을 찾을 수 있도록 "로그 기록 사용"이 꺼져 있어도 이 한 건은 기록한다.
     * 기록한 뒤에는 원래 처리(시스템 오류 안내)를 그대로 이어서 한다.
     */
    private fun installCrashLogger() {
        if (isCrashLoggerInstalled) return
        isCrashLoggerInstalled = true
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { crashedThread, crashError ->
            writeCrashSynchronously(crashedThread, crashError)
            previousCrashHandler?.uncaughtException(crashedThread, crashError)
        }
    }

    /** 프로세스가 곧 끝나므로 쓰기 스레드를 거치지 않고 바로 파일에 쓴다. */
    private fun writeCrashSynchronously(crashedThread: Thread, crashError: Throwable) {
        val targetDirectory = logDirectory ?: return
        try {
            val crashedAtMs = System.currentTimeMillis()
            FileWriter(dailyLogFile(targetDirectory, crashedAtMs), true).use { logWriter ->
                logWriter.append(logTimestampFormat.format(Date(crashedAtMs)))
                    .append(" [오류] 앱 비정상 종료 (스레드=${crashedThread.name})\n")
                    .append(crashError.stackTraceToString())
                    .append('\n')
            }
        } catch (_: Throwable) {
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled == isEnabled) return
        if (enabled) {
            isEnabled = true
            d("[로그] 기록 시작")
        } else {
            d("[로그] 기록 중지")
            isEnabled = false
        }
    }

    fun setVerboseEnabled(enabled: Boolean) {
        if (enabled == isVerboseEnabled) return
        isVerboseEnabled = enabled
        d(if (enabled) "[로그] 상세 로그 시작" else "[로그] 상세 로그 중지")
    }

    /** 상세 로그: "상세 로그"를 켰을 때만 남긴다 */
    fun v(message: String) {
        if (!isVerbose) return
        d(message)
    }

    fun d(message: String) {
        if (!isEnabled) return
        try {
            Log.d(TAG, message)
        } catch (_: Throwable) {
            // JVM 단위 테스트(android.util.Log 없음)에서는 무시
        }
        val targetDirectory = logDirectory ?: return
        val loggedAtMs = System.currentTimeMillis()
        runOnWriteThread { appendLogLine(targetDirectory, loggedAtMs, message) }
    }

    /** 보관 기간 안의 로그를 날짜 순서대로 outputStream 에 쓴다. 쓴 바이트 수를 돌려준다. */
    fun exportTo(outputStream: OutputStream): Long {
        val targetDirectory = logDirectory ?: return 0L
        runOnWriteThread { pruneOldLogFiles(targetDirectory, System.currentTimeMillis()) }
        waitForPendingWrites()
        var writtenBytes = 0L
        for (logFile in orderedLogFiles(targetDirectory)) {
            logFile.inputStream().use { logInput -> writtenBytes += logInput.copyTo(outputStream) }
        }
        outputStream.flush()
        return writtenBytes
    }

    fun totalLogBytes(): Long {
        val targetDirectory = logDirectory ?: return 0L
        return orderedLogFiles(targetDirectory).sumOf { it.length() }
    }

    fun clear() {
        waitForPendingWrites()
        val targetDirectory = logDirectory ?: return
        orderedLogFiles(targetDirectory).forEach { it.delete() }
    }

    /**
     * 보관 기간(오늘 포함 RETENTION_DAYS 일)보다 오래된 로그 파일을 지운다.
     *  - 날짜 파일: 파일 이름의 날짜로 판단
     *  - 예전 방식 파일: 마지막 수정 시각으로 판단
     * @return 지운 파일 수
     */
    internal fun pruneOldLogFiles(targetDirectory: File, nowMs: Long): Int {
        val oldestKeptDayKey = oldestKeptDayKey(nowMs)
        val oldestKeptDayStartMs = dayStartMs(nowMs, daysAgo = RETENTION_DAYS - 1)
        var deletedFileCount = 0
        for (logFile in targetDirectory.listFiles().orEmpty()) {
            val dayKey = dayKeyOf(logFile)
            val isExpired = when {
                dayKey != null                         -> dayKey < oldestKeptDayKey
                logFile.name in LEGACY_LOG_FILE_NAMES  -> logFile.lastModified() < oldestKeptDayStartMs
                else                                   -> false
            }
            if (isExpired && logFile.delete()) deletedFileCount++
        }
        lastPrunedDayKey = dayKeyFormat.format(Date(nowMs))
        return deletedFileCount
    }

    /** 예전 방식 파일(오래된 것부터) → 날짜 파일(날짜 순) */
    internal fun orderedLogFiles(targetDirectory: File): List<File> {
        val legacyLogFiles = LEGACY_LOG_FILE_NAMES
            .map { File(targetDirectory, it) }
            .filter { it.exists() }
        val dailyLogFiles = targetDirectory.listFiles().orEmpty()
            .filter { dayKeyOf(it) != null }
            .sortedBy { it.name }
        return legacyLogFiles + dailyLogFiles
    }

    internal fun dailyLogFile(targetDirectory: File, loggedAtMs: Long): File =
        File(targetDirectory, DAILY_LOG_FILE_PREFIX + dayKeyFormat.format(Date(loggedAtMs)) + DAILY_LOG_FILE_SUFFIX)

    /** "safedrive_log_20261223.txt" → "20261223" (날짜 파일이 아니면 null) */
    private fun dayKeyOf(logFile: File): String? {
        val fileName = logFile.name
        if (!fileName.startsWith(DAILY_LOG_FILE_PREFIX) || !fileName.endsWith(DAILY_LOG_FILE_SUFFIX)) return null
        val dayKey = fileName.removePrefix(DAILY_LOG_FILE_PREFIX).removeSuffix(DAILY_LOG_FILE_SUFFIX)
        return dayKey.takeIf { it.length == 8 && it.all(Char::isDigit) }
    }

    /** 보관하는 가장 오래된 날 (오늘이 23일이고 7일 보관이면 17일) */
    private fun oldestKeptDayKey(nowMs: Long): String =
        dayKeyFormat.format(Date(dayStartMs(nowMs, daysAgo = RETENTION_DAYS - 1)))

    private fun dayStartMs(nowMs: Long, daysAgo: Int): Long =
        Calendar.getInstance(Locale.KOREA).apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_MONTH, -daysAgo)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun appendLogLine(targetDirectory: File, loggedAtMs: Long, message: String) {
        try {
            val dayKey = dayKeyFormat.format(Date(loggedAtMs))
            if (dayKey != lastPrunedDayKey) {
                pruneOldLogFiles(targetDirectory, loggedAtMs)
            }
            if (dayKey == sizeLimitReachedDayKey) return

            val dailyLogFile = dailyLogFile(targetDirectory, loggedAtMs)
            val isSizeLimitReached = dailyLogFile.length() > maxDailyLogFileBytes
            FileWriter(dailyLogFile, true).use { logWriter ->
                logWriter.append(logTimestampFormat.format(Date(loggedAtMs))).append(' ')
                if (isSizeLimitReached) {
                    logWriter.append("[로그] 오늘 로그가 ${maxDailyLogFileBytes / 1024 / 1024}MB 를 넘어 내일까지 기록을 멈춥니다")
                } else {
                    logWriter.append(message)
                }
                logWriter.append('\n')
            }
            if (isSizeLimitReached) sizeLimitReachedDayKey = dayKey
        } catch (_: Exception) {
        }
    }

    private fun runOnWriteThread(writeTask: () -> Unit) {
        try {
            fileWriteExecutor.execute(writeTask)
        } catch (_: Throwable) {
        }
    }

    /** 내보내기·삭제 전에 대기 중인 쓰기를 끝낸다 */
    private fun waitForPendingWrites() {
        try {
            fileWriteExecutor.submit {}.get(FLUSH_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }
}
