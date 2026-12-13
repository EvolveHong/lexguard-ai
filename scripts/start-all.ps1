param(
    [switch]$Rebuild
)

$root = Split-Path $PSScriptRoot -Parent
$javaExe = "D:\Dev\JDK\jdk-21.0.11\bin\java.exe"
$mvnSettings = "D:\Dev\Maven\apache-maven-3.9.16\conf\settings.xml"
$mcpJar = Join-Path $root "lexguard-mcp-server\target\lexguard-mcp-server-1.0.0-SNAPSHOT.jar"
$srvJar = Join-Path $root "lexguard-server\target\lexguard-server-1.0.0-SNAPSHOT.jar"
$logDir = Join-Path $root "logs"
$pidFile = Join-Path $root ".lexguard-pids.json"

New-Item -ItemType Directory -Force -Path $logDir | Out-Null

Write-Host "[1/4] 检查并拉起 Docker 中间件（Redis / ES+IK / Neo4j / Nacos）..." -ForegroundColor Cyan
docker compose -f (Join-Path $root "docker\docker-compose.yml") up -d | Out-Null

if ($Rebuild -or -not (Test-Path $mcpJar) -or -not (Test-Path $srvJar)) {
    Write-Host "[2/4] 正在编译打包 LexGuard AI 全部 4 模块..." -ForegroundColor Cyan
    Push-Location $root
    mvn -s $mvnSettings -B package "-DskipTests" -q
    $exit = $LASTEXITCODE
    Pop-Location
    if ($exit -ne 0) {
        Write-Error "Maven 打包失败，请检查编译日志。"
        exit 1
    }
} else {
    Write-Host "[2/4] 检测到已有最新 JAR，跳过打包（加 -Rebuild 可强制重编）。" -ForegroundColor Green
}

Write-Host "[3/4] 启动 lexguard-mcp-server (8082)..." -ForegroundColor Cyan
$pMcp = Start-Process -FilePath $javaExe -ArgumentList "-jar", $mcpJar `
    -WorkingDirectory (Join-Path $root "lexguard-mcp-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "mcp-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "mcp-server.err.log")

$mcpReady = $false
for ($i = 0; $i -lt 35; $i++) {
    try {
        $null = Invoke-RestMethod -Uri "http://127.0.0.1:8082/api/mcp/health" -TimeoutSec 2
        $mcpReady = $true
        break
    } catch { Start-Sleep -Seconds 1 }
}
if (-not $mcpReady) {
    Write-Error "lexguard-mcp-server (8082) 启动超时，请查看 logs/mcp-server.out.log"
    exit 1
}
Write-Host "      lexguard-mcp-server (8082) 就绪！" -ForegroundColor Green

Write-Host "[4/4] 启动 lexguard-server (8081)..." -ForegroundColor Cyan
$pSrv = Start-Process -FilePath $javaExe -ArgumentList "-jar", $srvJar `
    -WorkingDirectory (Join-Path $root "lexguard-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "lexguard-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "lexguard-server.err.log")

$srvReady = $false
for ($i = 0; $i -lt 40; $i++) {
    try {
        $null = Invoke-RestMethod -Uri "http://127.0.0.1:8081/api/health" -TimeoutSec 2
        $srvReady = $true
        break
    } catch { Start-Sleep -Seconds 1 }
}
if (-not $srvReady) {
    Write-Error "lexguard-server (8081) 启动超时，请查看 logs/lexguard-server.out.log"
    exit 1
}

@{ mcpPid = $pMcp.Id; serverPid = $pSrv.Id } | ConvertTo-Json | Set-Content -Encoding UTF8 $pidFile

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  LexGuard AI 全链路启动成功！" -ForegroundColor Green
Write-Host "  Vue 3 学习工作台 : http://127.0.0.1:8081" -ForegroundColor Yellow
Write-Host "  MCP Server (8082): http://127.0.0.1:8082/api/mcp/health"
Write-Host "  Nacos 控制台     : http://127.0.0.1:8848/nacos  (命名空间: lexguard)"
Write-Host "  Neo4j 浏览器     : http://127.0.0.1:7474       (neo4j / lexguard1234)"
Write-Host "  停止服务命令     : .\scripts\stop-all.ps1"
Write-Host "============================================================" -ForegroundColor Green
