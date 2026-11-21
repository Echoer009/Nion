# Nion 电脑端（nion-daemon）一行安装：Windows。
#
#   irm https://echonion.org/pc/install.ps1 | iex
#
# 可选环境变量：
#   $env:NION_RELAY           自部署服务器地址（默认 https://echonion.org/agent）
#   $env:NION_DAEMON_VERSION  指定版本，例如 1.0.0（默认最新）
#
# 做的事：下载二进制 → 放到 %LOCALAPPDATA%\Nion\bin → 加进用户 PATH → 注册开机自启并启动 → 没配对就显示二维码。
# 兼容 Windows PowerShell 5.1 与 PowerShell 7。

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
# PowerShell 5.1 默认不开 TLS 1.2，GitHub 会拒绝连接
[Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12

$Repo = 'Echoer009/Nion'
$BinDir = Join-Path $env:LOCALAPPDATA 'Nion\bin'
$Exe = Join-Path $BinDir 'nion-daemon.exe'

# 打印错误并结束（用 throw 而不是 exit，避免 iex 时关掉用户的终端窗口）。
function Fail($Message) {
    throw "安装失败：$Message"
}

# 本机对应的发布文件名。只发布 x64，ARM64 Windows 通过系统自带的 x64 仿真运行。
function Get-AssetName {
    if (-not [Environment]::Is64BitOperatingSystem) { Fail '只支持 64 位 Windows' }
    'nion-daemon-windows-x64.exe'
}

# 找到要装的 daemon 发布 tag（daemon-vX.Y.Z）。
function Get-ReleaseTag {
    if ($env:NION_DAEMON_VERSION) { return "daemon-v$($env:NION_DAEMON_VERSION)" }
    $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases?per_page=50" -Headers @{ 'User-Agent' = 'nion-install' }
    $tag = ($releases | Where-Object { $_.tag_name -like 'daemon-v*' } | Select-Object -First 1).tag_name
    if (-not $tag) { Fail '没找到 nion-daemon 的发布版本（GitHub 访问不了时可以稍后重试）' }
    $tag
}

# 下载并校验二进制，替换前先停掉正在运行的旧版本（Windows 不能覆盖运行中的 exe）。
function Install-Binary($Asset, $Tag) {
    $base = "https://github.com/$Repo/releases/download/$Tag"
    $tmp = Join-Path ([IO.Path]::GetTempPath()) ("nion-" + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $tmp | Out-Null
    Write-Host "下载 $Asset（$Tag）…"
    Invoke-WebRequest -Uri "$base/$Asset" -OutFile (Join-Path $tmp $Asset) -UseBasicParsing
    Invoke-WebRequest -Uri "$base/SHA256SUMS" -OutFile (Join-Path $tmp 'SHA256SUMS') -UseBasicParsing
    $line = Get-Content (Join-Path $tmp 'SHA256SUMS') | Where-Object { $_ -match " $([regex]::Escape($Asset))$" }
    $expected = ($line -split ' ')[0]
    $actual = (Get-FileHash -Algorithm SHA256 (Join-Path $tmp $Asset)).Hash.ToLower()
    if ($expected -ne $actual) { Fail '校验不通过，文件可能下载不完整' }

    Get-Process -Name 'nion-daemon' -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Milliseconds 500
    New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
    Move-Item -Force (Join-Path $tmp $Asset) $Exe
    Remove-Item -Recurse -Force $tmp
}

# 把安装目录加进用户 PATH（只加一次），并让当前会话立即可用。
function Add-ToPath {
    $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    $parts = @()
    if ($userPath) { $parts = $userPath -split ';' }
    if ($parts -notcontains $BinDir) {
        [Environment]::SetEnvironmentVariable('Path', (($parts + $BinDir) -join ';').Trim(';'), 'User')
    }
    if (($env:Path -split ';') -notcontains $BinDir) { $env:Path = "$env:Path;$BinDir" }
}

# 安装入口。
function Install-Nion {
    $asset = Get-AssetName
    $tag = Get-ReleaseTag
    Install-Binary $asset $tag
    Add-ToPath
    if ($env:NION_RELAY) {
        & $Exe install --relay $env:NION_RELAY
    } else {
        & $Exe install
    }
    if ($LASTEXITCODE -ne 0) { Fail 'nion-daemon install 没有成功，见上面的输出' }
    & $Exe pair --if-unpaired
}

Install-Nion
