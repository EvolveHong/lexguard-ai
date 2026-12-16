<#
.SYNOPSIS
    LexGuard AI 全新空白 Linux 服务器一键初始化 + 环境安装 + 5中间件拉起 + 全量本机镜像同步脚本
.DESCRIPTION
    面向一台刚买回来的全新空白 Linux 云服务器（兼容 Ubuntu/Debian 与 CentOS/Rocky/Alma/Anolis/OpenCloudOS/TencentOS）：
    1. 自动配置本机到新服务器的免密 SSH（首次仅需输入一次 root 密码）；
    2. 自动配置 4GB Swap + vm.max_map_count=262144 + 系统工具（curl/jq/python3）；
    3. 自动安装 Docker CE + Compose v2（配国内加速镜像与日志轮转）、Java 21、Nginx（配前后端分流与 SSE 禁缓冲）；
    4. 自动上传本地 ES 中文分词插件 analysis-ik、Linux 适配版 .env（chmod 600）、docker-compose.yml、init_schema.sql；
    5. 自动错峰拉起 5 大 Docker 中间件（MySQL/Redis/Nacos/ES/Neo4j）并初始化 Nacos 命名空间；
    6. 自动衔接调用 deploy-to-server.ps1 -SyncData，把本机全部代码、前端、Nacos 实时配置、MySQL、ES(含1024维向量)、Neo4j 一次性 1:1 镜像部署上线！
.EXAMPLE
    .\scripts\bootstrap-fresh-server.ps1 -ServerHost 1.2.3.4
    .\scripts\bootstrap-fresh-server.ps1 -ServerHost 1.2.3.4 -Domain www.example.com
    .\scripts\bootstrap-fresh-server.ps1 -ServerHost 1.2.3.4 -SkipBuild
    .\scripts\bootstrap-fresh-server.ps1 -ServerHost 1.2.3.4 -SkipDataSync   # 仅装环境+代码，不导入本机业务数据
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$ServerHost,
    [string]$ServerUser = "root",
    [string]$Domain = "",
    [switch]$SkipBuild,
    [switch]$SkipDataSync,
    [string]$IkPluginDir = "D:\Dev\lexguard-middleware\es\plugins\analysis-ik"
)

$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$target = "$ServerUser@$ServerHost"
$sshOpts = @("-o", "StrictHostKeyChecking=no", "-o", "ConnectTimeout=15")
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

# ----------------------------------------------------------------------------
# 辅助函数：静默读取本地 .env，构造 Linux 服务器专用 .env（不回显任何密钥）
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

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  LexGuard AI 全新空白服务器一键建站与全量镜像同步" -ForegroundColor Cyan
Write-Host "  目标服务器: $target | 域名: $(if ($Domain) { $Domain } else { '(仅公网IP访问)' })" -ForegroundColor Yellow
Write-Host "  同步本机全量数据: $(-not $SkipDataSync) | 跳过本地编译: $SkipBuild" -ForegroundColor Yellow
Write-Host "============================================================" -ForegroundColor Cyan

# 检查本机必需文件
$localEnvPath = Join-Path $root ".env"
if (-not (Test-Path $localEnvPath)) {
    Write-Error "未找到本机根目录 .env 文件 ($localEnvPath)，无法生成服务器密钥配置。"
    exit 1
}
if (-not (Test-Path $IkPluginDir)) {
    Write-Error "未找到本机 ES 中文分词插件目录：$IkPluginDir（可通过 -IkPluginDir 指定路径）。"
    exit 1
}

