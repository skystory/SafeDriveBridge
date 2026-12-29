<#
.SYNOPSIS
  SafeDriveBridge 배포: (버전 올리기) → 테스트·빌드 → git 커밋·푸시 → (GitHub 릴리스에 APK 올리기)

.EXAMPLE
  .\deploy.ps1                                  # 테스트·빌드 후 변경분 커밋·푸시
  .\deploy.ps1 -Message "제한속도 120 오반영 수정"   # 커밋 메시지 지정
  .\deploy.ps1 -Version 1.0.1 -Release           # 버전 1.0.1 로 올리고 릴리스(v1.0.1)에 APK 업로드
  .\deploy.ps1 -SkipBuild                         # 빌드 없이 커밋·푸시만
  .\deploy.ps1 -NoPush                            # 커밋까지만 (푸시·릴리스 안 함)

.NOTES
  - 커밋 작성자는 이 저장소에만 Skystory <skystory@users.noreply.github.com> 로 고정한다. (회사 계정 노출 방지)
  - 릴리스는 GitHub CLI(gh) 가 필요하다: winget install GitHub.cli → gh auth login
  - 프로젝트 경로에 한글이 있으면 Android 빌드가 실패하므로, 빌드할 때만 빈 드라이브 문자로 연결(subst)해서 빌드한다.
  - 실행 정책 때문에 막히면 deploy.bat 를 쓰거나: powershell -ExecutionPolicy Bypass -File .\deploy.ps1
#>
[CmdletBinding()]
param(
    # 새 버전 이름 (예: 1.0.1). 주면 versionName 을 바꾸고 versionCode 를 1 올린다.
    [string]$Version,

    # 커밋 메시지. 없으면 "v{버전} 배포" 또는 "업데이트 {날짜 시각}"
    [string]$Message,

    # GitHub 릴리스(v{버전})를 만들고 APK 를 올린다. 같은 버전 릴리스가 있으면 APK 만 바꾼다.
    [switch]$Release,

    # 테스트·빌드를 건너뛴다 (-Release 와 함께 쓰면 이미 빌드된 APK 를 올린다)
    [switch]$SkipBuild,

    # 단위 테스트만 건너뛴다
    [switch]$SkipTests,

    # 커밋까지만 하고 푸시·릴리스는 하지 않는다
    [switch]$NoPush
)

# 외부 명령(git·gradle·gh)은 종료 코드로 성공 여부를 판단한다.
# (Windows PowerShell 5.1 은 "Stop" 이면 git 이 stderr 로 쓰는 진행 메시지까지 오류로 보고 멈춤)
$ErrorActionPreference = "Continue"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

# ─────────────────────────────────────────────────────────────
# 설정
# ─────────────────────────────────────────────────────────────
$ProjectDir      = $PSScriptRoot
$GitBranch       = "main"
$GitRemoteUrl    = "https://github.com/skystory/SafeDriveBridge.git"
$GitHubRepo      = "skystory/SafeDriveBridge"
$CommitUserName  = "Skystory"
$CommitUserEmail = "skystory@users.noreply.github.com"
$AppGradleFile   = Join-Path $ProjectDir "app\build.gradle.kts"
$ApkRelativePath = "app\build\outputs\apk\debug\app-debug.apk"
$ApkReleaseName  = "SafeDriveBridge-v{0}.apk"
# 이전 릴리스 태그를 못 찾았을 때 릴리스 설명에 넣을 최근 커밋 수
$FallbackChangeLogCount = 20

# 저장소에 절대 올라가면 안 되는 파일 (gitignore 가 빠지거나 바뀌었을 때 대비)
$ForbiddenFilePatterns = @("local.properties", "*.keystore", "*.jks", "*.apk", "*.aab")

# 기능을 없애며 내용만 비워 둔 소스 파일: 이 표시가 들어 있고 작은 파일이면 배포 전에 지운다
$RemovedPlaceholderMarker = "삭제해도 됩니다"
# 이 시간(분)보다 오래된 .git\index.lock 은 이전 작업이 남긴 것으로 보고 지운다 (실행 중인 git 이 없을 때만)
$StaleGitLockMinutes = 5
$SourceDirectory = Join-Path $ProjectDir "app\src"

