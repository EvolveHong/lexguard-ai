<#
.SYNOPSIS
    LexGuard AI 一键发版与全量数据镜像同步脚本（基于 ~/.ssh/id_ed25519 免密 SSH，绝不硬编码密码）
.DESCRIPTION
    默认模式仅同步代码/前端/Nacos配置（保护线上数据）；
    加上 -SyncData 则将本机全部服务 + 前端 + Nacos 实时配置 + MySQL + ES(含1024维向量) + Neo4j + Redis 1:1 覆写镜像到目标服务器！
.EXAMPLE
    .\scripts\deploy-to-server.ps1                          # 快速发版：编后端4服务 + 编前端 + 同步Nacos配置（不动数据库/ES）
    .\scripts\deploy-to-server.ps1 -SyncData                # 全量镜像同步：代码 + 前端 + Nacos实时配置 + MySQL + ES(含向量) + Neo4j + 清Redis
    .\scripts\deploy-to-server.ps1 -SyncData -SkipBuild     # 跳过编译，直接将最新产物 + 本机全量数据覆写同步到线上
    .\scripts\deploy-to-server.ps1 -DataOnly                # 仅覆写同步本机全量数据(MySQL/ES/Neo4j/Nacos/Redis)并重启4服务
    .\scripts\deploy-to-server.ps1 -FrontendOnly            # 仅更新前端 Vue 3（~5秒，零后端停机）
    .\scripts\deploy-to-server.ps1 -BackendOnly -Modules ai # 仅编译并重启单个微服务（可选: biz,rag,mcp,ai）
    .\scripts\deploy-to-server.ps1 -ConfigOnly              # 仅热推送 docs/nacos/*.yaml（~2秒，零重启）
#>
param(
    [string]$ServerHost = "",
    [string]$ServerUser = "root",
    [string]$Domain = "",
    [switch]$FrontendOnly,
    [switch]$BackendOnly,
    [switch]$ConfigOnly,
    [switch]$SyncData,
    [switch]$DataOnly,
    [string[]]$Modules = @("biz", "rag", "mcp", "ai"),
    [switch]$SkipBuild,
    [switch]$SkipNacos
)

$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$mvnSettings = if ($env:MAVEN_SETTINGS -and (Test-Path $env:MAVEN_SETTINGS)) { $env:MAVEN_SETTINGS } else { "" }
$webDir = Join-Path $root "lexguard-web"
$syncToolSrc = Join-Path $PSScriptRoot "data_sync_tool.py"
$sshOpts = @("-o", "StrictHostKeyChecking=no", "-o", "ConnectTimeout=10")

# ----------------------------------------------------------------------------
# 辅助函数：静默读取本地 .env / 查找本地 mysqldump 与 python
# ----------------------------------------------------------------------------
function Read-DotEnvFile {
    param([string]$Path)
    $map = @{}
    if (-not (Test-Path $Path)) { return $map }
    foreach ($raw in [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)) {
        $line = $raw.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#")) { continue }
        $idx = $line.IndexOf("=")
        if ($idx -lt 1) { continue }
        $k = $line.Substring(0, $idx).Trim()
        $v = $line.Substring($idx + 1).Trim()
        if (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'"))) {
            if ($v.Length -ge 2) { $v = $v.Substring(1, $v.Length - 2) }
        }
        $map[$k] = $v
    }
    return $map
}

function Get-EnvOrDefault {
    param([hashtable]$Map, [string]$Key, [string]$DefaultVal)
    if ($Map.ContainsKey($Key) -and -not [string]::IsNullOrWhiteSpace($Map[$Key])) {
        return $Map[$Key]
    }
    return $DefaultVal
}

function Find-LocalPython {
    foreach ($cmdName in @("python", "python3")) {
        $cmd = Get-Command $cmdName -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -and ($cmd.Source -notmatch "WindowsApps")) {
            return $cmd.Source
        }
    }
    foreach ($cand in @("D:\Dev\Miniconda3\python.exe", "C:\Python312\python.exe", "C:\Python311\python.exe")) {
        if (Test-Path $cand) { return $cand }
    }
    throw "未找到本机 Python 3（用于导出 ES 与 Neo4j），请确保 python 在 PATH 中。"
}

function Find-LocalMysqlDump {
    $cmd = Get-Command mysqldump -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source) { return $cmd.Source }
    $patterns = @(
        "D:\Dev\MySQL\MySQL Server *\bin\mysqldump.exe",
        "C:\Program Files\MySQL\MySQL Server *\bin\mysqldump.exe"
    )
    foreach ($p in $patterns) {
        $found = Get-ChildItem -Path $p -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    return $null
}

