# 构建 Windows 安装包（Inno Setup 7）
# 用法（在 yuedu 目录下）：
#   powershell -ExecutionPolicy Bypass -File build_installer.ps1
#
# 前置：
#   1) .venv\Scripts\pyinstaller.exe --noconfirm --clean yuedu.spec   -> dist\阅读器
#   2) .jdk\ 下是 JRE 17（bin\java.exe）
#   3) vendor\unidbg-boot-server-0.0.7.jar 存在
$ErrorActionPreference = 'Stop'
$proj = $PSScriptRoot
Set-Location $proj

$need = @(
    'dist\阅读器\阅读器.exe',
    '.jdk\bin\java.exe',
    'vendor\unidbg-boot-server-0.0.7.jar',
    'assets\reader.ico'
)
foreach ($p in $need) {
    if (-not (Test-Path -LiteralPath (Join-Path $proj $p))) {
        throw "缺少 $p（先运行 pyinstaller yuedu.spec 并准备好 .jdk 与 vendor jar）"
    }
}

$candidates = @(
    (Join-Path $env:LOCALAPPDATA 'Programs\Inno Setup 7\ISCC.exe'),
    'C:\Program Files\Inno Setup 7\ISCC.exe',
    'C:\Program Files (x86)\Inno Setup 7\ISCC.exe',
    (Join-Path $env:LOCALAPPDATA 'Programs\Inno Setup 6\ISCC.exe'),
    'C:\Program Files (x86)\Inno Setup 6\ISCC.exe'
)
$iscc = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $iscc) {
    $cmd = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if ($cmd) { $iscc = $cmd.Source }
}
if (-not $iscc) { throw '找不到 ISCC.exe（Inno Setup 7），请先安装 Inno Setup' }

"使用编译器: $iscc"
& $iscc (Join-Path $proj 'installer.iss')
if ($LASTEXITCODE -ne 0) { throw "ISCC 编译失败（exit=$LASTEXITCODE）" }
Get-ChildItem -LiteralPath (Join-Path $proj 'dist\installer') -Filter '*.exe' |
    ForEach-Object { "输出: $($_.FullName)  ($([math]::Round($_.Length / 1MB, 1)) MB)" }