# ============================================================================
# [1/5] 自动配置免密 SSH（若尚未配置，仅需交互输入一次新服务器密码）
# ============================================================================
Write-Host "[1/5] 检查并打通免密 SSH 通道 ($target)..." -ForegroundColor Cyan
$sshCheck = & ssh @sshOpts -o BatchMode=yes $target "echo SSH_READY" 2>$null
if ($LASTEXITCODE -ne 0 -or ($sshCheck -notmatch "SSH_READY")) {
    $sshDir = Join-Path $env:USERPROFILE ".ssh"
    New-Item -ItemType Directory -Force -Path $sshDir | Out-Null
    $pubKeyPath = Join-Path $sshDir "id_ed25519.pub"
    if (-not (Test-Path $pubKeyPath)) {
        $rsaPub = Join-Path $sshDir "id_rsa.pub"
        if (Test-Path $rsaPub) {
            $pubKeyPath = $rsaPub
        } else {
            Write-Host "      本机尚无 SSH 密钥，正在生成 ~/.ssh/id_ed25519..." -ForegroundColor Yellow
            $privKeyPath = Join-Path $sshDir "id_ed25519"
            & ssh-keygen -t ed25519 -N '""' -f $privKeyPath -q
            if ($LASTEXITCODE -ne 0) { throw "ssh-keygen 生成密钥失败" }
        }
    }
    $pubKeyContent = ([System.IO.File]::ReadAllText($pubKeyPath, [System.Text.Encoding]::UTF8)).Trim()
    Write-Host "      尚未配置免密登录，请在下方输入一次 $target 的登录密码以自动注入公钥..." -ForegroundColor Yellow
    $pubKeyContent | & ssh @sshOpts $target "mkdir -p ~/.ssh && chmod 700 ~/.ssh && cat >> ~/.ssh/authorized_keys && sort -u ~/.ssh/authorized_keys -o ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
    if ($LASTEXITCODE -ne 0) {
        Write-Error "注入 SSH 公钥失败，请确认服务器 IP、端口与密码正确。"
        exit 1
    }
    $sshCheck2 = & ssh @sshOpts -o BatchMode=yes $target "echo SSH_READY" 2>$null
    if ($LASTEXITCODE -ne 0 -or ($sshCheck2 -notmatch "SSH_READY")) {
        Write-Error "公钥注入后免密校验仍未通过，请检查服务器 /etc/ssh/sshd_config 是否允许 PubkeyAuthentication。"
        exit 1
    }
}
Write-Host "      SSH 免密通道已就绪！" -ForegroundColor Green

# ============================================================================
# [2/5] 远端系统环境一键安装（Swap / sysctl / Docker / Java 21 / Nginx / 防火墙）
# ============================================================================
Write-Host "[2/5] 在空白服务器安装底座环境（4GB Swap / Docker / Java 21 / Nginx / Python3）..." -ForegroundColor Cyan

$nginxServerName = if ([string]::IsNullOrWhiteSpace($Domain)) {
    "_"
} else {
    $apex = $Domain -replace '^www\.', ''
    if ($apex -ne $Domain) { "$Domain $apex" } else { $Domain }
}

$remoteProvision = @'
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
NGINX_SERVER_NAME="__NGINX_SERVER_NAME__"
cleanup_provision_tmp() {
  rm -f /tmp/jre21.tar.gz
}
trap cleanup_provision_tmp EXIT INT TERM

if [[ "$(id -u)" -ne 0 ]]; then
  echo "[ERROR] 空白服务器初始化脚本需以 root 身份执行（或配置无密码 sudo）。" >&2
  exit 1
fi

# 1. 4GB Swap + ES 内核参数（幂等）
echo "  -> [底座 1/5] 配置 4GB Swap 与 vm.max_map_count=262144..."
SWAP_MB=$(free -m | awk '/^Swap:/ {print $2}')
if [[ "${SWAP_MB:-0}" -lt 3072 ]]; then
  if [[ ! -f /swapfile ]]; then
    fallocate -l 4G /swapfile 2>/dev/null || dd if=/dev/zero of=/swapfile bs=1M count=4096 status=none
    chmod 600 /swapfile
    mkswap /swapfile >/dev/null
  fi
  swapon /swapfile 2>/dev/null || true
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
cat >/etc/sysctl.d/99-lexguard.conf <<'EOF'
vm.max_map_count=262144
vm.swappiness=20
EOF
sysctl --system >/dev/null 2>&1 || sysctl -p /etc/sysctl.d/99-lexguard.conf >/dev/null

