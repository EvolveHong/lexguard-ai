param(
    [switch]$Rebuild,
    [switch]$SkipFrontend,
    [switch]$InfraOnly,        # 仅拉起本地 Docker 中间件并校验 Nacos，方便在 IDEA 里打断点单步调试
    [switch]$WithDockerMysql,  # 强制一并拉起 Docker MySQL (3307)；默认若 .env 指向本机 3306 则跳过以省内存
    [switch]$SyncNacos,        # 强制将本地 docs/nacos/*.yaml 覆盖推送到本地 Nacos
    [switch]$LowMem            # 模拟 2核4G 极限内存 JVM 参数；默认本地开发给更宽松的堆内存
)

$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$javaExe = "D:\Dev\JDK\jdk-21.0.11\bin\java.exe"
$mvnSettings = "D:\Dev\Maven\apache-maven-3.9.16\conf\settings.xml"
$bizJar = Join-Path $root "lexguard-biz-server\target\lexguard-biz-server-1.0.0-SNAPSHOT.jar"
$ragJar = Join-Path $root "lexguard-rag-server\target\lexguard-rag-server-1.0.0-SNAPSHOT.jar"
$mcpJar = Join-Path $root "lexguard-mcp-server\target\lexguard-mcp-server-1.0.0-SNAPSHOT.jar"
$aiJar  = Join-Path $root "lexguard-ai-server\target\lexguard-ai-server-1.0.0-SNAPSHOT.jar"
$webDir = Join-Path $root "lexguard-web"
$logDir = Join-Path $root "logs"
$pidFile = Join-Path $root ".lexguard-pids.json"
$envFile = Join-Path $root ".env"
$composeFile = Join-Path $root "docker\docker-compose.yml"

New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Wait-Health([string]$name, [string]$url, [string]$logPath, [int]$maxSec = 60) {
    for ($i = 0; $i -lt $maxSec; $i++) {
        try {
            $null = Invoke-WebRequest -Uri $url -TimeoutSec 2 -UseBasicParsing
            Write-Host "      $name 就绪！" -ForegroundColor Green
            return
        } catch {
            Start-Sleep -Seconds 1
        }
    }
    Write-Error "$name 启动超时，请查看 $logPath"
    exit 1
}

function Sync-LocalNacos([switch]$Force) {
    # 创建命名空间 lexguard（幂等）
    try {
        $null = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:8848/nacos/v1/console/namespaces" `
            -Body @{ customNamespaceId = "lexguard"; namespaceName = "lexguard"; namespaceDesc = "LexGuard Local Dev" } -TimeoutSec 5
    } catch {}

    $needPush = $Force.IsPresent
    if (-not $needPush) {
        try {
            $existing = Invoke-RestMethod -Uri "http://127.0.0.1:8848/nacos/v1/cs/configs?tenant=lexguard&dataId=lexguard-ai-server.yaml&group=LEXGUARD_GROUP" -TimeoutSec 3
            if (-not $existing) { $needPush = $true }
        } catch {
            $needPush = $true
        }
    }
    if (-not $needPush) {
        Write-Host "      本地 Nacos 已有配置，保留当前值（加 -SyncNacos 可强制覆盖同步）。" -ForegroundColor Gray
        return
    }

    $nacosDir = Join-Path $root "docs\nacos"
    foreach ($f in (Get-ChildItem -Path $nacosDir -Filter "*.yaml")) {
        $content = [System.IO.File]::ReadAllText($f.FullName, [System.Text.Encoding]::UTF8)
        $res = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:8848/nacos/v1/cs/configs" -Body @{
            tenant  = "lexguard"
            dataId  = $f.Name
            group   = "LEXGUARD_GROUP"
            type    = "yaml"
            content = $content
        } -TimeoutSec 5
        Write-Host "      Nacos 同步 $($f.Name) -> $res" -ForegroundColor DarkCyan
    }
}

# 读取 .env 中的 MYSQL_PORT 判断本地是否复用本机 MySQL 3306
$mysqlPort = "3306"
if (Test-Path $envFile) {
    foreach ($line in (Get-Content $envFile -Encoding UTF8)) {
        if ($line -match '^\s*MYSQL_PORT\s*=\s*(\d+)') {
            $mysqlPort = $Matches[1]
        }
    }
}
$local3306 = [bool](Get-NetTCPConnection -LocalPort 3306 -State Listen -ErrorAction SilentlyContinue)
$startDockerMysql = $WithDockerMysql.IsPresent -or ($mysqlPort -ne "3306") -or (-not $local3306)

