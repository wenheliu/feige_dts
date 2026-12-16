# ------------------------------------------------------------
# 飞鸽数据迁移平台（Feige DTS）Windows 启动脚本模板
# 用法：复制本文件到部署根目录，先按 .env.example 设置环境变量再执行
# ------------------------------------------------------------
$dep = Split-Path -Parent $MyInvocation.MyCommand.Path

if (-not $env:JAVA_HOME) { Write-Error "请先设置 JAVA_HOME"; exit 1 }
$java = Join-Path $env:JAVA_HOME "bin\java.exe"

# 环境变量缺省值均为占位符，请通过环境变量注入真实值
if (-not $env:DB_HOST) { $env:DB_HOST = "127.0.0.1" }
if (-not $env:DB_PORT) { $env:DB_PORT = "3306" }
if (-not $env:DB_DATABASE) { $env:DB_DATABASE = "feige_dts" }
if (-not $env:DB_USERNAME) { $env:DB_USERNAME = "your-db-user" }
if (-not $env:DB_PASSWORD) { $env:DB_PASSWORD = "your-db-password" }
if (-not $env:FEIGE_AES_KEY) { $env:FEIGE_AES_KEY = "changeme12345678" }
if (-not $env:MAIL_USERNAME) { $env:MAIL_USERNAME = "your-mail-account" }
if (-not $env:MAIL_PASSWORD) { $env:MAIL_PASSWORD = "your-mail-password" }

$logDir = Join-Path $dep "logs"
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir | Out-Null }
foreach ($f in @("console.out", "console.err")) {
    $p = Join-Path $logDir $f
    if (Test-Path $p) { Remove-Item $p -Force -Confirm:$false }
}

$jvmArgs = @(
    "-Xms512m", "-Xmx1g", "-Dfile.encoding=UTF-8",
    "-Dserver.port=9005",
    "-Dlog.path=$logDir", "-Ddata.path=$dep\data", "-Duser.dir=$dep",
    "-Dlogging.config=$dep\conf\logback.xml",
    "-Dmail.username=$env:MAIL_USERNAME", "-Dmail.password=$env:MAIL_PASSWORD",
    "-cp", "$dep\conf;$dep\lib\*",
    "com.feige.dts.admin.FeigeDtsApplication"
)

$p = Start-Process -FilePath $java -ArgumentList $jvmArgs `
    -WorkingDirectory $dep `
    -RedirectStandardOutput (Join-Path $logDir "console.out") `
    -RedirectStandardError (Join-Path $logDir "console.err") `
    -PassThru -WindowStyle Hidden
Write-Output "PID: $($p.Id)"