# 2. 识别包管理器并安装基础工具 + Nginx
echo "  -> [底座 2/5] 安装基础工具 (curl/jq/python3/nginx)..."
PKG_MGR=""
if command -v apt-get >/dev/null 2>&1; then
  PKG_MGR="apt"
  apt-get update -qq
  apt-get install -y -qq curl ca-certificates gnupg jq python3 tar gzip procps nginx
elif command -v dnf >/dev/null 2>&1; then
  PKG_MGR="dnf"
  dnf install -y -q curl ca-certificates jq python3 tar gzip procps-ng nginx || {
    dnf install -y -q epel-release || true
    dnf install -y -q curl ca-certificates jq python3 tar gzip procps-ng nginx
  }
elif command -v yum >/dev/null 2>&1; then
  PKG_MGR="yum"
  yum install -y -q epel-release || true
  yum install -y -q curl ca-certificates jq python3 tar gzip procps-ng nginx
else
  echo "[ERROR] 未识别的 Linux 发行版包管理器（需 apt / dnf / yum）。" >&2
  exit 1
fi

# 3. 安装 Docker CE + Docker Compose v2 + 国内加速镜像（幂等）
echo "  -> [底座 3/5] 检查并安装 Docker CE + Compose v2..."
if ! command -v docker >/dev/null 2>&1 || ! docker compose version >/dev/null 2>&1; then
  if [[ "${PKG_MGR}" == "apt" ]]; then
    install -m 0755 -d /etc/apt/keyrings
    # shellcheck disable=SC1091
    source /etc/os-release
    DOCKER_DISTRO="${ID}"
    [[ "${DOCKER_DISTRO}" == "ubuntu" || "${DOCKER_DISTRO}" == "debian" ]] || DOCKER_DISTRO="ubuntu"
    curl -fsSL "https://mirrors.aliyun.com/docker-ce/linux/${DOCKER_DISTRO}/gpg" | gpg --dearmor --yes -o /etc/apt/keyrings/docker.gpg
    chmod a+r /etc/apt/keyrings/docker.gpg
    ARCH=$(dpkg --print-architecture)
    CODENAME="${VERSION_CODENAME:-jammy}"
    echo "deb [arch=${ARCH} signed-by=/etc/apt/keyrings/docker.gpg] https://mirrors.aliyun.com/docker-ce/linux/${DOCKER_DISTRO} ${CODENAME} stable" > /etc/apt/sources.list.d/docker.list
    apt-get update -qq
    apt-get install -y -qq docker-ce docker-ce-cli containerd.io docker-compose-plugin || {
      curl -fsSL https://get.docker.com | sh -s -- --mirror Aliyun
    }
  else
    cat >/etc/yum.repos.d/docker-ce.repo <<'EOF'
[docker-ce-stable]
name=Docker CE Stable - $basearch
baseurl=https://mirrors.aliyun.com/docker-ce/linux/centos/9/$basearch/stable
enabled=1
gpgcheck=1
gpgkey=https://mirrors.aliyun.com/docker-ce/linux/centos/gpg
EOF
    if ! ${PKG_MGR} install -y -q docker-ce docker-ce-cli containerd.io docker-compose-plugin; then
      sed -i 's|/centos/9/|/centos/8/|g' /etc/yum.repos.d/docker-ce.repo
      ${PKG_MGR} install -y -q docker-ce docker-ce-cli containerd.io docker-compose-plugin || {
        curl -fsSL https://get.docker.com | sh -s -- --mirror Aliyun
      }
    fi
  fi
fi

mkdir -p /etc/docker
if [[ ! -s /etc/docker/daemon.json ]] || ! grep -q "registry-mirrors" /etc/docker/daemon.json; then
  cat >/etc/docker/daemon.json <<'EOF'
{
  "registry-mirrors": [
    "https://docker.1ms.run",
    "https://docker.m.daocloud.io",
    "https://docker.xuanyuan.me",
    "https://mirror.ccs.tencentyun.com"
  ],
  "log-driver": "json-file",
  "log-opts": {
    "max-size": "20m",
    "max-file": "3"
  }
}
EOF
fi
systemctl enable docker >/dev/null 2>&1 || true
systemctl restart docker
docker --version
docker compose version