Write-Host "[1/7] 检查 Docker Desktop 并拉起本地中间件..." -ForegroundColor Cyan
$null = docker info --format '{{.ServerVersion}}' 2>$null
if ($LASTEXITCODE -ne 0) {
    Write-Error "Docker Desktop 未启动！请先打开 Docker Desktop 后再运行本脚本。"
    exit 1
}

$composeServices = @("redis", "elasticsearch", "neo4j", "nacos")
if ($startDockerMysql) {
    $composeServices = @("mysql") + $composeServices
    Write-Host "      模式：拉起全部 5 个 Docker 中间件（含 Docker MySQL）" -ForegroundColor DarkCyan
} else {
    Write-Host "      模式：复用本机 MySQL (3306)，仅拉起 Redis / ES+IK / Neo4j / Nacos（加 -WithDockerMysql 可一并启动 Docker MySQL）" -ForegroundColor DarkCyan
}

$composeArgs = @("compose")
if (Test-Path $envFile) { $composeArgs += @("--env-file", $envFile) }
$composeArgs += @("-f", $composeFile, "up", "-d") + $composeServices
& docker @composeArgs
if ($LASTEXITCODE -ne 0) {
    Write-Error "Docker 中间件启动失败，请检查 Docker Desktop 日志。"
    exit 1
}

Wait-Health "Nacos (8848)" "http://127.0.0.1:8848/nacos/v1/console/health/readiness" "docker logs lexguard-nacos" 60
Wait-Health "Elasticsearch (9200)" "http://127.0.0.1:9200/_cluster/health" "docker logs lexguard-es" 75
Sync-LocalNacos -Force:$SyncNacos

if ($InfraOnly) {
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Green
    Write-Host "  本地中间件已全部就绪！现在可直接在 IDEA 中调试 4 个后端服务：" -ForegroundColor Green
    Write-Host "  启动顺序：8083 (Biz) & 8084 (Rag) -> 8082 (Mcp) -> 8081 (Ai)" -ForegroundColor Yellow
    Write-Host "  前端调试：cd lexguard-web ; npm run dev  -> http://127.0.0.1:5173" -ForegroundColor Yellow
    Write-Host "============================================================" -ForegroundColor Green
    exit 0
}

if ($Rebuild -or -not (Test-Path $bizJar) -or -not (Test-Path $ragJar) -or -not (Test-Path $mcpJar) -or -not (Test-Path $aiJar)) {
    Write-Host "[2/7] 正在编译打包 LexGuard AI 后端全部 5 模块（4 微服务 + common）..." -ForegroundColor Cyan
    Push-Location $root
    mvn -s $mvnSettings -B package "-DskipTests" -q
    $exit = $LASTEXITCODE
    Pop-Location
    if ($exit -ne 0) {
        Write-Error "Maven 打包失败，请检查编译日志。"
        exit 1
    }
} else {
    Write-Host "[2/7] 检测到已有后端 JAR，跳过打包（加 -Rebuild 可强制重编）。" -ForegroundColor Green
}

# 本地默认给舒适开发堆内存，加 -LowMem 可在本地复现 2核4G 极限配置
if ($LowMem) {
    $bizJvm = @("-Xms96m", "-Xmx192m", "-XX:MaxMetaspaceSize=144m", "-XX:ReservedCodeCacheSize=48m", "-Xss512k", "-XX:+UseSerialGC")
    $ragJvm = @("-Xms128m", "-Xmx256m", "-XX:MaxMetaspaceSize=144m", "-XX:ReservedCodeCacheSize=48m", "-Xss512k", "-XX:+UseSerialGC")
    $mcpJvm = @("-Xms64m", "-Xmx128m", "-XX:MaxMetaspaceSize=112m", "-XX:ReservedCodeCacheSize=32m", "-Xss512k", "-XX:+UseSerialGC")
    $aiJvm  = @("-Xms128m", "-Xmx256m", "-XX:MaxMetaspaceSize=160m", "-XX:ReservedCodeCacheSize=48m", "-Xss512k", "-XX:+UseSerialGC")
} else {
    $bizJvm = @("-Xms128m", "-Xmx384m")
    $ragJvm = @("-Xms192m", "-Xmx512m")
    $mcpJvm = @("-Xms96m", "-Xmx256m")
    $aiJvm  = @("-Xms192m", "-Xmx512m")
}

