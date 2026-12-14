$root = Split-Path $PSScriptRoot -Parent
$pidFile = Join-Path $root ".lexguard-pids.json"

if (Test-Path $pidFile) {
    $pids = Get-Content -Raw $pidFile | ConvertFrom-Json
    foreach ($id in @($pids.aiPid, $pids.mcpPid, $pids.ragPid, $pids.bizPid, $pids.serverPid)) {
        if ($id) {
            $proc = Get-Process -Id $id -ErrorAction SilentlyContinue
            if ($proc) {
                Stop-Process -Id $id -Force
                Write-Host "已停止进程 PID=$id" -ForegroundColor Yellow
            }
        }
    }
    Remove-Item -Force $pidFile -ErrorAction SilentlyContinue
} else {
    Write-Host "未找到运行记录 .lexguard-pids.json。" -ForegroundColor Gray
}