# 4. 安装 Java 21 运行时（优先系统包，缺失时自动拉取 Adoptium JRE 21）
echo "  -> [底座 4/5] 检查并安装 Java 21..."
NEED_JAVA=1
if command -v java >/dev/null 2>&1; then
  JVER=$(java -version 2>&1 | head -n 1 || true)
  if echo "${JVER}" | grep -qE '"2[1-9]\.|"3[0-9]\.'; then
    NEED_JAVA=0
    echo "     已存在兼容 JDK/JRE: ${JVER}"
  fi
fi
if [[ "${NEED_JAVA}" == "1" ]]; then
  if [[ "${PKG_MGR}" == "apt" ]]; then
    apt-get install -y -qq openjdk-21-jre-headless || true
  else
    ${PKG_MGR} install -y -q java-21-openjdk-headless || true
  fi
  if ! command -v java >/dev/null 2>&1 || ! java -version 2>&1 | head -n 1 | grep -qE '"2[1-9]\.|"3[0-9]\.'; then
    echo "     系统仓库无 Java 21，正在从 Adoptium 拉取 JRE 21..."
    UNAME_ARCH=$(uname -m)
    case "${UNAME_ARCH}" in
      x86_64)  ADOPT_ARCH="x64" ;;
      aarch64) ADOPT_ARCH="aarch64" ;;
      *) echo "[ERROR] 不支持的 CPU 架构: ${UNAME_ARCH}" >&2; exit 1 ;;
    esac
    rm -rf /opt/java21 /tmp/jre21.tar.gz
    mkdir -p /opt/java21
    curl -fsSL "https://api.adoptium.net/v3/binary/latest/21/ga/linux/${ADOPT_ARCH}/jre/hotspot/normal/eclipse" -o /tmp/jre21.tar.gz
    tar -xzf /tmp/jre21.tar.gz --strip-components=1 -C /opt/java21
    rm -f /tmp/jre21.tar.gz
    ln -sf /opt/java21/bin/java /usr/local/bin/java
    ln -sf /opt/java21/bin/java /usr/bin/java
  fi
  java -version 2>&1 | head -n 1
fi

# 5. 配置 Nginx 反向代理（前后端分流 + SSE 禁缓冲 + 避免默认 80 端口冲突）
echo "  -> [底座 5/5] 配置 Nginx (/etc/nginx/conf.d/lexguard.conf)..."
mkdir -p /var/www/lexguard /etc/nginx/conf.d
rm -f /etc/nginx/sites-enabled/default /etc/nginx/conf.d/default.conf

# 若发行版 /etc/nginx/nginx.conf 内联了默认 port 80 server 块（如 CentOS/Anolis/TencentOS），自动注释避免抢占 80
python3 - <<'PYEOF'
import os, re
conf = "/etc/nginx/nginx.conf"
if os.path.exists(conf):
    txt = open(conf, "r", encoding="utf-8", errors="ignore").read()
    if re.search(r'^\s*server\s*\{', txt, re.M):
        lines = txt.splitlines()
        out = []
        in_srv = False
        depth = 0
        for ln in lines:
            if not in_srv and re.match(r'^\s*server\s*\{', ln):
                in_srv = True
                depth = ln.count("{") - ln.count("}")
                out.append("# [lexguard-disabled] " + ln)
                if depth <= 0:
                    in_srv = False
            elif in_srv:
                depth += ln.count("{") - ln.count("}")
                out.append("# [lexguard-disabled] " + ln)
                if depth <= 0:
                    in_srv = False
            else:
                out.append(ln)
        if not os.path.exists(conf + ".lexguard.bak"):
            open(conf + ".lexguard.bak", "w", encoding="utf-8").write(txt)
        open(conf, "w", encoding="utf-8").write("\n".join(out) + "\n")
PYEOF