# ─────────────────────────────────────────────────────────────
# 공통 함수
# ─────────────────────────────────────────────────────────────
function Write-Step([string]$Text)    { Write-Host "`n▶ $Text" -ForegroundColor Cyan }
function Write-Ok([string]$Text)      { Write-Host "  ✔ $Text" -ForegroundColor Green }
function Write-Note([string]$Text)    { Write-Host "  · $Text" -ForegroundColor Gray }
function Stop-Deploy([string]$Text)   { Write-Host "`n✖ $Text" -ForegroundColor Red; exit 1 }

function Invoke-Git {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$GitArguments)
    $gitOutput = & git -C $ProjectDir @GitArguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        Stop-Deploy "git $($GitArguments -join ' ') 실패`n$($gitOutput -join "`n")"
    }
    return $gitOutput
}

# 이번 릴리스 바로 전 릴리스 태그 (예: v1.0.10). 못 찾으면 $null.
# 태그는 GitHub 에서 릴리스를 만들 때 원격에만 생겨 로컬 저장소에는 없다.
# 그래서 먼저 원격 태그를 받아 와야 한다. (안 받으면 이전 태그가 없다고 보고 처음 커밋부터 전부 릴리스 설명에 들어감)
function Get-PreviousReleaseTag([string]$CurrentReleaseTag) {
    & git -C $ProjectDir fetch --quiet --tags origin 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { Write-Note "원격 태그를 받아 오지 못했습니다 (GitHub 최신 릴리스로 찾습니다)" }

    # HEAD 에서 가장 가까운 v* 태그. 이번 태그가 이미 로컬에 있으면(이전 실패 등) 그 앞에서 찾는다
    $nearestReleaseTag = & git -C $ProjectDir describe --tags --abbrev=0 --match "v*" HEAD 2>$null
    if ($LASTEXITCODE -eq 0 -and $nearestReleaseTag -eq $CurrentReleaseTag) {
        $nearestReleaseTag = & git -C $ProjectDir describe --tags --abbrev=0 --match "v*" "$CurrentReleaseTag^" 2>$null
    }
    if ($LASTEXITCODE -eq 0 -and $nearestReleaseTag) { return "$nearestReleaseTag".Trim() }

    # 태그를 못 받았으면 GitHub 최신 릴리스의 태그 하나만 받아 온다
    $latestReleaseTag = & gh release list --repo $GitHubRepo --limit 1 --exclude-drafts --json tagName --jq ".[0].tagName" 2>$null
    if ($LASTEXITCODE -eq 0 -and $latestReleaseTag -and "$latestReleaseTag".Trim() -ne $CurrentReleaseTag) {
        $latestReleaseTag = "$latestReleaseTag".Trim()
        & git -C $ProjectDir fetch --quiet origin "refs/tags/${latestReleaseTag}:refs/tags/${latestReleaseTag}" 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) { return $latestReleaseTag }
    }
    return $null
}

# 이전 git 작업이 비정상으로 끝나(또는 Google Drive 동기화 중 끊겨) 남은 .git\index.lock 정리.
# git 이 하나도 실행 중이 아니고 잠금 파일이 몇 분 넘게 지난 경우에만 지운다.
function Remove-StaleGitLock {
    $gitIndexLockFile = Join-Path $ProjectDir ".git\index.lock"
    if (-not (Test-Path $gitIndexLockFile)) { return }
    $lockAgeMinutes = ((Get-Date) - (Get-Item $gitIndexLockFile).LastWriteTime).TotalMinutes
    $runningGitProcesses = @(Get-Process -Name "git" -ErrorAction SilentlyContinue)
    if ($runningGitProcesses.Count -eq 0 -and $lockAgeMinutes -ge $StaleGitLockMinutes) {
        Remove-Item $gitIndexLockFile -Force
        Write-Note ("이전 git 작업이 남긴 잠금 파일(.git\index.lock, {0:N0}분 전)을 지웠습니다" -f $lockAgeMinutes)
        return
    }
    Stop-Deploy ("git 잠금 파일(.git\index.lock)이 있습니다. 다른 git 작업(Android Studio 등)이 끝난 뒤 다시 실행하세요`n" +
                 "  실행 중인 git 이 없는데도 계속 나오면 지우세요: Remove-Item `"$gitIndexLockFile`"")
}

function Test-CommandExists([string]$CommandName) {
    return [bool](Get-Command $CommandName -ErrorAction SilentlyContinue)
}

function Get-AppVersion {
    $gradleText = Get-Content $AppGradleFile -Raw -Encoding UTF8 -ErrorAction Stop
    $versionNameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
    $versionCodeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
    if (-not $versionNameMatch.Success -or -not $versionCodeMatch.Success) {
        Stop-Deploy "app\build.gradle.kts 에서 versionName / versionCode 를 찾지 못했습니다"
    }
    return [pscustomobject]@{
        Name = $versionNameMatch.Groups[1].Value
        Code = [int]$versionCodeMatch.Groups[1].Value
    }
}

# 마지막 커밋(HEAD)의 app/build.gradle.kts 에 적힌 versionName (읽지 못하면 빈 문자열)
function Get-CommittedVersionName {
    $committedGradleText = (& git -C $ProjectDir show "HEAD:app/build.gradle.kts" 2>$null) -join "`n"
    if ($LASTEXITCODE -ne 0) { return "" }
    $committedVersionMatch = [regex]::Match($committedGradleText, 'versionName\s*=\s*"([^"]+)"')
    if ($committedVersionMatch.Success) { return $committedVersionMatch.Groups[1].Value }
    return ""
}

