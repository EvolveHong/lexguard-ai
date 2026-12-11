# 用法: . .\scripts\load-env.ps1
$envFile = Join-Path (Split-Path $PSScriptRoot -Parent) ".env"
if (-not (Test-Path $envFile)) {
    Write-Error "未找到 .env 文件: $envFile"
    return
}
Get-Content -Encoding UTF8 $envFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith("#")) {
        $idx = $line.IndexOf("=")
        if ($idx -gt 0) {
            $key = $line.Substring(0, $idx).Trim()
            $val = $line.Substring($idx + 1).Trim()
            [Environment]::SetEnvironmentVariable($key, $val, "Process")
        }
    }
}
Write-Host "已加载 .env 环境变量（DASHSCOPE_BASE_URL=$env:DASHSCOPE_BASE_URL, MYSQL_DB=$env:MYSQL_DB）" -ForegroundColor Green
