<#
.SYNOPSIS
    LexGuard AI 一键发版到云服务器脚本（基于 ~/.ssh/id_ed25519 免密 SSH，绝不硬编码密码）
.EXAMPLE
    .\scripts\deploy-to-server.ps1                          # 全量更新：编后端4服务 + 编前端 + 同步Nacos配置 + 错峰重启
    .\scripts\deploy-to-server.ps1 -FrontendOnly            # 仅更新前端 Vue 3（~5秒，零后端停机）
    .\scripts\deploy-to-server.ps1 -BackendOnly -Modules ai # 仅编译并重启单个微服务（可选: biz,rag,mcp,ai）
    .\scripts\deploy-to-server.ps1 -ConfigOnly              # 仅热推送 docs/nacos/*.yaml（~2秒，零重启）
    .\scripts\deploy-to-server.ps1 -SkipBuild               # 跳过本地编译，直接上传当前最新产物
#>
param(
    [string]$ServerHost = "<your-server-ip>",
    [string]$ServerUser = "root",
    [string]$Domain = "www.example.com",
    [switch]$FrontendOnly,
    [switch]$BackendOnly,
    [switch]$ConfigOnly,
    [string[]]$Modules = @("biz", "rag", "mcp", "ai"),
    [switch]$SkipBuild,
    [switch]$SkipNacos
)

$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$mvnSettings = "D:\Dev\Maven\apache-maven-3.9.16\conf\settings.xml"
$webDir = Join-Path $root "lexguard-web"
$target = "$ServerUser@$ServerHost"
$sshOpts = @("-o", "StrictHostKeyChecking=no", "-o", "ConnectTimeout=10")

# 判定本次发版范围
$doBackend  = (-not $FrontendOnly) -and (-not $ConfigOnly)
$doFrontend = (-not $BackendOnly)  -and (-not $ConfigOnly)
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
Write-Host "  LexGuard AI 一键更新云服务器 -> $target" -ForegroundColor Cyan
Write-Host "  后端模块: $(if ($doBackend) { $selectedModules -join ', ' } else { '跳过' }) | 前端: $doFrontend | Nacos配置: $doNacos" -ForegroundColor Yellow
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
        if ($selectedModules.Count -eq 4) {
            & mvn -s $mvnSettings -B package "-DskipTests" -q
        } else {
            $plList = @("lexguard-common") + ($selectedModules | ForEach-Object { "lexguard-$_-server" })
            & mvn -s $mvnSettings -B package "-DskipTests" -pl ($plList -join ",") -am -q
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
} else {
    Write-Host "[2/5] 已跳过本地编译（-SkipBuild），直接使用现有产物。" -ForegroundColor Gray
}

# [3] 打包本次增量/全量发布包（绝不包含 .env 与数据库数据，保护线上配置）
Write-Host "[3/5] 打包上传发布制品..." -ForegroundColor Cyan
$tmpDir = Join-Path $env:TEMP ("lexguard-deploy-" + [DateTime]::Now.ToString("yyyyMMdd-HHmmss"))
$tarFile = "$tmpDir.tar.gz"
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