function Set-AppVersion([string]$NewVersionName, [int]$NewVersionCode) {
    $gradleText = Get-Content $AppGradleFile -Raw -Encoding UTF8 -ErrorAction Stop
    $gradleText = [regex]::Replace($gradleText, 'versionName\s*=\s*"[^"]+"', "versionName = `"$NewVersionName`"")
    $gradleText = [regex]::Replace($gradleText, 'versionCode\s*=\s*\d+', "versionCode = $NewVersionCode")
    # BOM 없는 UTF-8 로 저장 (Gradle 스크립트)
    [System.IO.File]::WriteAllText($AppGradleFile, $gradleText, (New-Object System.Text.UTF8Encoding($false)))
}

# 한글 경로에서는 Android 빌드가 실패하므로 빈 드라이브 문자로 연결해서 빌드 폴더를 돌려준다
function Get-AsciiBuildDirectory {
    if ($ProjectDir -notmatch '[^\x00-\x7F]') {
        return [pscustomobject]@{ Path = $ProjectDir; MappedDrive = $null }
    }
    $usedDriveLetters = (Get-PSDrive -PSProvider FileSystem).Name
    $candidateDriveLetters = @("S", "T", "U", "V", "W", "X", "Y", "Z", "M", "N", "O", "P", "Q", "R")
    $freeDriveLetter = $candidateDriveLetters | Where-Object { $usedDriveLetters -notcontains $_ } | Select-Object -First 1
    if (-not $freeDriveLetter) { Stop-Deploy "빌드용으로 연결할 빈 드라이브 문자가 없습니다" }

    $parentDirectory = Split-Path $ProjectDir -Parent
    $projectFolderName = Split-Path $ProjectDir -Leaf
    & subst "$($freeDriveLetter):" "$parentDirectory" | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Deploy "subst $($freeDriveLetter): 연결에 실패했습니다" }
    Write-Note "한글 경로라 $($freeDriveLetter): 로 연결해서 빌드합니다"
    return [pscustomobject]@{ Path = "$($freeDriveLetter):\$projectFolderName"; MappedDrive = "$($freeDriveLetter):" }
}

# ─────────────────────────────────────────────────────────────
# 0. 사전 확인
# ─────────────────────────────────────────────────────────────
Write-Step "사전 확인"
if (-not (Test-CommandExists "git")) { Stop-Deploy "git 이 설치되어 있지 않습니다 (winget install Git.Git)" }

if (-not (Test-Path (Join-Path $ProjectDir ".git"))) {
    Write-Note "git 저장소가 없어 새로 만듭니다"
    Invoke-Git init -b $GitBranch | Out-Null
}

# 커밋 작성자: 이 저장소에만 개인 GitHub noreply 로 고정
if ((& git -C $ProjectDir config --local user.email) -ne $CommitUserEmail) {
    Invoke-Git config --local user.name $CommitUserName | Out-Null
    Invoke-Git config --local user.email $CommitUserEmail | Out-Null
    Write-Note "이 저장소의 커밋 작성자를 $CommitUserName <$CommitUserEmail> 로 설정했습니다"
}
Write-Ok "커밋 작성자: $(& git -C $ProjectDir config user.name) <$(& git -C $ProjectDir config user.email)>"

$remoteUrl = & git -C $ProjectDir remote get-url origin 2>$null
if (-not $remoteUrl) {
    Invoke-Git remote add origin $GitRemoteUrl | Out-Null
    $remoteUrl = $GitRemoteUrl
}
Write-Ok "원격 저장소: $remoteUrl"

$currentBranch = (& git -C $ProjectDir rev-parse --abbrev-ref HEAD 2>$null)
if ($currentBranch -and $currentBranch -ne "HEAD" -and $currentBranch -ne $GitBranch) {
    Stop-Deploy "현재 브랜치가 '$currentBranch' 입니다. '$GitBranch' 에서 실행해 주세요"
}

if ($Release -and -not $NoPush) {
    if (-not (Test-CommandExists "gh")) {
        Stop-Deploy "릴리스에는 GitHub CLI 가 필요합니다: winget install GitHub.cli → gh auth login"
    }
    & gh auth status 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Deploy "GitHub CLI 로그인이 필요합니다: gh auth login" }
    Write-Ok "GitHub CLI 로그인 확인"
}

# ─────────────────────────────────────────────────────────────
# 1. 버전
# ─────────────────────────────────────────────────────────────
Write-Step "버전"
$appVersion = Get-AppVersion
if ($Version) {
    if ($Version -notmatch '^\d+\.\d+\.\d+$') { Stop-Deploy "버전은 1.0.1 같은 형식이어야 합니다: '$Version'" }
    $currentVersionParts = $appVersion.Name.Split(".") | ForEach-Object { [int]$_ }
    $nextPatchVersion = "{0}.{1}.{2}" -f $currentVersionParts[0], $currentVersionParts[1], ($currentVersionParts[2] + 1)
    # 이전 실행이 버전만 올리고 (빌드 실패 등으로) 커밋 전에 멈췄으면 같은 버전으로 이어서 진행한다
    $committedVersionName = Get-CommittedVersionName
    $isVersionBumpedButNotCommitted = ($Version -eq $appVersion.Name) -and
        ($committedVersionName -ne "") -and ($committedVersionName -ne $appVersion.Name)
    if ($isVersionBumpedButNotCommitted) {
        Write-Note "이전 실행에서 이미 $Version 로 올려 두었고 아직 커밋 전입니다 (커밋된 버전 $committedVersionName) → 그대로 진행"
    } elseif ([version]$Version -le [version]$appVersion.Name) {
        # 같은 버전으로 다시 배포하면 폰에서 어느 APK 인지 구분할 수 없고 덮어쓰기 설치도 안 되므로 막는다
        Stop-Deploy ("현재 버전이 이미 $($appVersion.Name) 입니다. 더 높은 버전을 주세요 (예: -Version $nextPatchVersion)`n" +
                     "  버전을 바꾸지 않고 배포만 하려면 -Version 없이 실행하세요")
    } else {
        $newVersionCode = $appVersion.Code + 1
        Set-AppVersion $Version $newVersionCode
        Write-Ok "$($appVersion.Name) (code $($appVersion.Code)) → $Version (code $newVersionCode)"
        $appVersion = Get-AppVersion
    }
}
Write-Ok "versionName $($appVersion.Name), versionCode $($appVersion.Code)"
$releaseTag = "v$($appVersion.Name)"

