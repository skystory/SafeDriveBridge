package com.optech.safedrivebridge

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.optech.safedrivebridge.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: BridgePrefs
    private val builtInKeyUsageGuard by lazy { BuiltInKeyUsageGuard(prefs) }
    private lateinit var appUpdateManager: AppUpdateManager

    /** 지금 화면이 어두운 테마 색으로 그려져 있는지 (테마가 바뀌었는지 비교용) */
    private var isShownInDarkTheme = false
    /** 연동 테스트 결과 글자색 (아직 결과가 없으면 null). 테마가 바뀌면 같은 뜻의 색으로 다시 칠한다 */
    private var apiKeyStatusColorResId: Int? = null

    /** 저장 위치(다운로드 폴더 등)를 사용자가 고르는 시스템 파일 저장 화면 */
    private val logFileSaveLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { selectedFileUri: Uri? ->
        if (selectedFileUri != null) {
            exportLogFile(selectedFileUri)
        }
    }

    override fun onResume() {
        super.onResume()
        updateThemeColorsIfChanged()
        binding.tvDriveSummaries.text = prefs.recentDriveSummaries.ifEmpty { "아직 저장된 주행이 없습니다." }
        // 설치 권한을 허용하러 설정에 다녀왔으면 업데이트 설치를 이어간다
        if (::appUpdateManager.isInitialized) appUpdateManager.resumePendingInstall()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        isShownInDarkTheme = AppTheme.isDarkShown(this)
        AppTheme.applyWindowColors(this)
        SystemBarInsets.applyPadding(binding.root)
        setupSettingsTabs()
        prefs = BridgePrefs(this)
        BridgeLog.init(this)

        binding.etSettingsApiKey.setText(prefs.tmapApiKey)
        setupBuiltInKeyNotice()
        binding.etSettingsTargetIp.setText(prefs.targetIp)
        setupSelectBox(binding.spNetworkMode, NETWORK_MODE_OPTIONS, prefs.networkMode)
        binding.swIgnoreMobileCam.isChecked = prefs.ignoreMobileCam
        binding.swRearCamDecel.isChecked = prefs.decelForRearCam
        binding.swMobileCamDecel.isChecked = prefs.decelForMobileCam
        // 이동식을 아예 빼면 감속할 대상이 없으므로 고를 수 없게 한다
        binding.swMobileCamDecel.isEnabled = !prefs.ignoreMobileCam
        binding.swIgnoreMobileCam.setOnCheckedChangeListener { _, isMobileCamIgnored ->
            binding.swMobileCamDecel.isEnabled = !isMobileCamIgnored
        }
        binding.swMuteTmap.isChecked = prefs.muteTmapVoice
        setupSelectBox(binding.spLeaveAction, PIP_ON_LEAVE_OPTIONS, prefs.autoPipOnLeave)
        setupSelectBox(binding.spThemeMode, THEME_MODE_OPTIONS, prefs.themeMode)
        binding.swAutoStart.isChecked = prefs.autoStartOnLaunch
        binding.swAutoExitDisconnected.isChecked = prefs.autoExitWhenDisconnected
        binding.swAutoExitCarDisconnected.isChecked = prefs.autoExitWhenCarDisconnected
        binding.swAlertOptechLoss.isChecked = prefs.alertOptechLossWhileDriving
        binding.swAutoRestartTmap.isChecked = prefs.autoRestartTmapWhenStalled
        binding.swReceiveCarData.isChecked = prefs.receiveCarData
        // 값을 채운 뒤에 연결해야 화면을 열 때 안내가 뜨지 않는다
        binding.swReceiveCarData.setOnCheckedChangeListener { _, isReceiveCarDataChecked ->
            if (isReceiveCarDataChecked && !prefs.hasEverReceivedCarData) showCarPackageRequiredNotice()
        }

        // 버전 표시를 누르면 업데이트를 직접 확인한다
        appUpdateManager = AppUpdateManager(this, prefs)
        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvAppVersion.setOnClickListener { appUpdateManager.checkManually() }

        binding.btnBack.setOnClickListener { finish() }

        binding.btnSaveSettings.setOnClickListener {
            val newKey = binding.etSettingsApiKey.text.toString().trim()
            val newTargetIp = binding.etSettingsTargetIp.text.toString().trim()
            val keyProblemText = when {
                // 내장 기본 키가 있으면 개인 키는 비워 둬도 된다 (기본 키로 동작)
                newKey.isEmpty() && !prefs.hasBuiltInTmapKey        -> "Tmap API App Key를 입력하세요."
                newKey.isNotEmpty() && !isUsableAppKeyText(newKey)  -> "App Key에 쓸 수 없는 글자(한글·공백 등)가 있습니다. 다시 붙여 넣어 주세요."
                else                                                -> null
            }
            if (keyProblemText != null) {
                showInputProblem(keyProblemText, binding.etSettingsApiKey)
                return@setOnClickListener
            }
            if (newTargetIp.isNotEmpty() && !LocalNetworkSockets.isValidIpv4Text(newTargetIp)) {
                showInputProblem("OPTECH IP는 192.168.0.10 처럼 숫자로 입력하세요. (포트는 넣지 않습니다)", binding.etSettingsTargetIp)
                return@setOnClickListener
            }

            prefs.tmapApiKey = newKey
            prefs.targetIp = newTargetIp
            prefs.networkMode = selectedValueOf(binding.spNetworkMode, NETWORK_MODE_OPTIONS)
            prefs.ignoreMobileCam = binding.swIgnoreMobileCam.isChecked
            prefs.decelForRearCam = binding.swRearCamDecel.isChecked
            prefs.decelForMobileCam = binding.swMobileCamDecel.isChecked
            prefs.muteTmapVoice = binding.swMuteTmap.isChecked
            prefs.autoPipOnLeave = selectedValueOf(binding.spLeaveAction, PIP_ON_LEAVE_OPTIONS)
            prefs.autoStartOnLaunch = binding.swAutoStart.isChecked
            prefs.autoExitWhenDisconnected = binding.swAutoExitDisconnected.isChecked
            prefs.autoExitWhenCarDisconnected = binding.swAutoExitCarDisconnected.isChecked
            prefs.alertOptechLossWhileDriving = binding.swAlertOptechLoss.isChecked
            prefs.autoRestartTmapWhenStalled = binding.swAutoRestartTmap.isChecked
            prefs.receiveCarData = binding.swReceiveCarData.isChecked
            saveThemeMode()

            // Tmap 위치 보조(차량 GPS)는 Tmap 을 시작할 때 정해져, 실행 중에 켜면 앱을 다시 켜야 적용된다
            val isCarLocationAidPending = binding.swReceiveCarData.isChecked && !CarLocationHub.isTmapProviderRequested
            val savedMessage = if (isCarLocationAidPending) {
                "설정이 저장되었습니다. 차량 GPS 로 Tmap 위치를 보조하는 기능은 앱을 종료 후 다시 켜면 적용됩니다."
            } else {
                "설정이 저장되었습니다."
            }
            Toast.makeText(this, savedMessage, if (isCarLocationAidPending) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_OK)
            finish()
        }

        setupLogSection()
        setupApiKeyTest()
    }

    /** 설정 화면을 보는 중에 휴대폰 다크 모드가 바뀐 경우 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppTheme.onScreenConfigurationChanged(newConfig)
        updateThemeColorsIfChanged()
    }

    /** 테마가 바뀌었으면 색만 바꾼다. 아직 저장하지 않은 입력과 고른 탭은 그대로 둔다 */
    private fun updateThemeColorsIfChanged() {
        val isDarkTheme = AppTheme.isDarkShown(this)
        if (!::binding.isInitialized || isDarkTheme == isShownInDarkTheme) return
        isShownInDarkTheme = isDarkTheme
        val themedBinding = ActivitySettingsBinding.inflate(layoutInflater)
        AppTheme.copyThemeColors(themedView = themedBinding.root, shownView = binding.root)
        AppTheme.applyWindowColors(this)
        // 선택 상자는 항목을 다시 채워야 글자색이 바뀐다 (화면에서 고른 값 유지)
        refillSelectBox(binding.spNetworkMode, NETWORK_MODE_OPTIONS)
        refillSelectBox(binding.spLeaveAction, PIP_ON_LEAVE_OPTIONS)
        refillSelectBox(binding.spThemeMode, THEME_MODE_OPTIONS)
        apiKeyStatusColorResId?.let { statusColorResId ->
            binding.tvApiKeyStatus.setTextColor(ContextCompat.getColor(this, statusColorResId))
        }
    }

    private fun <T> refillSelectBox(selectBox: Spinner, options: List<Pair<T, String>>) =
        setupSelectBox(selectBox, options, selectedValueOf(selectBox, options))

    /** 선택 상자에 항목을 채우고 지금 설정값을 고른다. options 는 (저장할 값, 보이는 이름) */
    private fun <T> setupSelectBox(selectBox: Spinner, options: List<Pair<T, String>>, currentValue: T) {
        val optionLabels = options.map { (_, optionLabel) -> optionLabel }
        selectBox.adapter = ArrayAdapter(this, R.layout.item_select_box, optionLabels).apply {
            setDropDownViewResource(R.layout.item_select_option)
        }
        selectBox.setSelection(options.indexOfFirst { (optionValue, _) -> optionValue == currentValue }.coerceAtLeast(0))
    }

    private fun <T> selectedValueOf(selectBox: Spinner, options: List<Pair<T, String>>): T =
        options[selectBox.selectedItemPosition.coerceIn(options.indices)].first

    /** 테마가 바뀌었으면 저장하고 앱 화면(돌아가면 색이 바뀜)과 홈 화면 위젯에 바로 적용 */
    private fun saveThemeMode() {
        val selectedThemeMode = selectedValueOf(binding.spThemeMode, THEME_MODE_OPTIONS)
        if (selectedThemeMode == prefs.themeMode) return
        prefs.themeMode = selectedThemeMode
        AppTheme.apply(selectedThemeMode)
        BridgeWidgetUpdater.refresh(this, isForced = true)
    }

    /** 키 입력란 오른쪽 "연동 테스트" → 키 아래에 결과 표시 */
    private fun setupApiKeyTest() {
        binding.btnTestApiKey.setOnClickListener {
            val typedKey = binding.etSettingsApiKey.text.toString().trim()
            // 입력칸이 비어 있고 기본 키가 있으면, 실제로 쓰는 기본 키를 테스트한다 (이때만 POI 한도 집계)
            val isTestingBuiltInKey = typedKey.isEmpty() && prefs.hasBuiltInTmapKey
            val appKeyToTest = if (isTestingBuiltInKey) prefs.builtInTmapApiKey else typedKey
            if (appKeyToTest.isEmpty()) {
                showApiKeyStatus("키를 입력해 주세요.", R.color.accent_amber)
                return@setOnClickListener
            }
            if (!isTestingBuiltInKey && !isUsableAppKeyText(appKeyToTest)) {
                showApiKeyStatus("✗ 키에 쓸 수 없는 글자(한글·공백 등)가 있습니다. 다시 붙여 넣어 주세요.", R.color.accent_red)
                return@setOnClickListener
            }
            // 기본 키로 테스트하면 장소검색 하루 한도를 검사한다
            if (isTestingBuiltInKey && !allowBuiltInPoiTest()) {
                return@setOnClickListener
            }
            binding.btnTestApiKey.isEnabled = false
            showApiKeyStatus("확인 중...", R.color.text_secondary)

            lifecycleScope.launch {
                val keyCheckResult = withContext(Dispatchers.IO) { TmapPoiSearchClient.checkAppKey(appKeyToTest) }
                binding.btnTestApiKey.isEnabled = true
                when (keyCheckResult) {
                    AppKeyCheckResult.Usable ->
                        showApiKeyStatus("✓ 사용 가능", R.color.accent_green)
                    is AppKeyCheckResult.Rejected -> {
                        val reasonText = when (keyCheckResult.httpCode) {
                            401  -> "등록되지 않았거나 잘못된 키입니다"
                            403  -> "이 키에 장소검색 권한이 없습니다 (SK open API 에서 TMAP 상품 신청 확인)"
                            429  -> "사용량을 초과했습니다"
                            else -> "키를 사용할 수 없습니다"
                        }
                        val serverDetail = keyCheckResult.serverMessage.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                        showApiKeyStatus("✗ $reasonText (HTTP ${keyCheckResult.httpCode})$serverDetail", R.color.accent_red)
                    }
                    is AppKeyCheckResult.Unreachable ->
                        showApiKeyStatus("확인 실패: 인터넷 연결을 확인해 주세요. (${keyCheckResult.reason})", R.color.accent_amber)
                }
                setupBuiltInKeyNotice()
            }
        }

        // App Key 발급 링크: 키가 비어 있을 때만 보이고, 누르면 브라우저로 SK open API 를 연다
        binding.tvTmapKeyIssueLink.setOnClickListener { openTmapKeyIssuePage() }
        updateTmapKeyIssueLinkVisibility()

        // 키를 고치면 이전 테스트 결과는 의미가 없으므로 숨긴다
        binding.etSettingsApiKey.doAfterTextChanged {
            binding.tvApiKeyStatus.visibility = View.GONE
            updateTmapKeyIssueLinkVisibility()
        }
    }

    /** 설정 종류별 탭 (연결 / 안전정보 / 앱 동작 / 로그). 고른 탭의 항목만 보인다 */
    private fun setupSettingsTabs() {
        val settingsSections = listOf(
            "연결"     to binding.sectionConnection,
            "안전정보" to binding.sectionSafety,
            "앱 동작"  to binding.sectionAppBehavior,
            "로그"     to binding.sectionLog
        )
        for ((tabTitle, _) in settingsSections) {
            binding.tabSettings.addTab(binding.tabSettings.newTab().setText(tabTitle))
        }
        binding.tabSettings.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showSettingsSection(settingsSections, tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        showSettingsSection(settingsSections, binding.tabSettings.selectedTabPosition.coerceAtLeast(0))
    }

    private fun showSettingsSection(settingsSections: List<Pair<String, View>>, selectedTabIndex: Int) {
        settingsSections.forEachIndexed { sectionIndex, (_, sectionView) ->
            sectionView.visibility = if (sectionIndex == selectedTabIndex) View.VISIBLE else View.GONE
        }
        // 로그 탭은 켜고 끄면 바로 적용되므로 저장 버튼을 숨긴다
        val isLogTab = settingsSections.getOrNull(selectedTabIndex)?.second == binding.sectionLog
        binding.layoutSaveBar.visibility = if (isLogTab) View.GONE else View.VISIBLE
        binding.svSettings.scrollTo(0, 0)
    }

    /** 입력 문제 안내: 그 입력칸이 있는 "연결" 탭으로 옮기고 입력칸에 커서를 둔다 */
    private fun showInputProblem(problemText: String, problemInput: View) {
        Toast.makeText(this, problemText, Toast.LENGTH_LONG).show()
        binding.tabSettings.getTabAt(CONNECTION_TAB_INDEX)?.select()
        problemInput.requestFocus()
    }

    /** App Key 는 영문·숫자·기호(인쇄 가능한 ASCII)만 (한글·보이지 않는 공백이 섞이면 SDK·연동 테스트가 실패하거나 앱이 죽는다) */
    private fun isUsableAppKeyText(appKeyText: String): Boolean =
        appKeyText.all { keyChar -> keyChar in '!'..'~' }

    /**
     * 기본 키로 장소검색(연동 테스트)을 한 번 써도 되는지 판단한다.
     * @return 진행하면 true, 한도 초과로 막히면 false
     */
    private fun allowBuiltInPoiTest(): Boolean {
        val poiApi = BuiltInKeyUsageGuard.Api.POI_SEARCH
        return when (builtInKeyUsageGuard.recordUseIfAllowed(poiApi)) {
            BuiltInKeyUsageGuard.Decision.ALLOWED -> true
            BuiltInKeyUsageGuard.Decision.WARN_NEAR_LIMIT -> {
                Toast.makeText(
                    this,
                    "기본 키 ${poiApi.label} 사용이 오늘 한도(${poiApi.dailyLimit}건)의 85% 를 넘었습니다.",
                    Toast.LENGTH_LONG
                ).show()
                true
            }
            BuiltInKeyUsageGuard.Decision.BLOCKED_LIMIT_REACHED -> {
                MaterialAlertDialogBuilder(this)
                    .setTitle("기본 키 하루 한도 초과")
                    .setMessage(
                        "기본 키의 오늘 ${poiApi.label} 한도(${poiApi.dailyLimit}건)를 다 썼습니다.\n\n" +
                            "개인 키를 입력하면 이 한도 없이 테스트할 수 있습니다. (한도는 내일 다시 초기화됩니다)"
                    )
                    .setPositiveButton("확인", null)
                    .show()
                showApiKeyStatus("✗ 기본 키 ${poiApi.label} 하루 한도를 다 썼습니다. 개인 키를 입력하세요.", R.color.accent_red)
                false
            }
        }
    }

    /** 내장 기본 키가 있으면, 개인 키는 비워 둬도 된다고 안내한다 */
    private fun setupBuiltInKeyNotice() {
        if (!prefs.hasBuiltInTmapKey) {
            binding.tvBuiltInKeyNotice.visibility = View.GONE
            return
        }
        binding.tvBuiltInKeyNotice.visibility = View.VISIBLE
        val authApi = BuiltInKeyUsageGuard.Api.AUTH
        val poiApi = BuiltInKeyUsageGuard.Api.POI_SEARCH
        binding.tvBuiltInKeyNotice.text =
            "비워 두면 앱에 들어 있는 기본 키로 동작합니다. 한도를 다 쓰면 개인 키를 입력해야 합니다.\n" +
                "오늘 기본 키 사용 — ${authApi.label} ${builtInKeyUsageGuard.usedToday(authApi)}/${authApi.dailyLimit}건, " +
                "${poiApi.label} ${builtInKeyUsageGuard.usedToday(poiApi)}/${poiApi.dailyLimit}건"
    }

    private fun updateTmapKeyIssueLinkVisibility() {
        val isApiKeyEmpty = binding.etSettingsApiKey.text.isNullOrBlank()
        binding.tvTmapKeyIssueLink.visibility = if (isApiKeyEmpty) View.VISIBLE else View.GONE
    }

    private fun openTmapKeyIssuePage() {
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(TMAP_KEY_ISSUE_URL))
        try {
            startActivity(browserIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "브라우저를 열 수 없습니다: $TMAP_KEY_ISSUE_URL", Toast.LENGTH_LONG).show()
        }
    }

    private fun showApiKeyStatus(statusText: String, statusColorResId: Int) {
        apiKeyStatusColorResId = statusColorResId
        binding.tvApiKeyStatus.text = statusText
        binding.tvApiKeyStatus.setTextColor(ContextCompat.getColor(this, statusColorResId))
        binding.tvApiKeyStatus.visibility = View.VISIBLE
    }

    /**
     * "차량 데이터 받기"를 켤 때: 헤드유닛(NEMESIS)에 SafeDriveCarSender 패키지가 꼭 있어야 한다고 안내.
     * 헤드유닛에서 한 번이라도 받은 뒤로는 띄우지 않는다.
     */
    private fun showCarPackageRequiredNotice() {
        MaterialAlertDialogBuilder(this)
            .setTitle("헤드유닛 패키지 설치 필요")
            .setMessage(
                "차량 데이터는 헤드유닛(NEMESIS)에 SafeDriveCarSender 패키지를 반드시 설치해야 받을 수 있습니다.\n\n" +
                    "· 폰을 차량 Wi-Fi(헤드유닛 핫스팟)에 연결해 주세요.\n" +
                    "· 켠 뒤 헤드유닛에서 한 번도 받지 못하면 다음에 앱을 켤 때 자동으로 꺼집니다.\n" +
                    "· 한 번 받고 나면 이 안내는 다시 나오지 않습니다."
            )
            .setPositiveButton("확인", null)
            .setNegativeButton("끄기") { _, _ -> binding.swReceiveCarData.isChecked = false }
            .show()
    }

    private fun setupLogSection() {
        binding.swLogEnabled.isChecked = prefs.logEnabled
        // 로그 기록 여부는 저장 버튼 없이 바로 적용
        binding.swVerboseLog.isChecked = prefs.verboseLogEnabled
        binding.swVerboseLog.isEnabled = prefs.logEnabled
        binding.swVerboseLog.setOnCheckedChangeListener { _, isVerboseLogEnabled ->
            prefs.verboseLogEnabled = isVerboseLogEnabled
            BridgeLog.setVerboseEnabled(isVerboseLogEnabled)
            Toast.makeText(
                this,
                if (isVerboseLogEnabled) "상세 로그를 남깁니다. 확인이 끝나면 꺼 주세요." else "상세 로그를 끕니다.",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.swLogEnabled.setOnCheckedChangeListener { _, isLogEnabled ->
            prefs.logEnabled = isLogEnabled
            BridgeLog.setEnabled(isLogEnabled)
            // 상세 로그는 로그 기록이 켜져 있을 때만 켤 수 있다
            binding.swVerboseLog.isEnabled = isLogEnabled
            Toast.makeText(
                this,
                if (isLogEnabled) "로그 기록을 시작합니다." else "로그 기록을 중지합니다.",
                Toast.LENGTH_SHORT
            ).show()
            refreshLogSize()
        }

        binding.btnExportLog.setOnClickListener {
            if (BridgeLog.totalLogBytes() == 0L) {
                Toast.makeText(this, "저장된 로그가 없습니다. 로그 기록을 켜고 주행해 주세요.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.KOREA).format(Date())
            logFileSaveLauncher.launch("SafeDriveBridge_log_$fileTimestamp.txt")
        }

        binding.btnClearLog.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("로그 삭제")
                .setMessage("지금까지 쌓인 로그를 모두 지웁니다. 되돌릴 수 없습니다.")
                .setPositiveButton("삭제") { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { BridgeLog.clear() }
                        refreshLogSize()
                        Toast.makeText(this@SettingsActivity, "로그를 삭제했습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("취소", null)
                .show()
        }

        refreshLogSize()
    }

    private fun exportLogFile(selectedFileUri: Uri) {
        lifecycleScope.launch {
            val exportedBytes = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(selectedFileUri)?.use { fileOutput ->
                        BridgeLog.exportTo(fileOutput)
                    } ?: -1L
                } catch (_: Exception) {
                    -1L
                }
            }
            val resultMessage = if (exportedBytes >= 0) {
                "로그 파일을 저장했습니다. (${formatLogSize(exportedBytes)})"
            } else {
                "로그 파일 저장에 실패했습니다."
            }
            Toast.makeText(this@SettingsActivity, resultMessage, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshLogSize() {
        lifecycleScope.launch {
            val totalLogBytes = withContext(Dispatchers.IO) { BridgeLog.totalLogBytes() }
            binding.tvLogSize.text = "누적 로그: ${formatLogSize(totalLogBytes)}"
        }
    }

    private fun formatLogSize(logBytes: Long): String = when {
        logBytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", logBytes / (1024.0 * 1024.0))
        else                    -> "${(logBytes + 1023) / 1024} KB"
    }

    companion object {
        /** Tmap App Key 를 발급받는 곳 (SK open API: 회원가입 → 프로젝트 생성 → TMAP 상품 신청 → Key 확인) */
        private const val TMAP_KEY_ISSUE_URL = "https://openapi.sk.com/"
        /** 선택 상자 항목 (저장할 값, 보이는 이름) */
        private val THEME_MODE_OPTIONS = listOf(
            AppThemeMode.DARK   to "어둡게",
            AppThemeMode.LIGHT  to "밝게",
            AppThemeMode.SYSTEM to "휴대폰 설정 따르기 (다크 모드에 맞춤)"
        )
        private val NETWORK_MODE_OPTIONS = listOf(
            BridgeNetworkMode.AUTO    to "자동 (OPTECH 가 있는 네트워크)",
            BridgeNetworkMode.WIFI    to "Wi-Fi · Direct (접속한 네트워크)",
            BridgeNetworkMode.HOTSPOT to "핫스팟 (내 폰이 켠 핫스팟)"
        )
        /** 앱에서 나갈 때 PIP 창으로 바꿀지 (true = PIP 창) */
        private val PIP_ON_LEAVE_OPTIONS = listOf(
            true  to "PIP 창으로 전환 (작은 창)",
            false to "백그라운드로 실행 (화면 없이 송신만)"
        )

        /** App Key·OPTECH IP 입력칸이 있는 탭 */
        private const val CONNECTION_TAB_INDEX = 0
    }
}