cat >/etc/nginx/conf.d/lexguard.conf <<EOF
server {
    listen 80 default_server;
    server_name ${NGINX_SERVER_NAME};

    root /var/www/lexguard;
    index index.html;

    client_max_body_size 30M;
    gzip on;
    gzip_min_length 1024;
    gzip_types text/plain text/css application/json application/javascript text/xml application/xml;

    location / {
        try_files \$uri \$uri/ /index.html;
    }

    # 法律知识库 RAG 微服务 (:8084)
    location ~ ^/api/(law|rag)(/|\$) {
        proxy_pass http://127.0.0.1:8084;
        proxy_set_header Host \$host;
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
        proxy_read_timeout 300s;
        proxy_send_timeout 300s;
    }

    # 公安基础业务中台 (:8083)
    location ~ ^/api/(auth|inquest|dict|graph|biz)(/|\$) {
        proxy_pass http://127.0.0.1:8083;
        proxy_set_header Host \$host;
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
        proxy_read_timeout 120s;
    }

    # AI 审讯编排与流式问答中台 (:8081) —— SSE 必须关闭 proxy_buffering
    location /api/ {
        proxy_pass http://127.0.0.1:8081;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_set_header Host \$host;
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
        proxy_buffering off;
        proxy_cache off;
        proxy_read_timeout 300s;
    }
}
EOF

nginx -t
systemctl enable nginx >/dev/null 2>&1 || true
systemctl restart nginx

# 防火墙仅放行 80/443（绝不放行 3306/6379/9200/7474/7687/8848）
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
  ufw allow 80/tcp >/dev/null || true
  ufw allow 443/tcp >/dev/null || true
elif command -v firewall-cmd >/dev/null 2>&1 && systemctl is-active --quiet firewalld; then
  firewall-cmd --permanent --add-service=http >/dev/null || true
  firewall-cmd --permanent --add-service=https >/dev/null || true
  firewall-cmd --reload >/dev/null || true
fi
echo "  -> 底座环境全部安装就绪！"
'@

$remoteProvision = $remoteProvision.Replace("__NGINX_SERVER_NAME__", $nginxServerName)
$prevOutEnc = $OutputEncoding
try {
    $OutputEncoding = New-Object System.Text.UTF8Encoding($false)
    $remoteProvision | & ssh @sshOpts $target "tr -d '\r' | bash -s"
} finally {
    $OutputEncoding = $prevOutEnc
}
if ($LASTEXITCODE -ne 0) {
    & ssh @sshOpts $target "rm -f /tmp/jre21.tar.gz" 2>$null
    Write-Error "远端底座环境安装失败，已清理临时文件，请查看上方日志。"
    exit 1
}
Write-Host "      空白服务器底座环境安装完成！" -ForegroundColor Green

# ============================================================================
# [3/5] 打包上传基础设施包（Linux .env / docker-compose / SQL / 脚本 / ES IK 插件）
# ============================================================================
Write-Host "[3/5] 打包上传基础设施包（.env / docker-compose / init_schema.sql / ES analysis-ik）..." -ForegroundColor Cyan

$localEnv = Read-DotEnvFile $localEnvPath
$corsValue = if ([string]::IsNullOrWhiteSpace($Domain)) {
    "http://${ServerHost},https://${ServerHost},http://127.0.0.1:5173,http://localhost:5173"
} else {
    $apex = $Domain -replace '^www\.', ''
    if ($apex -ne $Domain) {
        "https://${Domain},https://${apex},http://${Domain},http://${apex},http://${ServerHost},http://127.0.0.1:5173,http://localhost:5173"
    } else {
        "https://${Domain},http://${Domain},http://${ServerHost},http://127.0.0.1:5173,http://localhost:5173"
    }
}