function Export-LocalMySql {
    param([hashtable]$EnvMap, [string]$OutFile)
    $mysqlHost = Get-EnvOrDefault $EnvMap "MYSQL_HOST" "127.0.0.1"
    $mysqlPort = Get-EnvOrDefault $EnvMap "MYSQL_PORT" "3306"
    $mysqlDb   = Get-EnvOrDefault $EnvMap "MYSQL_DB"   "lexguard_ai"
    $mysqlUser = Get-EnvOrDefault $EnvMap "MYSQL_USER" "root"
    $mysqlPass = Get-EnvOrDefault $EnvMap "MYSQL_PASS" ""

    $mysqldumpExe = Find-LocalMysqlDump
    if ($mysqldumpExe) {
        $prevPwd = $env:MYSQL_PWD
        try {
            $env:MYSQL_PWD = $mysqlPass
            & $mysqldumpExe `
                "-h" $mysqlHost `
                "-P" $mysqlPort `
                "-u" $mysqlUser `
                "--default-character-set=utf8mb4" `
                "--single-transaction" `
                "--quick" `
                "--add-drop-table" `
                "--routines" `
                "--triggers" `
                "--set-gtid-purged=OFF" `
                "--no-tablespaces" `
                "--column-statistics=0" `
                "--result-file=$OutFile" `
                $mysqlDb
            if ($LASTEXITCODE -ne 0) {
                throw "本机 mysqldump 导出失败（退出码 $LASTEXITCODE），请确认本机 MySQL (${mysqlHost}:${mysqlPort}/${mysqlDb}) 已启动且 .env 密码正确。"
            }
        } finally {
            $env:MYSQL_PWD = $prevPwd
        }
        return
    }

    # 兜底：若未安装本机 mysqldump，则尝试从本地 Docker 容器 lexguard-mysql 导出
    $runningContainer = & docker ps --filter "name=^/lexguard-mysql$" --format "{{.Names}}" 2>$null
    if ($runningContainer -eq "lexguard-mysql") {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = "docker"
        $psi.Arguments = "exec -e MYSQL_PWD lexguard-mysql mysqldump -u$mysqlUser --default-character-set=utf8mb4 --single-transaction --quick --add-drop-table --routines --triggers --set-gtid-purged=OFF --no-tablespaces --column-statistics=0 $mysqlDb"
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.UseShellExecute = $false
        $psi.EnvironmentVariables["MYSQL_PWD"] = $mysqlPass
        $proc = [System.Diagnostics.Process]::Start($psi)
        $fs = [System.IO.File]::Create($OutFile)
        try {
            $proc.StandardOutput.BaseStream.CopyTo($fs)
        } finally {
            $fs.Dispose()
        }
        $errText = $proc.StandardError.ReadToEnd()
        $proc.WaitForExit()
        if ($proc.ExitCode -ne 0) {
            throw "Docker lexguard-mysql 导出失败：$errText"
        }
        return
    }

    throw "未找到本机 mysqldump.exe，且本地容器 lexguard-mysql 未运行，无法导出 MySQL 数据。"
}

$bootEnv = Read-DotEnvFile (Join-Path $root ".env")
if ([string]::IsNullOrWhiteSpace($ServerHost)) {
    $ServerHost = Get-EnvOrDefault $bootEnv "DEPLOY_SERVER_HOST" ""
}
if ([string]::IsNullOrWhiteSpace($Domain)) {
    $Domain = Get-EnvOrDefault $bootEnv "DEPLOY_DOMAIN" ""
}
if ([string]::IsNullOrWhiteSpace($ServerHost)) {
    Write-Error "未指定目标服务器！请传入 -ServerHost <服务器IP> 或在本地 .env 配置 DEPLOY_SERVER_HOST。"
    exit 1
}
$target = "$ServerUser@$ServerHost"

# ----------------------------------------------------------------------------
# 判定本次发版与同步范围
# ----------------------------------------------------------------------------
$doData     = [bool]($SyncData -or $DataOnly)
$doBackend  = (-not $FrontendOnly) -and (-not $ConfigOnly) -and (-not $DataOnly)
$doFrontend = (-not $BackendOnly)  -and (-not $ConfigOnly) -and (-not $DataOnly)
$doNacos    = $ConfigOnly -or ((-not $FrontendOnly) -and (-not $SkipNacos))