try {
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $tarItems = @()

    if ($doBackend) {
        New-Item -ItemType Directory -Force -Path (Join-Path $tmpDir "jars"), (Join-Path $tmpDir "scripts"), (Join-Path $tmpDir "docker") | Out-Null
        foreach ($m in $selectedModules) {
            $jarSrc = Join-Path $root "lexguard-$m-server\target\lexguard-$m-server-1.0.0-SNAPSHOT.jar"
            if (-not (Test-Path $jarSrc)) { throw "未找到产物：$jarSrc" }
            Copy-Item $jarSrc (Join-Path $tmpDir "jars\")
        }
        # 同步最新运维脚本（强制纯 LF 行尾）与 docker-compose.yml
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
        New-Item -ItemType Directory -Force -Path (Join-Path $tmpDir "nacos") | Out-Null
        Copy-Item (Join-Path $root "docs\nacos\*.yaml") (Join-Path $tmpDir "nacos\")
        $tarItems += @("nacos")
    }

    Push-Location $tmpDir
    & tar -czf $tarFile @tarItems
    $tarExit = $LASTEXITCODE
    Pop-Location
    if ($tarExit -ne 0) { throw "tar 打包失败" }

    $sizeMB = [math]::Round((Get-Item $tarFile).Length / 1MB, 2)
    Write-Host "      正在上传增量包 ($sizeMB MB) 到 $target ..." -ForegroundColor DarkCyan
    & scp @sshOpts $tarFile "${target}:/tmp/lexguard-update.tar.gz"
    if ($LASTEXITCODE -ne 0) { throw "SCP 上传失败" }
} finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmpDir
    Remove-Item -Force -ErrorAction SilentlyContinue $tarFile
}

# [4] 远端平滑替换并按需重启服务（不动 .env 与 /opt/lexguard/data）
Write-Host "[4/5] 远端应用更新并执行健康检查..." -ForegroundColor Cyan
$modArg = if ($doBackend) { ($selectedModules -join ",") } else { "" }
$feArg  = if ($doFrontend) { "1" } else { "0" }
$ncArg  = if ($doNacos) { "1" } else { "0" }

$remoteDeploy = @'
set -euo pipefail
SERVER_IP="__SERVER_IP__"
DOMAIN="__DOMAIN__"
APEX_DOMAIN="${DOMAIN#www.}"
CORS_ORIGINS="https://${DOMAIN},https://${APEX_DOMAIN},http://${DOMAIN},http://${APEX_DOMAIN},http://${SERVER_IP},http://127.0.0.1:5173,http://localhost:5173"
MODULES="__MODULES__"
DO_FE="__DO_FE__"
DO_NACOS="__DO_NACOS__"
APP_DIR="/opt/lexguard/app"
LOG_DIR="${APP_DIR}/logs"
PID_FILE="${APP_DIR}/.lexguard-linux-pids"
STAGE="/tmp/lexguard-update-stage"

rm -rf "${STAGE}"
mkdir -p "${STAGE}" "${LOG_DIR}"
tar -xzf /tmp/lexguard-update.tar.gz -C "${STAGE}"
rm -f /tmp/lexguard-update.tar.gz

# 1. 热推送 Nacos 配置（自动保留双域名 HTTPS/HTTP + 公网 IP CORS）
if [[ "${DO_NACOS}" == "1" && -d "${STAGE}/nacos" ]]; then
  echo "  -> 热推送 Nacos 配置（命名空间 lexguard / LEXGUARD_GROUP）..."
  mkdir -p "${APP_DIR}/docs/nacos"
  cp -a "${STAGE}/nacos/." "${APP_DIR}/docs/nacos/"
  for f in "${APP_DIR}/docs/nacos/"*.yaml; do
    data_id=$(basename "$f")
    sed -i "s|http://127.0.0.1:5173,http://localhost:5173|${CORS_ORIGINS}|g" "$f"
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
  systemctl reload nginx
  echo "     前端静态资源已生效！"
fi

# 3. 更新后端 JAR 并按需重启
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

  echo "  -> 重启 lexguard-${mod}-server (${port})..."
  # 停止旧进程（按 PID 文件 + 进程名双保险）
  if [[ -f "${PID_FILE}" ]]; then
    old_pid=$(grep "^${mod}=" "${PID_FILE}" | cut -d= -f2 || true)
    if [[ -n "${old_pid:-}" ]] && kill -0 "${old_pid}" 2>/dev/null; then
      kill "${old_pid}" || true
      sleep 2
      kill -0 "${old_pid}" 2>/dev/null && kill -9 "${old_pid}" || true
    fi
    sed -i "/^${mod}=/d" "${PID_FILE}"
  fi
  pkill -f "lexguard-${mod}-server-1.0.0-SNAPSHOT.jar" 2>/dev/null || true
  sleep 1

  cd "${APP_DIR}"
  # shellcheck disable=SC2086
  nohup java ${jvm} -jar "${jar}" --server.address=127.0.0.1 > "${logp}" 2>&1 &
  local new_pid=$!
  echo "${mod}=${new_pid}" >> "${PID_FILE}"
  wait_http "lexguard-${mod}-server (${port})" "${health}" "${logp}" 90
}

if [[ -n "${MODULES}" ]]; then
  cp -a "${STAGE}/jars/." "${APP_DIR}/jars/"
  cp -a "${STAGE}/scripts/." "${APP_DIR}/scripts/"
  cp -a "${STAGE}/docker/docker-compose.yml" "${APP_DIR}/docker/docker-compose.yml"
  chmod +x "${APP_DIR}/scripts/"*.sh

  # 按依赖拓扑顺序重启被更新的模块：biz -> rag -> mcp -> ai
  IFS=',' read -ra ARR <<< "${MODULES}"
  has_mod() { for x in "${ARR[@]}"; do [[ "$x" == "$1" ]] && return 0; done; return 1; }

  has_mod biz && restart_one "biz" "8083" "http://127.0.0.1:8083/api/biz/health" "-Xms96m -Xmx192m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
  has_mod rag && restart_one "rag" "8084" "http://127.0.0.1:8084/api/rag/health" "-Xms128m -Xmx256m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
  has_mod mcp && restart_one "mcp" "8082" "http://127.0.0.1:8082/api/mcp/health" "-Xms64m -Xmx128m -XX:MaxMetaspaceSize=112m -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+UseSerialGC"
  has_mod ai  && restart_one "ai"  "8081" "http://127.0.0.1:8081/api/health"     "-Xms128m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC"
fi

rm -rf "${STAGE}"

echo "=== 发版后全链路健康核验 ==="
echo -n "  Nginx 前端 /     : HTTP "; curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1/
echo -n "  AI  (8081)       : "; curl -sf http://127.0.0.1/api/health | jq -c '{code, status: .data.status}'
echo -n "  BIZ (8083)       : "; curl -sf http://127.0.0.1/api/biz/health | jq -c '{code, status: .data.status}'
echo -n "  RAG (8084)       : "; curl -sf http://127.0.0.1/api/rag/health | jq -c '{code, status: .data.status}'
echo -n "  MCP (8082)       : "; curl -sf http://127.0.0.1:8082/api/mcp/health | jq -c '{code, tools: (.data.tools | length)}'
echo "=== 服务器当前内存概览 ==="
free -h
'@

$remoteDeploy = $remoteDeploy.Replace("__SERVER_IP__", $ServerHost).Replace("__DOMAIN__", $Domain).Replace("__MODULES__", $modArg).Replace("__DO_FE__", $feArg).Replace("__DO_NACOS__", $ncArg)
$remoteDeploy | & ssh @sshOpts $target "tr -d '\r' | bash -s"
if ($LASTEXITCODE -ne 0) {
    Write-Error "远端发版执行失败，请查看上方日志。"
    exit 1
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  [5/5] 发版成功！线上地址：https://$Domain （IP 兜底：http://$ServerHost）" -ForegroundColor Green
Write-Host "============================================================" -ForegroundColor Green