$dashKey     = Get-EnvOrDefault $localEnv "DASHSCOPE_API_KEY"  "placeholder"
$dashBaseUrl = Get-EnvOrDefault $localEnv "DASHSCOPE_BASE_URL" "https://dashscope.aliyuncs.com/compatible-mode/v1"
$dashApiBase = Get-EnvOrDefault $localEnv "DASHSCOPE_API_BASE" "https://dashscope.aliyuncs.com/api/v1"
$mysqlDb     = Get-EnvOrDefault $localEnv "MYSQL_DB"           "lexguard_ai"
$mysqlUser   = Get-EnvOrDefault $localEnv "MYSQL_USER"         "root"
$mysqlPass   = Get-EnvOrDefault $localEnv "MYSQL_PASS"         "LexGuard1234."
$neo4jUser   = Get-EnvOrDefault $localEnv "NEO4J_USER"         "neo4j"
$neo4jPass   = Get-EnvOrDefault $localEnv "NEO4J_PASS"         "lexguard1234"

$linuxEnvLines = @(
    "# LexGuard AI Linux 2C4G 生产环境配置（由 bootstrap-fresh-server.ps1 自动适配生成，权限 600）",
    "LEXGUARD_DATA_DIR=/opt/lexguard/data",
    "DOCKER_BIND_IP=127.0.0.1",
    "DOCKER_MYSQL_PORT=3306",
    "MYSQL_HOST=127.0.0.1",
    "MYSQL_PORT=3306",
    "MYSQL_DB=$mysqlDb",
    "MYSQL_USER=$mysqlUser",
    "MYSQL_PASS=$mysqlPass",
    "REDIS_HOST=127.0.0.1",
    "REDIS_PORT=6379",
    "ES_URI=http://127.0.0.1:9200",
    "NEO4J_URI=bolt://127.0.0.1:7687",
    "NEO4J_USER=$neo4jUser",
    "NEO4J_PASS=$neo4jPass",
    "NACOS_ADDR=127.0.0.1:8848",
    "NACOS_NAMESPACE=lexguard",
    "DASHSCOPE_API_KEY=$dashKey",
    "DASHSCOPE_BASE_URL=$dashBaseUrl",
    "DASHSCOPE_API_BASE=$dashApiBase",
    "CORS_ALLOWED_ORIGINS=$corsValue"
)
$linuxEnvText = ($linuxEnvLines -join "`n") + "`n"

$tmpDir = Join-Path $env:TEMP ("lexguard-bootstrap-" + [DateTime]::Now.ToString("yyyyMMdd-HHmmss"))
$tarFile = "$tmpDir.tar.gz"
New-Item -ItemType Directory -Force -Path `
    (Join-Path $tmpDir "docker"), `
    (Join-Path $tmpDir "sql"), `
    (Join-Path $tmpDir "scripts"), `
    (Join-Path $tmpDir "es_ik_plugin") | Out-Null

