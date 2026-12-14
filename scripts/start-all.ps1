param(
    [switch]$Rebuild
)

$root = Split-Path $PSScriptRoot -Parent
$javaExe = "D:\Dev\JDK\jdk-21.0.11\bin\java.exe"
$mvnSettings = "D:\Dev\Maven\apache-maven-3.9.16\conf\settings.xml"
$bizJar = Join-Path $root "lexguard-biz-server\target\lexguard-biz-server-1.0.0-SNAPSHOT.jar"
$ragJar = Join-Path $root "lexguard-rag-server\target\lexguard-rag-server-1.0.0-SNAPSHOT.jar"
$mcpJar = Join-Path $root "lexguard-mcp-server\target\lexguard-mcp-server-1.0.0-SNAPSHOT.jar"
$aiJar  = Join-Path $root "lexguard-ai-server\target\lexguard-ai-server-1.0.0-SNAPSHOT.jar"
$logDir = Join-Path $root "logs"
$pidFile = Join-Path $root ".lexguard-pids.json"

New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Wait-Health([string]$name, [string]$url, [string]$logPath, [int]$maxSec = 40) {
    for ($i = 0; $i -lt $maxSec; $i++) {
        try {
            $null = Invoke-RestMethod -Uri $url -TimeoutSec 2
            Write-Host "      $name 就绪！" -ForegroundColor Green
            return
        } catch {
            Start-Sleep -Seconds 1
        }
    }
    Write-Error "$name 启动超时，请查看 $logPath"
    exit 1
}

Write-Host "[1/6] 检查并拉起 Docker 中间件（Redis / ES+IK / Neo4j / Nacos）..." -ForegroundColor Cyan
docker compose -f (Join-Path $root "docker\docker-compose.yml") up -d | Out-Null

if ($Rebuild -or -not (Test-Path $bizJar) -or -not (Test-Path $ragJar) -or -not (Test-Path $mcpJar) -or -not (Test-Path $aiJar)) {
    Write-Host "[2/6] 正在编译打包 LexGuard AI 全部 5 模块（4 微服务 + common）..." -ForegroundColor Cyan
    Push-Location $root
    mvn -s $mvnSettings -B package "-DskipTests" -q
    $exit = $LASTEXITCODE
    Pop-Location
    if ($exit -ne 0) {
        Write-Error "Maven 打包失败，请检查编译日志。"
        exit 1
    }
} else {
    Write-Host "[2/6] 检测到已有最新 JAR，跳过打包（加 -Rebuild 可强制重编）。" -ForegroundColor Green
}

Write-Host "[3/6] 启动 lexguard-biz-server (8083) 公安基础业务中台..." -ForegroundColor Cyan
$pBiz = Start-Process -FilePath $javaExe -ArgumentList "-jar", $bizJar `
    -WorkingDirectory (Join-Path $root "lexguard-biz-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "biz-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "biz-server.err.log")

Write-Host "[4/6] 启动 lexguard-rag-server (8084) 法律知识库检索服务..." -ForegroundColor Cyan
$pRag = Start-Process -FilePath $javaExe -ArgumentList "-jar", $ragJar `
    -WorkingDirectory (Join-Path $root "lexguard-rag-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "rag-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "rag-server.err.log")

Wait-Health "lexguard-biz-server (8083)" "http://127.0.0.1:8083/api/biz/health" "logs/biz-server.out.log" 45
Wait-Health "lexguard-rag-server (8084)" "http://127.0.0.1:8084/api/rag/health" "logs/rag-server.out.log" 45

Write-Host "[5/6] 启动 lexguard-mcp-server (8082) 纯薄层 MCP 协议网关..." -ForegroundColor Cyan
$pMcp = Start-Process -FilePath $javaExe -ArgumentList "-jar", $mcpJar `
    -WorkingDirectory (Join-Path $root "lexguard-mcp-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "mcp-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "mcp-server.err.log")
Wait-Health "lexguard-mcp-server (8082)" "http://127.0.0.1:8082/api/mcp/health" "logs/mcp-server.out.log" 35

Write-Host "[6/6] 启动 lexguard-ai-server (8081) AI 审讯编排与问答中台..." -ForegroundColor Cyan
$pAi = Start-Process -FilePath $javaExe -ArgumentList "-jar", $aiJar `
    -WorkingDirectory (Join-Path $root "lexguard-ai-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "ai-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "ai-server.err.log")
Wait-Health "lexguard-ai-server (8081)" "http://127.0.0.1:8081/api/health" "logs/ai-server.out.log" 45

@{ bizPid = $pBiz.Id; ragPid = $pRag.Id; mcpPid = $pMcp.Id; aiPid = $pAi.Id } | ConvertTo-Json | Set-Content -Encoding UTF8 $pidFile

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  LexGuard AI 四服务全链路启动成功！" -ForegroundColor Green
Write-Host "  Vue 3 学习工作台  : http://127.0.0.1:8081" -ForegroundColor Yellow
Write-Host "  AI 编排中台 (8081): http://127.0.0.1:8081/api/health"
Write-Host "  MCP 协议网关(8082): http://127.0.0.1:8082/api/mcp/health"
Write-Host "  基础业务中台(8083): http://127.0.0.1:8083/api/biz/health"
Write-Host "  法律知识RAG (8084): http://127.0.0.1:8084/api/rag/health"
Write-Host "  Nacos 控制台      : http://127.0.0.1:8848/nacos  (命名空间: lexguard)"
Write-Host "  Neo4j 浏览器      : http://127.0.0.1:7474       (neo4j / lexguard1234)"
Write-Host "  停止服务命令      : .\scripts\stop-all.ps1"
Write-Host "============================================================" -ForegroundColor Green
