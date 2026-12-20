[CmdletBinding()]
param(
    [ValidateSet("status","save","pilot","batch","forget")]
    [string]$Action = "status",
    [switch]$Approved
)
$ErrorActionPreference = "Stop"
$root = Join-Path ([Environment]::GetFolderPath("LocalApplicationData")) "Duzhou\validation"
$file = Join-Path $root "deepseek.dpapi"

if ($env:OS -ne "Windows_NT") { throw "此入口需要 Windows。" }
if ($Action -eq "status") {
    [pscustomobject]@{
        KeyFile = Test-Path -LiteralPath $file -PathType Leaf
        PilotRecord = Test-Path -LiteralPath (Join-Path $root "pilot-01.jsonl")
        BatchRecord = Test-Path -LiteralPath (Join-Path $root "batch-01.jsonl")
    }
    return
}
if ($Action -eq "forget") {
    if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file }
    Write-Output "已清除本机密钥文件。要撤销平台上的 Key，需在 DeepSeek 控制台操作。"
    return
}
if ($Action -eq "save") {
    if (Test-Path -LiteralPath $file) { throw "已有本机密钥。更换前先用 -Action forget 清除本机副本。" }
    $secret = Read-Host "粘贴项目专用的 DeepSeek API Key 后按回车（输入隐藏）" -AsSecureString
    try {
        if ($null -eq $secret -or $secret.Length -lt 16) { throw "密钥为空或过短，未保存。" }
        $sealed = ConvertFrom-SecureString -SecureString $secret
        [void][IO.Directory]::CreateDirectory($root)
        $stream = [IO.File]::Open($file, "CreateNew", "Write", "None")
        try {
            $bytes = [Text.Encoding]::ASCII.GetBytes($sealed)
            $stream.Write($bytes, 0, $bytes.Length)
        } finally { $stream.Dispose() }
    } finally { if ($null -ne $secret) { $secret.Dispose() } }
    Write-Output "已加密保存。未联网，未验证余额或密钥。"
    return
}
if (-not $Approved) { throw "未确认调用范围，已停止。仅在项目本人明确授权本轮和费用后使用 -Approved。" }
if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "本机密钥未配置，未调用。" }
$python = (Get-Command -Name "python.exe" -CommandType Application | Select-Object -First 1).Source
$runner = Join-Path $PSScriptRoot "sample.py"
if (-not (Test-Path -LiteralPath $runner -PathType Leaf)) { throw "缺少运行脚本。" }
$secret = ConvertTo-SecureString -String ([IO.File]::ReadAllText($file))
try {
    $address = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
    try {
        # 只通过子进程标准输入传递，不用命令行参数或持久环境变量。
        $plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($address)
        if ($plain -notmatch '\A[A-Za-z0-9._-]{16,256}\z') { throw "密钥格式异常，未调用。" }
        $plain | & $python -I -B -X utf8 $runner $Action $root
        if ($LASTEXITCODE -ne 0) { throw "验证已停止。检查上方状态，勿自动重复提交。" }
    } finally {
        $plain = $null
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($address)
    }
} finally { $secret.Dispose() }