$validModules = @("biz", "rag", "mcp", "ai")
$selectedModules = @()
if ($doBackend) {
    foreach ($m in (($Modules -join ",") -split '[,\s]+' | ForEach-Object { $_.Trim().ToLower() } | Where-Object { $_ })) {
        if ($validModules -notcontains $m) {
            Write-Error "无效模块名 '$m'，仅支持：biz, rag, mcp, ai"
            exit 1
        }
        $selectedModules += $m
    }
    if ($selectedModules.Count -eq 0) { $selectedModules = $validModules }
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  LexGuard AI 一键更新与镜像同步 -> $target" -ForegroundColor Cyan
Write-Host "  后端模块: $(if ($doBackend) { $selectedModules -join ', ' } else { '跳过' }) | 前端: $doFrontend | Nacos配置: $doNacos | 全量数据镜像覆写: $doData" -ForegroundColor Yellow
if ($doData) {
    Write-Host "  [镜像模式] 将把本机 MySQL + ES(含1024维向量) + Neo4j + Nacos实时配置 + Redis 完全覆写至线上！" -ForegroundColor Magenta
}
Write-Host "============================================================" -ForegroundColor Cyan

# [1] 检查免密 SSH 连通性
Write-Host "[1/5] 验证免密 SSH 通道 ($target)..." -ForegroundColor Cyan
$sshCheck = & ssh @sshOpts -o BatchMode=yes $target "echo SSH_READY" 2>$null
if ($LASTEXITCODE -ne 0 -or ($sshCheck -notmatch "SSH_READY")) {
    Write-Error "免密 SSH 连接失败！请确认本机 $env:USERPROFILE\.ssh\id_ed25519 公钥已配置在服务器 /root/.ssh/authorized_keys 中。"
    exit 1
}
Write-Host "      SSH 免密通道正常！" -ForegroundColor Green

# [2] 本地编译（严禁在 2C4G 云服务器本机编译）
if (-not $SkipBuild) {
    if ($doBackend) {
        Write-Host "[2/5] 本地编译打包后端模块: $($selectedModules -join ', ')..." -ForegroundColor Cyan
        Push-Location $root
        $mvnArgs = @()
        if (-not [string]::IsNullOrWhiteSpace($mvnSettings)) { $mvnArgs += @("-s", $mvnSettings) }
        if ($selectedModules.Count -eq 4) {
            & mvn @mvnArgs -B package "-DskipTests" -q
        } else {
            $plList = @("lexguard-common") + ($selectedModules | ForEach-Object { "lexguard-$_-server" })
            & mvn @mvnArgs -B package "-DskipTests" -pl ($plList -join ",") -am -q
        }
        $mvnExit = $LASTEXITCODE
        Pop-Location
        if ($mvnExit -ne 0) {
            Write-Error "Maven 编译打包失败，已中止发版。"
            exit 1
        }
        Write-Host "      后端 JAR 打包完成！" -ForegroundColor Green
    }
    if ($doFrontend) {
        Write-Host "[2/5] 本地编译 Vue 3 前端 (npm run build)..." -ForegroundColor Cyan
        Push-Location $webDir
        & npm run build
        $npmExit = $LASTEXITCODE
        Pop-Location
        if ($npmExit -ne 0) {
            Write-Error "前端 npm run build 失败，已中止发版。"
            exit 1
        }
        Write-Host "      前端 dist 编译完成！" -ForegroundColor Green
    }
    if (-not $doBackend -and -not $doFrontend) {
        Write-Host "[2/5] 无需编译代码，跳过构建步骤。" -ForegroundColor Gray
    }
} else {
    Write-Host "[2/5] 已跳过本地编译（-SkipBuild），直接使用现有产物。" -ForegroundColor Gray
}

# [3] 打包本次增量/全量发布包（可选附带本机全量数据快照，绝不打包 .env 密钥文件）
Write-Host "[3/5] 打包上传发布制品$(if ($doData) { '与本机全量数据快照' } else { '' })..." -ForegroundColor Cyan
$tmpDir = Join-Path $env:TEMP ("lexguard-deploy-" + [DateTime]::Now.ToString("yyyyMMdd-HHmmss"))
$tarFile = "$tmpDir.tar.gz"
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

try {
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $tarItems = @()
    $localEnv = Read-DotEnvFile (Join-Path $root ".env")

    if ($doBackend) {
        New-Item -ItemType Directory -Force -Path (Join-Path $tmpDir "jars"), (Join-Path $tmpDir "scripts"), (Join-Path $tmpDir "docker") | Out-Null
        foreach ($m in $selectedModules) {
            $jarSrc = Join-Path $root "lexguard-$m-server\target\lexguard-$m-server-1.0.0-SNAPSHOT.jar"
            if (-not (Test-Path $jarSrc)) { throw "未找到产物：$jarSrc" }
            Copy-Item $jarSrc (Join-Path $tmpDir "jars\")
        }
        foreach ($sh in @("start-linux-2c4g.sh", "stop-linux.sh")) {
            $shSrc = Join-Path $root "scripts\$sh"
            $shTxt = [System.IO.File]::ReadAllText($shSrc, [System.Text.Encoding]::UTF8).Replace("`r`n", "`n")
            [System.IO.File]::WriteAllText((Join-Path $tmpDir "scripts\$sh"), $shTxt, $utf8NoBom)
        }
        Copy-Item (Join-Path $root "docker\docker-compose.yml") (Join-Path $tmpDir "docker\")
        $tarItems += @("jars", "scripts", "docker")
    }

    if ($doFrontend) {
        $distDir = Join-Path $webDir "dist"
        if (-not (Test-Path (Join-Path $distDir "index.html"))) { throw "未找到前端构建产物 $distDir" }
        New-Item -ItemType Directory -Force -Path (Join-Path $tmpDir "web_dist") | Out-Null
        Copy-Item -Recurse (Join-Path $distDir "*") (Join-Path $tmpDir "web_dist\")
        $tarItems += @("web_dist")
    }

    if ($doNacos) {
        $nacosStage = Join-Path $tmpDir "nacos"
        New-Item -ItemType Directory -Force -Path $nacosStage | Out-Null
        # 先拷贝仓库 docs/nacos/*.yaml 作为基线
        foreach ($yf in (Get-ChildItem -Path (Join-Path $root "docs\nacos\*.yaml"))) {
            $yTxt = [System.IO.File]::ReadAllText($yf.FullName, [System.Text.Encoding]::UTF8).Replace("`r`n", "`n")
            [System.IO.File]::WriteAllText((Join-Path $nacosStage $yf.Name), $yTxt, $utf8NoBom)
        }
        # 全量数据同步模式下，优先从本机实时 Nacos 拉取最新配置覆盖（确保控制台手改项 100% 同步）
        if ($doData) {
            $nacosAddr = Get-EnvOrDefault $localEnv "NACOS_ADDR" "127.0.0.1:8848"
            $nacosNs   = Get-EnvOrDefault $localEnv "NACOS_NAMESPACE" "lexguard"
            try {
                $nacosUrl = "http://${nacosAddr}/nacos/v1/cs/configs?search=accurate&dataId=&group=&tenant=${nacosNs}&pageNo=1&pageSize=100"
                $nacosResp = Invoke-RestMethod -Uri $nacosUrl -TimeoutSec 5
                $liveCount = 0
                if ($nacosResp -and $nacosResp.pageItems) {
                    foreach ($item in $nacosResp.pageItems) {
                        if ($item.dataId -and ($item.dataId -match '\.ya?ml$') -and ($null -ne $item.content)) {
                            $liveTxt = ([string]$item.content).Replace("`r`n", "`n")
                            [System.IO.File]::WriteAllText((Join-Path $nacosStage $item.dataId), $liveTxt, $utf8NoBom)
                            $liveCount++
                        }
                    }
                }
                if ($liveCount -gt 0) {
                    Write-Host "      [Nacos] 已抓取本机 Nacos (${nacosNs}) 实时配置 ${liveCount} 份！" -ForegroundColor Green
                } else {
                    Write-Host "      [Nacos] 本机 Nacos 未返回配置项，回退使用 docs/nacos/*.yaml。" -ForegroundColor Yellow
                }
            } catch {
                Write-Host "      [Nacos] 本机 Nacos 不可达，回退使用 docs/nacos/*.yaml。" -ForegroundColor Yellow
            }
        }
        $tarItems += @("nacos")
    }

    if ($doData) {
        if (-not (Test-Path $syncToolSrc)) { throw "未找到数据同步脚本：$syncToolSrc" }
        $dataStage = Join-Path $tmpDir "data"
        New-Item -ItemType Directory -Force -Path $dataStage | Out-Null

        # 附带 LF 规范化后的 Python 逻辑导入工具
        $pyTxt = [System.IO.File]::ReadAllText($syncToolSrc, [System.Text.Encoding]::UTF8).Replace("`r`n", "`n")
        [System.IO.File]::WriteAllText((Join-Path $dataStage "data_sync_tool.py"), $pyTxt, $utf8NoBom)

        # 1) 导出本机 MySQL
        Write-Host "      [Data 1/3] 导出本机 MySQL 全库..." -ForegroundColor DarkCyan
        $mysqlDumpFile = Join-Path $dataStage "mysql_dump.sql"
        Export-LocalMySql -EnvMap $localEnv -OutFile $mysqlDumpFile
        $sqlKB = [math]::Round((Get-Item $mysqlDumpFile).Length / 1KB, 1)
        if ($sqlKB -lt 1) { throw "MySQL 导出文件异常过小 (${sqlKB} KB)，已中止。" }
        Write-Host "                 MySQL 导出完成 (${sqlKB} KB)" -ForegroundColor Green

        # 2) 导出本机 Elasticsearch (lg_* 含 mapping + 1024 维向量)
        $pythonExe = Find-LocalPython
        $esUri = Get-EnvOrDefault $localEnv "ES_URI" "http://127.0.0.1:9200"
        $esDumpFile = Join-Path $dataStage "es_dump.json.gz"
        Write-Host "      [Data 2/3] 导出本机 Elasticsearch (${esUri}, 含 1024 维向量)..." -ForegroundColor DarkCyan
        & $pythonExe $syncToolSrc export-es --es-url $esUri --prefix "lg_" --out $esDumpFile
        if ($LASTEXITCODE -ne 0) { throw "本机 Elasticsearch 导出失败，请确认本机 ES 已启动。" }

        # 3) 导出本机 Neo4j 图谱
        $neo4jHost = "127.0.0.1"
        $neo4jBolt = Get-EnvOrDefault $localEnv "NEO4J_URI" "bolt://127.0.0.1:7687"
        if ($neo4jBolt -match '^bolt(?:\+s)?://([^:/]+)') { $neo4jHost = $Matches[1] }
        $neo4jHttp = Get-EnvOrDefault $localEnv "NEO4J_HTTP_URI" "http://${neo4jHost}:7474"
        $neo4jUser = Get-EnvOrDefault $localEnv "NEO4J_USER" "neo4j"
        $neo4jPass = Get-EnvOrDefault $localEnv "NEO4J_PASS" "lexguard1234"
        $neo4jDumpFile = Join-Path $dataStage "neo4j_dump.json.gz"
        Write-Host "      [Data 3/3] 导出本机 Neo4j 图谱 (${neo4jHttp})..." -ForegroundColor DarkCyan
        & $pythonExe $syncToolSrc export-neo4j --neo4j-url $neo4jHttp --user $neo4jUser --password $neo4jPass --out $neo4jDumpFile
        if ($LASTEXITCODE -ne 0) { throw "本机 Neo4j 导出失败，请确认本机 Neo4j 已启动。" }

        $tarItems += @("data")
    }

    if ($tarItems.Count -eq 0) {
        throw "没有任何需要同步的内容，请检查参数组合。"
    }

    # 将远端部署脚本直接写入临时包内的 run_deploy.sh（彻底规避 ssh stdin 被子命令抢占的问题）
    $modArg  = if ($doBackend)  { ($selectedModules -join ",") } else { "" }
    $feArg   = if ($doFrontend) { "1" } else { "0" }
    $ncArg   = if ($doNacos)    { "1" } else { "0" }
    $dataArg = if ($doData)     { "1" } else { "0" }

    $remoteDeploy = @'
#!/usr/bin/env bash
set -euo pipefail
SERVER_IP="__SERVER_IP__"
DOMAIN="__DOMAIN__"
if [[ -n "${DOMAIN}" ]]; then
  APEX_DOMAIN="${DOMAIN#www.}"
  if [[ "${APEX_DOMAIN}" != "${DOMAIN}" ]]; then
    CORS_ORIGINS="https://${DOMAIN},https://${APEX_DOMAIN},http://${DOMAIN},http://${APEX_DOMAIN},http://${SERVER_IP},http://127.0.0.1:5173,http://localhost:5173"
  else
    CORS_ORIGINS="https://${DOMAIN},http://${DOMAIN},http://${SERVER_IP},http://127.0.0.1:5173,http://localhost:5173"
  fi
else
  CORS_ORIGINS="http://${SERVER_IP},https://${SERVER_IP},http://127.0.0.1:5173,http://localhost:5173"
fi

MODULES="__MODULES__"
DO_FE="__DO_FE__"
DO_NACOS="__DO_NACOS__"
DO_DATA="__DO_DATA__"
APP_DIR="/opt/lexguard/app"
LOG_DIR="${APP_DIR}/logs"
PID_FILE="${APP_DIR}/.lexguard-linux-pids"
STAGE="/tmp/lexguard-update-stage"
cleanup_remote_tmp() {
  rm -rf "${STAGE}" /tmp/lexguard-update.tar.gz
}
trap cleanup_remote_tmp EXIT INT TERM

mkdir -p "${LOG_DIR}" "${APP_DIR}/jars" "${APP_DIR}/scripts" "${APP_DIR}/docker" "${APP_DIR}/docs/nacos"

# 静默加载远端 .env（避免特殊字符被 shell 二次解析）
load_env_file() {
  local envf="$1"
  [[ -f "${envf}" ]] || return 0
  while IFS= read -r raw || [[ -n "${raw}" ]]; do
    raw="${raw%$'\r'}"
    [[ -z "${raw//[[:space:]]/}" || "${raw}" =~ ^[[:space:]]*# ]] && continue
    [[ "${raw}" != *=* ]] && continue
    local k="${raw%%=*}"
    local v="${raw#*=}"
    k="${k#"${k%%[![:space:]]*}"}"; k="${k%"${k##*[![:space:]]}"}"
    v="${v#"${v%%[![:space:]]*}"}"; v="${v%"${v##*[![:space:]]}"}"
    if [[ "${v}" == \"*\" && "${v}" == *\" && ${#v} -ge 2 ]]; then v="${v:1:${#v}-2}"; fi
    if [[ "${v}" == \'*\' && "${v}" == *\' && ${#v} -ge 2 ]]; then v="${v:1:${#v}-2}"; fi
    export "${k}=${v}"
  done < "${envf}"
}

wait_container_healthy() {
  local container="$1" max_sec="${2:-120}"
  for ((i=1; i<=max_sec; i+=2)); do
    local st
    st=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "${container}" 2>/dev/null || echo "missing")
    if [[ "${st}" == "healthy" || "${st}" == "running" ]]; then
      if [[ "${st}" == "healthy" ]]; then return 0; fi
      local has_hc
      has_hc=$(docker inspect -f '{{if .State.Health}}yes{{else}}no{{end}}' "${container}" 2>/dev/null || echo "no")
      [[ "${has_hc}" == "no" ]] && return 0
    fi
    sleep 2
  done
  echo "[ERROR] 远端容器 ${container} 未就绪，请检查 docker logs ${container}" >&2
  exit 1
}

stop_one() {
  local mod="$1"
  if [[ -f "${PID_FILE}" ]]; then
    local old_pid
    old_pid=$(grep "^${mod}=" "${PID_FILE}" | cut -d= -f2 || true)
    if [[ -n "${old_pid:-}" ]] && kill -0 "${old_pid}" 2>/dev/null; then
      kill "${old_pid}" 2>/dev/null || true
      sleep 1
      kill -0 "${old_pid}" 2>/dev/null && kill -9 "${old_pid}" 2>/dev/null || true
    fi
    sed -i "/^${mod}=/d" "${PID_FILE}"
  fi
  pkill -f "lexguard-${mod}-server-1.0.0-SNAPSHOT.jar" 2>/dev/null || true
}

wait_http() {
  local name="$1" url="$2" logp="$3" max="${4:-90}"
  for ((i=1; i<=max; i++)); do
    if curl -sf "${url}" >/dev/null 2>&1; then
      echo "     ${name} 就绪！"
      return 0
    fi
    sleep 1
  done
  echo "[ERROR] ${name} 启动超时，最近日志：" >&2
  tail -n 30 "${logp}" >&2 || true
  exit 1
}

restart_one() {
  local mod="$1" port="$2" health="$3" jvm="$4"
  local jar="${APP_DIR}/jars/lexguard-${mod}-server-1.0.0-SNAPSHOT.jar"
  local logp="${LOG_DIR}/${mod}-server.out.log"

  if [[ ! -f "${jar}" ]]; then
    echo "[ERROR] 未找到远端 JAR: ${jar}" >&2
    exit 1
  fi
  echo "  -> 启动/重启 lexguard-${mod}-server (${port})..."
  stop_one "${mod}"
  sleep 1

  cd "${APP_DIR}"
  # shellcheck disable=SC2086
  nohup java ${jvm} -jar "${jar}" --server.address=127.0.0.1 > "${logp}" 2>&1 < /dev/null &
  local new_pid=$!
  echo "${mod}=${new_pid}" >> "${PID_FILE}"
  wait_http "lexguard-${mod}-server (${port})" "${health}" "${logp}" 90
}

# 0. 全量数据镜像覆写（先停全部 Java 服务，再无损覆盖 MySQL / ES / Neo4j / Redis）
if [[ "${DO_DATA}" == "1" && -d "${STAGE}/data" ]]; then
  echo "  -> [镜像覆写] 停止全部 4 个 Java 微服务以保证数据一致性与内存余量..."
  for m in ai mcp rag biz; do
    stop_one "${m}"
  done
  sleep 2

  load_env_file "${APP_DIR}/.env"
  MYSQL_DB="${MYSQL_DB:-lexguard_ai}"
  MYSQL_PASS="${MYSQL_PASS:-LexGuard1234.}"
  NEO4J_USER="${NEO4J_USER:-neo4j}"
  NEO4J_PASS="${NEO4J_PASS:-lexguard1234}"

  for c in lexguard-mysql lexguard-redis lexguard-nacos lexguard-es lexguard-neo4j; do
    wait_container_healthy "${c}" 120
  done

  echo "  -> [镜像覆写 1/4] 清空重建并导入远端 MySQL (${MYSQL_DB})..."
  docker exec -e MYSQL_PWD="${MYSQL_PASS}" lexguard-mysql \
    mysql -uroot --default-character-set=utf8mb4 \
    -e "DROP DATABASE IF EXISTS \`${MYSQL_DB}\`; CREATE DATABASE \`${MYSQL_DB}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;" < /dev/null
  docker exec -i -e MYSQL_PWD="${MYSQL_PASS}" lexguard-mysql \
    mysql -uroot --default-character-set=utf8mb4 "${MYSQL_DB}" < "${STAGE}/data/mysql_dump.sql"
  echo "     MySQL 覆写完成，核心表精确行数："
  docker exec -e MYSQL_PWD="${MYSQL_PASS}" lexguard-mysql \
    mysql -uroot -N "${MYSQL_DB}" \
    -e "SELECT CONCAT('       lg_law_doc: ', (SELECT COUNT(*) FROM lg_law_doc), ', lg_law_parent: ', (SELECT COUNT(*) FROM lg_law_parent), ', lg_inquest_info: ', (SELECT COUNT(*) FROM lg_inquest_info));" < /dev/null || true

  echo "  -> [镜像覆写 2/4] 覆写远端 Elasticsearch (lg_* 含 1024 维向量)..."
  python3 "${STAGE}/data/data_sync_tool.py" import-es \
    --es-url "http://127.0.0.1:9200" \
    --prefix "lg_" \
    --in "${STAGE}/data/es_dump.json.gz"

  echo "  -> [镜像覆写 3/4] 覆写远端 Neo4j 知识图谱..."
  python3 "${STAGE}/data/data_sync_tool.py" import-neo4j \
    --neo4j-url "http://127.0.0.1:7474" \
    --user "${NEO4J_USER}" \
    --password "${NEO4J_PASS}" \
    --in "${STAGE}/data/neo4j_dump.json.gz"

  echo "  -> [镜像覆写 4/4] 清空远端 Redis 缓存 (FLUSHDB)..."
  docker exec lexguard-redis redis-cli FLUSHDB < /dev/null >/dev/null
  echo "     Redis 缓存已清空！"
fi

# 1. 热推送 Nacos 配置（自动确保 lexguard 命名空间存在 + 适配线上 CORS）
if [[ "${DO_NACOS}" == "1" && -d "${STAGE}/nacos" ]]; then
  echo "  -> 推送 Nacos 配置（命名空间 lexguard / LEXGUARD_GROUP）..."
  ns_list=$(curl -sf "http://127.0.0.1:8848/nacos/v1/console/namespaces" || true)
  if ! echo "${ns_list}" | grep -q '"namespace":"lexguard"'; then
    echo "     自动创建 Nacos 命名空间 lexguard..."
    curl -sf -X POST "http://127.0.0.1:8848/nacos/v1/console/namespaces" \
      --data-urlencode "customNamespaceId=lexguard" \
      --data-urlencode "namespaceName=lexguard" \
      --data-urlencode "namespaceDesc=LexGuard AI" >/dev/null || true
  fi
  cp -a "${STAGE}/nacos/." "${APP_DIR}/docs/nacos/"
  for f in "${APP_DIR}/docs/nacos/"*.yaml; do
    [[ -f "$f" ]] || continue
    data_id=$(basename "$f")
    sed -i -E "s|^([[:space:]]*allowed-origins:[[:space:]]*).*$|\1${CORS_ORIGINS}|g" "$f"
    res=$(curl -sf -X POST "http://127.0.0.1:8848/nacos/v1/cs/configs" \
      --data-urlencode "tenant=lexguard" \
      --data-urlencode "dataId=${data_id}" \
      --data-urlencode "group=LEXGUARD_GROUP" \
      --data-urlencode "type=yaml" \
      --data-urlencode "content@${f}")
    echo "     Nacos ${data_id} -> ${res}"
  done
fi

# 2. 更新前端 Vue 3 静态产物（零停机原子切换）
if [[ "${DO_FE}" == "1" && -d "${STAGE}/web_dist" ]]; then
  echo "  -> 更新前端静态文件 /var/www/lexguard 并重载 Nginx..."
  rm -rf /var/www/lexguard.new
  mkdir -p /var/www/lexguard.new
  cp -a "${STAGE}/web_dist/." /var/www/lexguard.new/
  rm -rf /var/www/lexguard.old
  [[ -d /var/www/lexguard ]] && mv /var/www/lexguard /var/www/lexguard.old
  mv /var/www/lexguard.new /var/www/lexguard
  rm -rf /var/www/lexguard.old
  nginx -t >/dev/null
  if systemctl is-active --quiet nginx; then
    systemctl reload nginx
  else
    systemctl enable --now nginx
  fi
  echo "     前端静态资源已生效！"
fi

# 3. 更新后端 JAR 并按依赖拓扑错峰启动/重启
if [[ -n "${MODULES}" && -d "${STAGE}/jars" ]]; then
  cp -a "${STAGE}/jars/." "${APP_DIR}/jars/"
  cp -a "${STAGE}/scripts/." "${APP_DIR}/scripts/"
  cp -a "${STAGE}/docker/docker-compose.yml" "${APP_DIR}/docker/docker-compose.yml"
  chmod +x "${APP_DIR}/scripts/"*.sh
fi

RESTART_MODULES="${MODULES}"
if [[ "${DO_DATA}" == "1" ]]; then
  RESTART_MODULES="biz,rag,mcp,ai"
fi

if [[ -n "${RESTART_MODULES}" ]]; then
  IFS=',' read -ra ARR <<< "${RESTART_MODULES}"
  has_mod() { for x in "${ARR[@]}"; do [[ "$x" == "$1" ]] && return 0; done; return 1; }

  has_mod biz && restart_one "biz" "8083" "http://127.0.0.1:8083/api/biz/health" "-Xms96m -Xmx192m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
  has_mod rag && restart_one "rag" "8084" "http://127.0.0.1:8084/api/rag/health" "-Xms128m -Xmx256m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
  has_mod mcp && restart_one "mcp" "8082" "http://127.0.0.1:8082/api/mcp/health" "-Xms64m -Xmx128m -XX:MaxMetaspaceSize=112m -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+UseSerialGC"
  has_mod ai  && restart_one "ai"  "8081" "http://127.0.0.1:8081/api/health"     "-Xms128m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
fi

fmt_json() {
  if command -v jq >/dev/null 2>&1; then jq -c "$1"; else cat; fi
}

echo "=== 发版后全链路健康核验 ==="
echo -n "  Nginx 前端 /     : HTTP "; curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1/
echo -n "  AI  (8081)       : "; curl -sf http://127.0.0.1/api/health | fmt_json '{code, status: .data.status}'
echo -n "  BIZ (8083)       : "; curl -sf http://127.0.0.1/api/biz/health | fmt_json '{code, status: .data.status}'
echo -n "  RAG (8084)       : "; curl -sf http://127.0.0.1/api/rag/health | fmt_json '{code, status: .data.status}'
echo -n "  MCP (8082)       : "; curl -sf http://127.0.0.1:8082/api/mcp/health | fmt_json '{code, tools: (.data.tools | length)}'
echo "=== 服务器当前内存概览 ==="
free -h
'@
    $remoteDeploy = $remoteDeploy.Replace("__SERVER_IP__", $ServerHost)
    $remoteDeploy = $remoteDeploy.Replace("__DOMAIN__", $Domain)
    $remoteDeploy = $remoteDeploy.Replace("__MODULES__", $modArg)
    $remoteDeploy = $remoteDeploy.Replace("__DO_FE__", $feArg)
    $remoteDeploy = $remoteDeploy.Replace("__DO_NACOS__", $ncArg)
    $remoteDeploy = $remoteDeploy.Replace("__DO_DATA__", $dataArg)
    $remoteDeploy = $remoteDeploy.Replace("`r`n", "`n")
    [System.IO.File]::WriteAllText((Join-Path $tmpDir "run_deploy.sh"), $remoteDeploy, $utf8NoBom)
    $tarItems += @("run_deploy.sh")

    Push-Location $tmpDir
    & tar -czf $tarFile @tarItems
    $tarExit = $LASTEXITCODE
    Pop-Location
    if ($tarExit -ne 0) { throw "tar 打包失败" }

    $sizeMB = [math]::Round((Get-Item $tarFile).Length / 1MB, 2)
    Write-Host "      正在上传发布包 ($sizeMB MB) 到 $target ..." -ForegroundColor DarkCyan
    & scp @sshOpts $tarFile "${target}:/tmp/lexguard-update.tar.gz"
    if ($LASTEXITCODE -ne 0) {
        & ssh @sshOpts $target "rm -f /tmp/lexguard-update.tar.gz" 2>$null
        throw "SCP 上传失败（已清理远端残留临时包）"
    }
} finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmpDir
    Remove-Item -Force -ErrorAction SilentlyContinue $tarFile
}

# [4] 远端解压并独立执行 run_deploy.sh（不走 stdin 管道，永不被子命令截断）
Write-Host "[4/5] 远端应用更新$(if ($doData) { '与全量数据覆写' } else { '' })并执行健康检查..." -ForegroundColor Cyan
& ssh @sshOpts $target "rm -rf /tmp/lexguard-update-stage && mkdir -p /tmp/lexguard-update-stage && tar -xzf /tmp/lexguard-update.tar.gz -C /tmp/lexguard-update-stage && rm -f /tmp/lexguard-update.tar.gz && bash /tmp/lexguard-update-stage/run_deploy.sh"
if ($LASTEXITCODE -ne 0) {
    & ssh @sshOpts $target "rm -rf /tmp/lexguard-update-stage /tmp/lexguard-update.tar.gz" 2>$null
    Write-Error "远端发版执行失败，已自动清理临时文件，请查看上方日志。"
    exit 1
}

$accessHint = if ([string]::IsNullOrWhiteSpace($Domain)) {
    "http://$ServerHost"
} else {
    "https://$Domain （IP 兜底：http://$ServerHost）"
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  [5/5] 同步发布成功！访问地址：$accessHint" -ForegroundColor Green
Write-Host "============================================================" -ForegroundColor Green