# ─────────────────────────────────────────────────────────────
# 2. 정리 (길찾기 제거로 비워 둔 파일)
# ─────────────────────────────────────────────────────────────
$placeholderSourceFiles = Get-ChildItem -Path $SourceDirectory -Recurse -Filter *.kt -File |
    Where-Object { $_.Length -lt 400 -and (Get-Content $_.FullName -Raw -Encoding UTF8) -match $RemovedPlaceholderMarker }
foreach ($placeholderSourceFile in $placeholderSourceFiles) {
    Remove-Item $placeholderSourceFile.FullName
    Write-Note "비어 있던 $($placeholderSourceFile.Name) 를 지웠습니다"
}

# ─────────────────────────────────────────────────────────────
# 3. 테스트 · 빌드
# ─────────────────────────────────────────────────────────────
$apkPath = Join-Path $ProjectDir $ApkRelativePath
if (-not $SkipBuild) {
    Write-Step "테스트 · 빌드"
    if (-not $env:JAVA_HOME) {
        $androidStudioJdk = "C:\Program Files\Android\Android Studio\jbr"
        if (Test-Path $androidStudioJdk) {
            $env:JAVA_HOME = $androidStudioJdk
            Write-Note "JAVA_HOME = $androidStudioJdk"
        }
    }
    # local.properties 는 PC 마다 다르다. (Google Drive 로 동기화되면 다른 PC 의 경로가 들어올 수 있음)
    # 적힌 SDK 경로가 이 PC 에 없으면 이 PC 의 SDK 경로로 다시 쓴다.
    $localPropertiesFile = Join-Path $ProjectDir "local.properties"
    $configuredSdkPath = $null
    if (Test-Path $localPropertiesFile) {
        $sdkDirLine = Select-String -Path $localPropertiesFile -Pattern '^\s*sdk\.dir\s*=\s*(.+)$' | Select-Object -First 1
        if ($sdkDirLine) {
            # local.properties 는 \\ 와 \: 로 이스케이프되어 있다
            $configuredSdkPath = $sdkDirLine.Matches[0].Groups[1].Value.Trim() -replace '\\\\', '\' -replace '\\:', ':'
        }
    }
    if (-not $configuredSdkPath -or -not (Test-Path $configuredSdkPath)) {
        $sdkPathCandidates = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk")) | Where-Object { $_ }
        $thisPcSdkPath = $sdkPathCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
        if (-not $thisPcSdkPath) {
            Stop-Deploy ("이 PC 에서 Android SDK 를 찾지 못했습니다.`n" +
                         "  Android Studio → Settings → Android SDK 의 'Android SDK Location' 경로를 확인한 뒤`n" +
                         "  환경 변수 ANDROID_HOME 에 그 경로를 넣고 다시 실행하세요")
        }
        $escapedSdkPath = $thisPcSdkPath -replace '\\', '\\' -replace ':', '\:'
        "sdk.dir=$escapedSdkPath" | Out-File -Encoding ascii $localPropertiesFile
        if ($configuredSdkPath) { Write-Note "local.properties 의 SDK 경로($configuredSdkPath)가 이 PC 에 없어 바꿨습니다" }
        Write-Note "sdk.dir = $thisPcSdkPath"
    }

    $gradleTasks = if ($SkipTests) { @("assembleDebug") } else { @("testDebugUnitTest", "assembleDebug") }
    $buildDirectory = Get-AsciiBuildDirectory
    try {
        Push-Location $buildDirectory.Path
        & .\gradlew.bat @gradleTasks
        $gradleExitCode = $LASTEXITCODE
    } finally {
        Pop-Location
        if ($buildDirectory.MappedDrive) { & subst $buildDirectory.MappedDrive /D | Out-Null }
    }
    if ($gradleExitCode -ne 0) { Stop-Deploy "테스트 또는 빌드가 실패했습니다 (위 Gradle 로그 확인). 커밋·푸시하지 않았습니다" }
    Write-Ok "빌드 완료: $ApkRelativePath ($([math]::Round((Get-Item $apkPath).Length / 1MB, 1)) MB)"
}