Write-Host "[3/7] 启动 lexguard-biz-server (8083) 公安基础业务中台..." -ForegroundColor Cyan
$pBiz = Start-Process -FilePath $javaExe -ArgumentList ($bizJvm + @("-jar", $bizJar)) `
    -WorkingDirectory (Join-Path $root "lexguard-biz-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "biz-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "biz-server.err.log")

Write-Host "[4/7] 启动 lexguard-rag-server (8084) 法律知识库检索服务..." -ForegroundColor Cyan
$pRag = Start-Process -FilePath $javaExe -ArgumentList ($ragJvm + @("-jar", $ragJar)) `
    -WorkingDirectory (Join-Path $root "lexguard-rag-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "rag-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "rag-server.err.log")

Wait-Health "lexguard-biz-server (8083)" "http://127.0.0.1:8083/api/biz/health" "logs/biz-server.out.log" 60
Wait-Health "lexguard-rag-server (8084)" "http://127.0.0.1:8084/api/rag/health" "logs/rag-server.out.log" 60

Write-Host "[5/7] 启动 lexguard-mcp-server (8082) 纯薄层 MCP 协议网关..." -ForegroundColor Cyan
$pMcp = Start-Process -FilePath $javaExe -ArgumentList ($mcpJvm + @("-jar", $mcpJar)) `
    -WorkingDirectory (Join-Path $root "lexguard-mcp-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "mcp-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "mcp-server.err.log")
Wait-Health "lexguard-mcp-server (8082)" "http://127.0.0.1:8082/api/mcp/health" "logs/mcp-server.out.log" 50

Write-Host "[6/7] 启动 lexguard-ai-server (8081) AI 审讯编排与问答中台..." -ForegroundColor Cyan
$pAi = Start-Process -FilePath $javaExe -ArgumentList ($aiJvm + @("-jar", $aiJar)) `
    -WorkingDirectory (Join-Path $root "lexguard-ai-server") -PassThru `
    -RedirectStandardOutput (Join-Path $logDir "ai-server.out.log") `
    -RedirectStandardError (Join-Path $logDir "ai-server.err.log")
Wait-Health "lexguard-ai-server (8081)" "http://127.0.0.1:8081/api/health" "logs/ai-server.out.log" 60

$webPid = $null
if (-not $SkipFrontend) {
    Write-Host "[7/7] 启动 lexguard-web (5173) 独立 Vue 3 + Vite 前端..." -ForegroundColor Cyan
    if (-not (Test-Path (Join-Path $webDir "node_modules"))) {
        Write-Host "      首次启动，正在安装前端依赖（npm cache -> D:\Dev\npm-cache）..." -ForegroundColor Yellow
        Push-Location $webDir
        npm install --cache "D:\Dev\npm-cache"
        $npmExit = $LASTEXITCODE
        Pop-Location
        if ($npmExit -ne 0) {
            Write-Error "前端 npm install 失败，请检查 Node.js/npm 网络环境。"
            exit 1
        }
    }
    $viteBin = Join-Path $webDir "node_modules\vite\bin\vite.js"
    $nodeExe = (Get-Command node).Source
    $pWeb = Start-Process -FilePath $nodeExe -ArgumentList $viteBin `
        -WorkingDirectory $webDir -PassThru `
        -RedirectStandardOutput (Join-Path $logDir "web-vite.out.log") `
        -RedirectStandardError (Join-Path $logDir "web-vite.err.log")
    $webPid = $pWeb.Id
    Wait-Health "lexguard-web (5173)" "http://127.0.0.1:5173/" "logs/web-vite.out.log" 30
} else {
    Write-Host "[7/7] 已跳过前端启动（-SkipFrontend）。" -ForegroundColor Gray
}

@{ bizPid = $pBiz.Id; ragPid = $pRag.Id; mcpPid = $pMcp.Id; aiPid = $pAi.Id; webPid = $webPid } | ConvertTo-Json | Set-Content -Encoding UTF8 $pidFile

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  LexGuard AI 本地前后端分离全链路启动成功！" -ForegroundColor Green
Write-Host "  Vue 3 独立前端    : http://127.0.0.1:5173" -ForegroundColor Yellow
Write-Host "  AI 编排中台 (8081): http://127.0.0.1:8081/api/health"
Write-Host "  MCP 协议网关(8082): http://127.0.0.1:8082/api/mcp/health"
Write-Host "  基础业务中台(8083): http://127.0.0.1:8083/api/biz/health"
Write-Host "  法律知识RAG (8084): http://127.0.0.1:8084/api/rag/health"
Write-Host "  Nacos 控制台      : http://127.0.0.1:8848/nacos  (命名空间: lexguard)"
Write-Host "  Neo4j 浏览器      : http://127.0.0.1:7474       (neo4j / lexguard1234)"
Write-Host "  停止服务命令      : .\scripts\stop-all.ps1"
Write-Host "============================================================" -ForegroundColor Green
