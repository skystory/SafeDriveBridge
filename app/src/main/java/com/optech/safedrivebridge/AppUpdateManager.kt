package com.optech.safedrivebridge

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** APK 를 설치 화면에 넘기기 위한 FileProvider (Tmap SDK 의 FileProvider 와 이름이 겹치지 않게 따로 둔다) */
class UpdateFileProvider : FileProvider()

/**
 * 새 버전 안내 → APK 다운로드 → 설치 화면 열기.
 *  1. GitHub 최신 릴리스 버전이 지금 앱보다 높으면 안내 창을 띄운다.
 *  2. "다운로드"를 누르면 DownloadManager 로 앱 전용 폴더(Download)에 APK 를 받는다. (진행률 표시)
 *  3. 다 받으면 안드로이드 설치 화면을 연다. "출처를 알 수 없는 앱" 허용이 없으면 설정 화면으로 안내한다.
 */
class AppUpdateManager(
    private val activity: AppCompatActivity,
    private val prefs: BridgePrefs
) {
    private val downloadManager: DownloadManager =
        activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    /** 설치 권한을 허용하러 설정에 다녀온 뒤(또는 화면이 다시 보일 때) 이어서 설치할 APK */
    private var pendingInstallApkFile: File? = null

    /** 업데이트 확인 중인지 (버전 표시를 여러 번 눌러도 한 번만 확인) */
    private var isCheckingForUpdate = false
    /** 지금 떠 있는 새 버전 안내 창 (같은 안내가 겹쳐 뜨지 않게) */
    private var shownUpdateDialog: AlertDialog? = null

    /** 앱 실행 때 자동 확인: 새 버전이 없거나, 건너뛰기로 한 버전이거나, 조회에 실패하면 조용히 넘어간다 */
    fun checkOnLaunch() {
        activity.lifecycleScope.launch {
            withContext(Dispatchers.IO) { deleteInstalledUpdateApks() }
            // 첫 화면·권한 요청이 먼저 뜨도록 잠깐 기다린다
            delay(LAUNCH_CHECK_DELAY_MS)
            checkForUpdate(isManualCheck = false)
        }
    }

    /**
     * 이미 설치가 끝난 업데이트 APK(지금 버전과 같거나 낮은 버전)를 지운다. (한 개 약 90MB 라 쌓이지 않게)
     * 아직 설치하지 않은 더 높은 버전 APK 는 남겨 둔다.
     */
    private fun deleteInstalledUpdateApks() {
        val downloadDirectory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
        val installedVersionName = BuildConfig.VERSION_NAME
        val installedApkFiles = downloadDirectory.listFiles()
            ?.filter { apkFile -> apkFile.isFile && AppUpdateChecker.isInstalledUpdateApk(apkFile.name, installedVersionName) }
            .orEmpty()
        for (installedApkFile in installedApkFiles) {
            val apkSizeText = formatMegabytes(installedApkFile.length())
            if (installedApkFile.delete()) {
                BridgeLog.d("[업데이트] 설치가 끝난 APK 삭제: ${installedApkFile.name} ($apkSizeText)")
            }
        }
    }

    /** 사용자가 직접 확인 (설정 화면의 버전 표시를 눌렀을 때): 결과를 항상 알려준다 */
    fun checkManually() {
        if (isCheckingForUpdate || shownUpdateDialog?.isShowing == true) return
        if (activeDownloadId >= 0L) {
            showToast("업데이트를 받는 중입니다")
            return
        }
        Toast.makeText(activity, "업데이트 확인 중…", Toast.LENGTH_SHORT).show()
        activity.lifecycleScope.launch { checkForUpdate(isManualCheck = true) }
    }

    /** 설정(설치 권한)에서 돌아왔을 때 이어서 설치. 화면의 onResume 에서 부른다 */
    fun resumePendingInstall() {
        val apkFile = pendingInstallApkFile ?: return
        if (!canInstallPackages()) return
        pendingInstallApkFile = null
        openInstaller(apkFile)
    }

    private suspend fun checkForUpdate(isManualCheck: Boolean) {
        if (isCheckingForUpdate) return
        isCheckingForUpdate = true
        val latestRelease = try {
            withContext(Dispatchers.IO) { AppUpdateChecker.fetchLatestRelease() }
        } finally {
            isCheckingForUpdate = false
        }
        if (activity.isFinishing || activity.isDestroyed) return
        // 자동 확인: PIP 이거나 이 화면이 앞에 없으면(설정 화면을 연 상태 등) 안내 창을 띄우지 않는다 (다음 실행 때 다시 확인)
        if (!isManualCheck) {
            val isInPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity.isInPictureInPictureMode
            val isScreenInFront = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (isInPip || !isScreenInFront || activeDownloadId >= 0L) return
        }

        val currentVersionName = BuildConfig.VERSION_NAME
        when {
            latestRelease == null -> {
                if (isManualCheck) showToast("업데이트 정보를 가져오지 못했습니다. 인터넷 연결을 확인해 주세요")
            }
            !AppUpdateChecker.isNewerVersion(latestRelease.versionName, currentVersionName) -> {
                if (isManualCheck) showToast("최신 버전입니다 (v$currentVersionName)")
            }
            !isManualCheck && prefs.skippedUpdateVersion == latestRelease.versionName -> {
                BridgeLog.d("[업데이트] 새 버전 v${latestRelease.versionName} 있음 (건너뛰기로 한 버전이라 안내 안 함)")
            }
            else -> {
                BridgeLog.d("[업데이트] 새 버전 안내: v$currentVersionName → v${latestRelease.versionName}")
                showUpdateDialog(latestRelease, currentVersionName)
            }
        }
    }

    private fun showUpdateDialog(latestRelease: LatestRelease, currentVersionName: String) {
        if (shownUpdateDialog?.isShowing == true) return
        val changeNotes = AppUpdateChecker.extractChangeNotes(latestRelease.releaseNotes)
        val changeNotesPreview = changeNotes
            .take(RELEASE_NOTES_PREVIEW_LENGTH)
            .let { if (changeNotes.length > RELEASE_NOTES_PREVIEW_LENGTH) "$it…" else it }
        // 제목을 따로 두면 제목과 본문 사이가 크게 벌어져서, 제목을 본문 첫 줄(굵게)로 넣는다
        val dialogMessage = SpannableStringBuilder().apply {
            append(UPDATE_DIALOG_TITLE)
            setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(UPDATE_DIALOG_TITLE_SCALE), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n현재 v$currentVersionName → 새 버전 v${latestRelease.versionName}")
            if (changeNotesPreview.isNotEmpty()) append("\n\n변경 내용\n$changeNotesPreview")
        }
        shownUpdateDialog = MaterialAlertDialogBuilder(activity)
            .setMessage(dialogMessage)
            .setPositiveButton("다운로드") { _, _ -> startApkDownload(latestRelease) }
            .setNegativeButton("나중에", null)
            .setNeutralButton("이 버전 건너뛰기") { _, _ ->
                prefs.skippedUpdateVersion = latestRelease.versionName
                showToast("v${latestRelease.versionName} 안내를 더 이상 띄우지 않습니다 (설정의 버전 표시로 다시 확인 가능)")
            }
            .setOnDismissListener { shownUpdateDialog = null }
            .show()
    }

    private fun startApkDownload(latestRelease: LatestRelease) {
        val apkFileName = AppUpdateChecker.updateApkFileName(latestRelease.versionName)
        val downloadDirectory = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (downloadDirectory == null) {
            showToast("저장 공간을 사용할 수 없어 다운로드하지 못했습니다")
            return
        }
        if (activeDownloadId >= 0L) {
            showToast("업데이트를 받는 중입니다")
            return
        }
        val apkFile = File(downloadDirectory, apkFileName)
        // 이미 다 받아 둔 APK(설치 권한 허용 중 앱이 다시 시작된 경우 등)가 있으면 다시 받지 않고 바로 설치
        val isAlreadyDownloaded = apkFile.exists() && latestRelease.apkSizeBytes > 0 &&
            apkFile.length() == latestRelease.apkSizeBytes
        if (isAlreadyDownloaded) {
            BridgeLog.d("[업데이트] 이미 받은 APK 로 설치: ${apkFile.name} (${formatMegabytes(apkFile.length())})")
            installApk(apkFile)
            return
        }
        if (apkFile.exists()) apkFile.delete()

        val downloadRequest = DownloadManager.Request(Uri.parse(latestRelease.apkDownloadUrl))
            .setTitle("${activity.getString(R.string.app_name)} v${latestRelease.versionName}")
            .setDescription("업데이트 다운로드")
            .setMimeType(APK_MIME_TYPE)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, apkFileName)
        val downloadId = try {
            downloadManager.enqueue(downloadRequest)
        } catch (e: Exception) {
            // 기기의 "다운로드 관리자"가 꺼져 있는 경우 등
            BridgeLog.d("[업데이트] APK 다운로드 시작 실패: ${e.message}")
            showToast("다운로드를 시작하지 못했습니다. 기기의 '다운로드 관리자'가 켜져 있는지 확인해 주세요")
            return
        }
        activeDownloadId = downloadId
        BridgeLog.d("[업데이트] APK 다운로드 시작: ${latestRelease.apkDownloadUrl}")

        val progressDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("v${latestRelease.versionName} 다운로드 중")
            .setMessage("준비 중…")
            .setCancelable(false)
            .setNegativeButton("취소") { _, _ ->
                downloadManager.remove(downloadId)
                activeDownloadId = NO_ACTIVE_DOWNLOAD
                BridgeLog.d("[업데이트] APK 다운로드 취소")
            }
            .show()

        activity.lifecycleScope.launch {
            try {
                while (progressDialog.isShowing) {
                    val downloadProgress = queryDownloadProgress(downloadId)
                    if (downloadProgress == null) {
                        // 알림에서 다운로드를 취소하는 등 밖에서 지워진 경우
                        progressDialog.dismiss()
                        BridgeLog.d("[업데이트] APK 다운로드가 중단됨 (다운로드 목록에서 사라짐)")
                        showToast("다운로드가 중단되었습니다")
                        return@launch
                    }
                    when (downloadProgress.status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            progressDialog.dismiss()
                            BridgeLog.d("[업데이트] APK 다운로드 완료: ${apkFile.name} (${formatMegabytes(apkFile.length())})")
                            installWhenScreenVisible(apkFile)
                            return@launch
                        }
                        DownloadManager.STATUS_FAILED -> {
                            progressDialog.dismiss()
                            BridgeLog.d("[업데이트] APK 다운로드 실패 (사유 코드=${downloadProgress.failureReason})")
                            showToast("다운로드에 실패했습니다 (사유 코드 ${downloadProgress.failureReason})")
                            return@launch
                        }
                        else -> progressDialog.setMessage(describeProgress(downloadProgress, latestRelease.apkSizeBytes))
                    }
                    delay(DOWNLOAD_POLL_INTERVAL_MS)
                }
            } finally {
                if (activeDownloadId == downloadId) activeDownloadId = NO_ACTIVE_DOWNLOAD
            }
        }
    }

    /**
     * 다 받았을 때 화면이 보이면 바로 설치 화면을 열고, 백그라운드면 다음에 화면이 보일 때(onResume) 연다.
     * (안드로이드 10 이상은 백그라운드에서 다른 화면을 열 수 없다)
     */
    private fun installWhenScreenVisible(apkFile: File) {
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            installApk(apkFile)
            return
        }
        BridgeLog.d("[업데이트] 화면이 꺼져 있어 다음에 앱을 열 때 설치 화면을 엽니다")
        pendingInstallApkFile = apkFile
    }

    private data class DownloadProgress(
        val status: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val failureReason: Int
    )

    private fun queryDownloadProgress(downloadId: Long): DownloadProgress? {
        downloadManager.query(DownloadManager.Query().setFilterById(downloadId))?.use { downloadCursor ->
            if (!downloadCursor.moveToFirst()) return null
            return DownloadProgress(
                status = downloadCursor.getInt(downloadCursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                downloadedBytes = downloadCursor.getLong(downloadCursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                totalBytes = downloadCursor.getLong(downloadCursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                failureReason = downloadCursor.getInt(downloadCursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            )
        }
        return null
    }

    private fun describeProgress(downloadProgress: DownloadProgress, expectedApkBytes: Long): String {
        val totalBytes = if (downloadProgress.totalBytes > 0) downloadProgress.totalBytes else expectedApkBytes
        if (totalBytes <= 0) return "${formatMegabytes(downloadProgress.downloadedBytes)} 받는 중…"
        val progressPercent = (downloadProgress.downloadedBytes * 100 / totalBytes).coerceIn(0, 100)
        return "$progressPercent%  (${formatMegabytes(downloadProgress.downloadedBytes)} / ${formatMegabytes(totalBytes)})"
    }

    private fun installApk(apkFile: File) {
        if (canInstallPackages()) {
            openInstaller(apkFile)
            return
        }
        // 안드로이드 8 이상: 이 앱에 "출처를 알 수 없는 앱 설치" 허용이 필요하다
        pendingInstallApkFile = apkFile
        MaterialAlertDialogBuilder(activity)
            .setTitle("설치 권한 필요")
            .setMessage("업데이트를 설치하려면 이 앱의 '출처를 알 수 없는 앱 설치'를 허용해야 합니다.\n허용한 뒤 돌아오면 설치를 이어갑니다.")
            .setPositiveButton("설정 열기") { _, _ ->
                val unknownSourcesIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                try {
                    activity.startActivity(unknownSourcesIntent)
                } catch (_: Exception) {
                    // 이 설정 화면이 없는 기기(일부 관리형 기기 등)
                    pendingInstallApkFile = null
                    showToast("설정 화면을 열 수 없습니다. 설정 → 앱 → 특별한 접근 → 출처를 알 수 없는 앱 설치에서 허용해 주세요")
                }
            }
            .setNegativeButton("취소") { _, _ -> pendingInstallApkFile = null }
            .show()
    }

    private fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()

    private fun openInstaller(apkFile: File) {
        if (!apkFile.exists()) {
            showToast("받은 APK 파일을 찾지 못했습니다. 다시 다운로드해 주세요")
            return
        }
        val apkContentUri = FileProvider.getUriForFile(activity, "${activity.packageName}.updatefileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(apkContentUri, APK_MIME_TYPE)
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
            )
        BridgeLog.d("[업데이트] 설치 화면 열기: ${apkFile.name}")
        try {
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            BridgeLog.d("[업데이트] 설치 화면 열기 실패: ${e.message}")
            showToast("설치 화면을 열 수 없습니다")
        }
    }

    private fun showToast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun formatMegabytes(sizeBytes: Long): String =
        String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))

    companion object {
        private const val NO_ACTIVE_DOWNLOAD = -1L

        /** 받는 중인 다운로드 (없으면 -1). 메인·설정 화면의 업데이트 관리자가 함께 보도록 공유한다 */
        @Volatile private var activeDownloadId: Long = NO_ACTIVE_DOWNLOAD

        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val LAUNCH_CHECK_DELAY_MS = 2_000L
        private const val DOWNLOAD_POLL_INTERVAL_MS = 500L
        private const val RELEASE_NOTES_PREVIEW_LENGTH = 600
        private const val UPDATE_DIALOG_TITLE = "새 버전이 있습니다"
        private const val UPDATE_DIALOG_TITLE_SCALE = 1.2f
    }
}