try {
    [System.IO.File]::WriteAllText((Join-Path $tmpDir ".env"), $linuxEnvText, $utf8NoBom)
    Copy-Item (Join-Path $root "docker\docker-compose.yml") (Join-Path $tmpDir "docker\")
    Copy-Item (Join-Path $root "sql\init_schema.sql") (Join-Path $tmpDir "sql\")
    foreach ($sh in @("start-linux-2c4g.sh", "stop-linux.sh")) {
        $shTxt = [System.IO.File]::ReadAllText((Join-Path $root "scripts\$sh"), [System.Text.Encoding]::UTF8).Replace("`r`n", "`n")
        [System.IO.File]::WriteAllText((Join-Path $tmpDir "scripts\$sh"), $shTxt, $utf8NoBom)
    }
    Copy-Item -Recurse (Join-Path $IkPluginDir "*") (Join-Path $tmpDir "es_ik_plugin\")

    Push-Location $tmpDir
    & tar -czf $tarFile ".env" "docker" "sql" "scripts" "es_ik_plugin"
    $tarExit = $LASTEXITCODE
    Pop-Location
    if ($tarExit -ne 0) { throw "基础设施包 tar 打包失败" }

    $sizeMB = [math]::Round((Get-Item $tarFile).Length / 1MB, 2)
    Write-Host "      正在上传基础设施包 ($sizeMB MB) 到 $target ..." -ForegroundColor DarkCyan
    & scp @sshOpts $tarFile "${target}:/tmp/lexguard-bootstrap.tar.gz"
    if ($LASTEXITCODE -ne 0) {
        & ssh @sshOpts $target "rm -f /tmp/lexguard-bootstrap.tar.gz" 2>$null
        throw "SCP 上传基础设施包失败（已清理远端残留临时包）"
    }
} finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmpDir
    Remove-Item -Force -ErrorAction SilentlyContinue $tarFile
}

# ============================================================================
# [4/5] 远端部署目录、错峰拉起 5 大 Docker 中间件并初始化 Nacos 命名空间
# ============================================================================
Write-Host "[4/5] 错峰拉起 5 大 Docker 中间件（MySQL / Redis / Nacos / ES+IK / Neo4j，首次拉镜像约 3~6 分钟）..." -ForegroundColor Cyan

$remoteMiddleware = @'
set -euo pipefail
APP_DIR="/opt/lexguard/app"
DATA_DIR="/opt/lexguard/data"
STAGE="/tmp/lexguard-bootstrap-stage"
cleanup_bootstrap_tmp() {
  rm -rf "${STAGE}" /tmp/lexguard-bootstrap.tar.gz
}
trap cleanup_bootstrap_tmp EXIT INT TERM

rm -rf "${STAGE}"
mkdir -p "${STAGE}" "${APP_DIR}/jars" "${APP_DIR}/logs" "${APP_DIR}/docker" "${APP_DIR}/sql" "${APP_DIR}/scripts" "${APP_DIR}/docs/nacos"
mkdir -p "${DATA_DIR}/mysql/data" "${DATA_DIR}/mysql/logs" \
         "${DATA_DIR}/redis/data" \
         "${DATA_DIR}/es/data" "${DATA_DIR}/es/logs" "${DATA_DIR}/es/plugins/analysis-ik" \
         "${DATA_DIR}/neo4j/data" "${DATA_DIR}/neo4j/logs" \
         "${DATA_DIR}/nacos/data" "${DATA_DIR}/nacos/logs"

tar -xzf /tmp/lexguard-bootstrap.tar.gz -C "${STAGE}"
rm -f /tmp/lexguard-bootstrap.tar.gz

cp -a "${STAGE}/.env" "${APP_DIR}/.env"
chmod 600 "${APP_DIR}/.env"
cp -a "${STAGE}/docker/." "${APP_DIR}/docker/"
cp -a "${STAGE}/sql/." "${APP_DIR}/sql/"
cp -a "${STAGE}/scripts/." "${APP_DIR}/scripts/"
chmod +x "${APP_DIR}/scripts/"*.sh

rm -rf "${DATA_DIR}/es/plugins/analysis-ik/"*
cp -a "${STAGE}/es_ik_plugin/." "${DATA_DIR}/es/plugins/analysis-ik/"
rm -rf "${STAGE}"

# 容器权限修正（ES8 运行在 UID 1000，MySQL 日志目录需容器可写，IK 插件全局可读）
chown -R 1000:1000 "${DATA_DIR}/es/data" "${DATA_DIR}/es/logs"
chmod -R a+rX "${DATA_DIR}/es/plugins/analysis-ik"
chmod 777 "${DATA_DIR}/mysql/logs"

wait_container_healthy() {
  local container="$1" max_sec="${2:-180}"
  echo "  -> 等待容器 ${container} 就绪（最长 ${max_sec}s）..."
  for ((i=1; i<=max_sec; i+=2)); do
    local st
    st=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "${container}" 2>/dev/null || echo "starting")
    if [[ "${st}" == "healthy" ]]; then
      echo "     ${container} 已 healthy！"
      return 0
    fi
    sleep 2
  done
  echo "[ERROR] 容器 ${container} 启动超时，最近日志：" >&2
  docker logs --tail 40 "${container}" >&2 || true
  exit 1
}

cd "${APP_DIR}"
ENV_FILE="${APP_DIR}/.env"
COMPOSE_FILE="${APP_DIR}/docker/docker-compose.yml"

echo "  -> 拉取/启动 MySQL 8.0 + Redis 7.2..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d mysql redis
wait_container_healthy "lexguard-redis" 60
wait_container_healthy "lexguard-mysql" 180

echo "  -> 拉取/启动 Nacos 2.4.3..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d nacos
wait_container_healthy "lexguard-nacos" 180

# 幂等创建 Nacos lexguard 命名空间
ns_list=$(curl -sf "http://127.0.0.1:8848/nacos/v1/console/namespaces" || true)
if ! echo "${ns_list}" | grep -q '"namespace":"lexguard"'; then
  echo "  -> 创建 Nacos 命名空间 lexguard..."
  curl -sf -X POST "http://127.0.0.1:8848/nacos/v1/console/namespaces" \
    --data-urlencode "customNamespaceId=lexguard" \
    --data-urlencode "namespaceName=lexguard" \
    --data-urlencode "namespaceDesc=LexGuard AI" >/dev/null
fi

echo "  -> 拉取/启动 Elasticsearch 8.17.0 (含 analysis-ik 中文分词)..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d elasticsearch
wait_container_healthy "lexguard-es" 240
echo -n "     已加载 ES 插件: "
curl -sf "http://127.0.0.1:9200/_cat/plugins?h=component" | tr '\n' ' '; echo ""

echo "  -> 拉取/启动 Neo4j 5.26.0..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d neo4j
wait_container_healthy "lexguard-neo4j" 180

echo "  -> 5 大 Docker 中间件全部 healthy！"
'@

$prevOutEnc = $OutputEncoding
try {
    $OutputEncoding = New-Object System.Text.UTF8Encoding($false)
    $remoteMiddleware | & ssh @sshOpts $target "tr -d '\r' | bash -s"
} finally {
    $OutputEncoding = $prevOutEnc
}
if ($LASTEXITCODE -ne 0) {
    & ssh @sshOpts $target "rm -rf /tmp/lexguard-bootstrap-stage /tmp/lexguard-bootstrap.tar.gz" 2>$null
    Write-Error "远端 5 大 Docker 中间件拉起失败，已自动清理临时文件，请查看上方日志。"
    exit 1
}
Write-Host "      5 大 Docker 中间件已全部启动并就绪！" -ForegroundColor Green

# ============================================================================
# [5/5] 衔接 deploy-to-server.ps1 完成代码部署 + 全量数据 1:1 镜像同步
# ============================================================================
Write-Host "[5/5] 调用 deploy-to-server.ps1 部署全栈代码$(if (-not $SkipDataSync) { '并 1:1 镜像同步本机全部数据' } else { '' })..." -ForegroundColor Cyan

$deployScript = Join-Path $PSScriptRoot "deploy-to-server.ps1"
$deployParams = @{
    ServerHost = $ServerHost
    ServerUser = $ServerUser
    Domain     = $Domain
}
if (-not $SkipDataSync) { $deployParams["SyncData"]  = $true }
if ($SkipBuild)         { $deployParams["SkipBuild"] = $true }

& $deployScript @deployParams
if ($LASTEXITCODE -ne 0) {
    Write-Error "应用部署与数据同步阶段失败，请查看上方日志。"
    exit 1
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  全新空白服务器一键建站与全量镜像同步全部完成！" -ForegroundColor Green
if ([string]::IsNullOrWhiteSpace($Domain)) {
    Write-Host "  访问地址：http://$ServerHost" -ForegroundColor Green
} else {
    Write-Host "  访问地址：http://$Domain （IP 兜底：http://$ServerHost）" -ForegroundColor Green
    Write-Host "  HTTPS 提示：域名解析生效后，在服务器运行 certbot --nginx -d $Domain 即可一键开启 HTTPS。" -ForegroundColor Yellow
}
Write-Host "  安全组提醒：云控制台仅需放行 22 / 80 / 443，所有中间件与微服务均仅绑定 127.0.0.1。" -ForegroundColor Yellow
Write-Host "============================================================" -ForegroundColor Green