# ─────────────────────────────────────────────────────────────
# 4. 커밋
# ─────────────────────────────────────────────────────────────
Write-Step "커밋"
Remove-StaleGitLock
Invoke-Git add -A | Out-Null

# 올라가면 안 되는 파일이 스테이징됐으면 중단
$stagedFiles = @(Invoke-Git diff --cached --name-only | Where-Object { $_ })
$forbiddenStagedFiles = $stagedFiles | Where-Object {
    $stagedFileName = Split-Path $_ -Leaf
    $ForbiddenFilePatterns | Where-Object { $stagedFileName -like $_ }
}
if ($forbiddenStagedFiles) {
    Invoke-Git reset -q | Out-Null
    Stop-Deploy "올리면 안 되는 파일이 포함되어 중단했습니다 (.gitignore 확인):`n  $($forbiddenStagedFiles -join "`n  ")"
}

if ($stagedFiles.Count -eq 0) {
    Write-Note "바뀐 파일이 없어 커밋하지 않습니다"
} else {
    Write-Note "바뀐 파일 $($stagedFiles.Count)개"
    $stagedFiles | Select-Object -First 15 | ForEach-Object { Write-Note "  $_" }
    if ($stagedFiles.Count -gt 15) { Write-Note "  … 외 $($stagedFiles.Count - 15)개" }

    $commitMessage = if ($Message) { $Message }
                     elseif ($Version) { "$releaseTag 배포" }
                     else { "업데이트 $(Get-Date -Format 'yyyy-MM-dd HH:mm')" }
    # 한글 메시지가 깨지지 않도록 UTF-8 파일로 전달
    $commitMessageFile = Join-Path $env:TEMP "safedrive_commit_message.txt"
    [System.IO.File]::WriteAllText($commitMessageFile, $commitMessage, (New-Object System.Text.UTF8Encoding($false)))
    Invoke-Git commit -q -F $commitMessageFile | Out-Null
    Remove-Item $commitMessageFile -ErrorAction SilentlyContinue
    Write-Ok "커밋: $commitMessage ($(& git -C $ProjectDir rev-parse --short HEAD))"
}

if ($NoPush) {
    Write-Host "`n완료 (푸시·릴리스는 하지 않았습니다)" -ForegroundColor Green
    exit 0
}

