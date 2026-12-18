<#
.SYNOPSIS
    真实 MySQL 集成测试门禁脚本（B14）：跳过即失败。

.DESCRIPTION
    本脚本在仓库根目录执行：
        .\gradlew.bat --offline :adapters:mysql:test :apps:server:test --no-build-cache --rerun-tasks --continue --no-daemon
    并通过环境变量 SF_IT_MYSQL_URL / SF_IT_MYSQL_USER / SF_IT_MYSQL_PASSWORD 把真实 MySQL 连接
    透传给各 IT（@EnabledIfEnvironmentVariable 守卫）。随后扫描：
        adapters/mysql/build/test-results/test/TEST-*IT.xml
        apps/server/build/test-results/test/TEST-*IT.xml
    只要出现以下任一情况即判定失败并以非 0 退出：
      1) Gradle 退出码非 0；
      2) 两个模块均未产出任何 TEST-*IT.xml（IT 未真正执行，例如环境变量丢失导致整类跳过）；
      3) 任一 IT XML 的 skipped > 0（“跳过即失败”，防止 MySQL 未就绪时静默放行）；
      4) 任一 IT XML 的 failures > 0 或 errors > 0。

    全部通过时输出 IT 数量与总测试数并退出 0。

.PARAMETER MysqlUrl
    必填。真实 MySQL JDBC URL，例如：
    jdbc:mysql://127.0.0.1:3306/specferry_it?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC

.PARAMETER MysqlUser
    必填（或由环境变量 SF_IT_MYSQL_USER 提供）。数据库账号，需要可建表/迁移（Flyway）权限。

.PARAMETER MysqlPassword
    必填（或由环境变量 SF_IT_MYSQL_PASSWORD 提供）。建议通过环境变量传入，避免明文落在命令行历史。

.EXAMPLE
    $env:SF_IT_MYSQL_PASSWORD = "******"
    .\scripts\verify-mysql-it.ps1 `
        -MysqlUrl "jdbc:mysql://127.0.0.1:3306/specferry_it?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC" `
        -MysqlUser "specferry"

.EXAMPLE
    .\scripts\verify-mysql-it.ps1 -MysqlUrl "jdbc:mysql://127.0.0.1:3306/specferry_it?serverTimezone=UTC" `
        -MysqlUser "specferry" -MysqlPassword "******"

.NOTES
    CI 用法（GitHub Actions / GitLab CI 等）：
      - 先准备一个可用的 MySQL 8 实例与空库（如 specferry_it），并把连接信息写入受保护的密钥/环境变量；
      - 在 CI 步骤中设置 SF_IT_MYSQL_PASSWORD（以及可选的 SF_IT_MYSQL_USER），然后执行：
            powershell -NoProfile -ExecutionPolicy Bypass -File scripts/verify-mysql-it.ps1 `
                -MysqlUrl "$env:SF_IT_MYSQL_URL" -MysqlUser "$env:SF_IT_MYSQL_USER"
      - 脚本以退出码 0/1 表示通过/失败，可直接作为流水线门禁；
      - --offline 要求 CI 已预热 Gradle 依赖缓存（或预先执行一次在线依赖解析）。
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$MysqlUrl,

    [string]$MysqlUser = $env:SF_IT_MYSQL_USER,

    [string]$MysqlPassword = $env:SF_IT_MYSQL_PASSWORD
)

$ErrorActionPreference = 'Stop'

function Fail-Gate {
    param([string]$Message)
    Write-Host ""
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    exit 1
}

if ([string]::IsNullOrWhiteSpace($MysqlUrl)) {
    Fail-Gate "缺少参数 -MysqlUrl（真实 MySQL JDBC URL 必填）。"
}
if ([string]::IsNullOrWhiteSpace($MysqlUser)) {
    Fail-Gate "缺少数据库账号：请传入 -MysqlUser 或设置环境变量 SF_IT_MYSQL_USER。"
}
if ($null -eq $MysqlPassword) {
    Fail-Gate "缺少数据库密码：请传入 -MysqlPassword 或设置环境变量 SF_IT_MYSQL_PASSWORD（不要写死在脚本里）。"
}

$repoRoot = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repoRoot "gradlew.bat"
if (-not (Test-Path -LiteralPath $gradlew -PathType Leaf)) {
    Fail-Gate "未找到 Gradle Wrapper：$gradlew（请确认脚本位于仓库 scripts/ 目录下）。"
}

