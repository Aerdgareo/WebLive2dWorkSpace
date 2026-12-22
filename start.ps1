# 清月 · 一键启动
# 从 8080 开始找端口，被别的程序占用就自动顺延（8081、8082…）
# 如果占着端口的是我们自己的后端（java.exe），就直接打开页面，不重复启动

$Host.UI.RawUI.WindowTitle = '清月 · 一键启动'

$root = $PSScriptRoot
$portFrom = 8080
$portTo = 8099
$backendDir = Join-Path $root 'backend'
$jarRel = 'target\ai_pet_demo-0.0.1-SNAPSHOT.jar'
$jar = Join-Path $backendDir $jarRel

# 端口状态：free 空着 / java 我们自己的后端在监听 / other 别的程序占着
function Get-PortState([int]$port) {
    $conn = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $conn) { return 'free' }
    $proc = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
    if ($proc -and $proc.ProcessName -eq 'java') { return 'java' }
    return 'other'
}

# 找 JDK：先看 JAVA_HOME，再看本机常见位置
function Find-Jdk {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += 'D:\develop_tools\Java\jdk-21'
    $candidates += 'D:\Java-Environment\JDK'
    $candidates += 'C:\Program Files\Java\jdk-21'
    $candidates += (Get-ChildItem 'D:\develop_tools\Java' -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
        ForEach-Object FullName)
    $candidates += (Get-ChildItem 'C:\Program Files\Java' -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
        ForEach-Object FullName)
    foreach ($c in $candidates) {
        if (-not $c) { continue }
        if (Test-Path (Join-Path $c 'bin\java.exe')) { return $c }
    }
    return $null
}

# ---------- 1. 挑端口 ----------
$port = 0
$already = $false
foreach ($p in $portFrom..$portTo) {
    $state = Get-PortState $p
    if ($state -eq 'java') { $port = $p; $already = $true; break }
    if ($state -eq 'free') { $port = $p; break }
}

if ($port -eq 0) {
    Write-Host "[x] $portFrom-$portTo 全部被占用，没找到可用端口。" -ForegroundColor Red
    Write-Host '    可以先关掉占端口的程序，或改本脚本里的 $portFrom / $portTo。'
    Read-Host '按回车关闭'
    exit 1
}

$url = "http://127.0.0.1:$port/viewer/index.html"

if ($already) {
    Write-Host "[i] 后端已经在 $port 端口运行，直接打开页面…" -ForegroundColor Green
    Start-Process $url
    exit 0
}

if ($port -eq $portFrom) {
    Write-Host "[i] 使用端口 $port" -ForegroundColor Green
} else {
    Write-Host "[i] $portFrom 端口被别的程序占用，自动改用 $port" -ForegroundColor Yellow
}

# ---------- 2. 找 JDK ----------
$jdk = Find-Jdk
if (-not $jdk) {
    Write-Host '没找到 Java。请安装 JDK 21 并设置 JAVA_HOME，或改本脚本里的 Find-Jdk 候选目录。' -ForegroundColor Red
    Read-Host '按回车关闭'
    exit 1
}

# ---------- 3. 第一次启动、或者带 build 参数时先打包 ----------
$needBuild = (-not (Test-Path $jar)) -or ($args -contains 'build')
if ($needBuild) {
    Write-Host '正在打包后端，稍等一下…'
    $maven = 'D:\develop_tools\Maven\apache-maven-3.10.3\bin\mvn.cmd'
    $env:JAVA_HOME = $jdk
    Push-Location $backendDir
    try {
        if (Test-Path $maven) { & $maven -q '-Dmaven.test.skip=true' package }
        else { & (Join-Path $backendDir 'mvnw.cmd') -q '-Dmaven.test.skip=true' package }
        if ($LASTEXITCODE -ne 0) { throw "打包失败（退出码 $LASTEXITCODE）" }
    } catch {
        Write-Host "打包失败：$_" -ForegroundColor Red
        Pop-Location
        Read-Host '按回车关闭'
        exit 1
    }
    Pop-Location
    Write-Host '打包完成。' -ForegroundColor Green
}

# ---------- 4. 启动后端 ----------
# 工作目录必须是 backend：前端目录 /viewer/** 是按上一级 ../frontend 找的
Write-Host "正在端口 $port 上启动后端，日志显示在新开的「清月后端」窗口里，关掉那个窗口就停止服务。"
Start-Process -FilePath (Join-Path $jdk 'bin\java.exe') `
    -ArgumentList @('-jar', $jarRel, "--server.port=$port") `
    -WorkingDirectory $backendDir | Out-Null

# ---------- 5. 等端口就绪，最多 60 秒 ----------
$deadline = (Get-Date).AddSeconds(60)
while ((Get-Date) -lt $deadline) {
    if ((Get-PortState $port) -eq 'java') {
        Write-Host "[√] 后端已启动：$url" -ForegroundColor Green
        Start-Process $url
        exit 0
    }
    Start-Sleep -Milliseconds 700
}

Write-Host '[x] 等了 60 秒还没起来。可能端口又被别的程序抢走了，或者后端启动报错，请看「清月后端」窗口。' -ForegroundColor Red
Read-Host '按回车关闭'
exit 1