# ─────────────────────────────────────────────────────────────
# 5. 푸시
# ─────────────────────────────────────────────────────────────
Write-Step "푸시"
& git -C $ProjectDir push -u origin $GitBranch 2>&1 | ForEach-Object { Write-Note $_ }
if ($LASTEXITCODE -ne 0) {
    Stop-Deploy ("푸시가 거절됐습니다. GitHub 쪽에 더 최신 커밋이 있으면 먼저 받아 주세요:`n" +
                 "  git pull --rebase origin $GitBranch`n그 뒤 다시 .\deploy.ps1 를 실행하세요")
}
Write-Ok "https://github.com/$GitHubRepo"

# ─────────────────────────────────────────────────────────────
# 6. GitHub 릴리스
# ─────────────────────────────────────────────────────────────
if ($Release) {
    Write-Step "GitHub 릴리스 $releaseTag"
    if (-not (Test-Path $apkPath)) { Stop-Deploy "APK 가 없습니다: $ApkRelativePath (-SkipBuild 없이 다시 실행)" }

    $releaseApkPath = Join-Path $env:TEMP ($ApkReleaseName -f $appVersion.Name)
    Copy-Item $apkPath $releaseApkPath -Force
    try {
        & gh release view $releaseTag --repo $GitHubRepo 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) {
            # 같은 버전 릴리스가 이미 있으면 APK 만 바꾼다
            & gh release upload $releaseTag $releaseApkPath --repo $GitHubRepo --clobber
            if ($LASTEXITCODE -ne 0) { Stop-Deploy "릴리스 APK 교체에 실패했습니다" }
            Write-Ok "기존 릴리스의 APK 를 바꿨습니다"
        } else {
            # 바로 전 릴리스 이후 커밋 제목만으로 릴리스 설명을 만든다 (예전 변경 내용이 계속 쌓이지 않게)
            $previousTag = Get-PreviousReleaseTag $releaseTag
            if ($previousTag) {
                Write-Note "변경 내용: $previousTag 이후 커밋"
                $changeLogLines = & git -C $ProjectDir log "$previousTag..HEAD" --pretty="- %s" --no-merges
            } else {
                Write-Note "이전 릴리스 태그를 찾지 못해 최근 커밋 $FallbackChangeLogCount 개만 적습니다"
                $changeLogLines = & git -C $ProjectDir log -n $FallbackChangeLogCount --pretty="- %s" --no-merges
            }
            $changeLog = ($changeLogLines | Where-Object { $_ }) -join "`n"
            if (-not $changeLog) { $changeLog = "- (바뀐 커밋 없음)" }
            $releaseNotes = "SafeDrive Bridge $releaseTag`n`nTmap 안전운전 정보를 OPTECH openpilot 으로 보내는 앱`n`n## 변경 내용`n$changeLog"
            $releaseNotesFile = Join-Path $env:TEMP "safedrive_release_notes.md"
            [System.IO.File]::WriteAllText($releaseNotesFile, $releaseNotes, (New-Object System.Text.UTF8Encoding($false)))

            & gh release create $releaseTag $releaseApkPath --repo $GitHubRepo --target $GitBranch `
                --title "SafeDrive Bridge $releaseTag" --notes-file $releaseNotesFile
            $releaseExitCode = $LASTEXITCODE
            Remove-Item $releaseNotesFile -ErrorAction SilentlyContinue
            if ($releaseExitCode -ne 0) { Stop-Deploy "릴리스 생성에 실패했습니다" }
            Write-Ok "릴리스를 만들었습니다"
        }
    } finally {
        Remove-Item $releaseApkPath -ErrorAction SilentlyContinue
    }
    Write-Ok "https://github.com/$GitHubRepo/releases/tag/$releaseTag"
}

Write-Host "`n배포 완료" -ForegroundColor Green