# 透传环境变量给 Gradle 测试 JVM（IT 守卫 @EnabledIfEnvironmentVariable("SF_IT_MYSQL_URL") 依赖它）
$env:SF_IT_MYSQL_URL = $MysqlUrl
$env:SF_IT_MYSQL_USER = $MysqlUser
$env:SF_IT_MYSQL_PASSWORD = $MysqlPassword

$resultDirs = @(
    (Join-Path $repoRoot "adapters\mysql\build\test-results\test"),
    (Join-Path $repoRoot "apps\server\build\test-results\test")
)

# 清理历史 IT 结果，避免旧 XML 掩盖本次未执行/编译失败
foreach ($dir in $resultDirs) {
    if (Test-Path -LiteralPath $dir -PathType Container) {
        Get-ChildItem -LiteralPath $dir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match 'It\.xml$' } |
            Remove-Item -Force -ErrorAction SilentlyContinue
    }
}

Write-Host "==> 在仓库根执行真实 MySQL 集成测试：$repoRoot" -ForegroundColor Cyan
Push-Location -LiteralPath $repoRoot
try {
    & $gradlew --offline --max-workers=2 :adapters:mysql:test :apps:server:test --no-build-cache --rerun-tasks --continue --no-daemon
    $gradleExit = $LASTEXITCODE
} finally {
    Pop-Location
}

$itFiles = @()
foreach ($dir in $resultDirs) {
    if (Test-Path -LiteralPath $dir -PathType Container) {
        $itFiles += @(Get-ChildItem -LiteralPath $dir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match 'It\.xml$' })
    }
}

if ($gradleExit -ne 0) {
    Fail-Gate "Gradle 执行失败，退出码=$gradleExit（详见上方 Gradle 输出）。"
}
if ($itFiles.Count -eq 0) {
    Fail-Gate "未找到任何 TEST-*IT.xml：真实 MySQL 集成测试未执行（请检查 SF_IT_MYSQL_* 环境变量与 MySQL 可达性）。"
}

$requiredSuites = @('JdbcRevisionStoreIT', 'JdbcOutboxDispatcherIT', 'AuthFlowIt', 'ChangeApiIt',
    'DocPublishFlowIt', 'EndToEndFlowIt', 'ImportExportApiIt', 'SyncFlowIt')
foreach ($name in $requiredSuites) {
    if (-not ($itFiles | Where-Object { $_.Name -like "*.$name.xml" })) {
        Fail-Gate "缺少 MySQL 集成套件 $name"
    }
}

$totalTests = 0
$totalSkipped = 0
$totalFailures = 0
$totalErrors = 0
$violations = @()

foreach ($file in $itFiles) {
    try {
        [xml]$xml = Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8
        $suite = $xml.testsuite
        if ($null -eq $suite) {
            $violations += "无法解析 testsuite 根节点：$($file.Name)"
            continue
        }
        $tests = [int]$suite.tests
        $skipped = [int]$suite.skipped
        $failures = [int]$suite.failures
        $errors = [int]$suite.errors
        if ($tests -lt 1) { $violations += "$($file.Name) 没有执行用例" }
        $totalTests += $tests
        $totalSkipped += $skipped
        $totalFailures += $failures
        $totalErrors += $errors

        if ($skipped -gt 0) {
            $violations += "$($file.Name): skipped=$skipped（跳过即失败）"
        }
        if ($failures -gt 0) {
            $violations += "$($file.Name): failures=$failures"
        }
        if ($errors -gt 0) {
            $violations += "$($file.Name): errors=$errors"
        }
    } catch {
        $violations += "读取/解析 XML 失败：$($file.Name) - $($_.Exception.Message)"
    }
}

if ($violations.Count -gt 0) {
    Write-Host ""
    Write-Host "[FAIL] 真实 MySQL 集成测试门禁未通过：" -ForegroundColor Red
    foreach ($violation in $violations) {
        Write-Host "  - $violation" -ForegroundColor Red
    }
    Write-Host ("统计：IT 数量={0}，总测试数={1}，skipped={2}，failures={3}，errors={4}" -f `
            $itFiles.Count, $totalTests, $totalSkipped, $totalFailures, $totalErrors)
    exit 1
}

Write-Host ""
Write-Host "[PASS] 真实 MySQL 集成测试全部通过（跳过即失败门禁）" -ForegroundColor Green
Write-Host ("IT 数量：{0}" -f $itFiles.Count)
Write-Host ("总测试数：{0}" -f $totalTests)
exit 0
