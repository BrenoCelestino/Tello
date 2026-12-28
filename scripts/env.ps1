$Root = Split-Path -Parent $PSScriptRoot
$Tools = Join-Path $Root ".tools"
$Cache = Join-Path $Root ".cache"

$env:JAVA_HOME = Join-Path $Tools "jdk21"
$env:NODE_HOME = Join-Path $Tools "node24"
$env:ANDROID_HOME = Join-Path $Tools "android-sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = Join-Path $Cache "android"
$env:GRADLE_USER_HOME = Join-Path $Cache "gradle"
$env:npm_config_cache = Join-Path $Cache "npm"
$env:PIP_CACHE_DIR = Join-Path $Cache "pip"
$env:TEMP = Join-Path $Cache "tmp"
$env:TMP = Join-Path $Cache "tmp"
$env:XDG_CONFIG_HOME = Join-Path $Cache "rea\config"
$env:XDG_CACHE_HOME = Join-Path $Cache "rea\cache"
$env:XDG_DATA_HOME = Join-Path $Cache "rea\data"
$env:HOME = Join-Path $Cache "home"
$env:USERPROFILE_ISOLATED = $env:HOME
$env:REA_JADX_MCP_JAR = Join-Path $Tools "jadx-headless-mcp-0.7.1-all.jar"
$env:REA_APKTOOL_PATH = Join-Path $Tools "apktool\apktool.bat"
$env:REA_APKTOOL_COMMAND = $env:REA_APKTOOL_PATH
$env:GRADLE_OPTS = "-Dorg.gradle.daemon=false -Djava.io.tmpdir=$($env:TMP)"

$PrependedPaths = @(
    (Join-Path $Root ".venv\Scripts"),
    (Join-Path $env:JAVA_HOME "bin"),
    $env:NODE_HOME,
    (Join-Path $Tools "gradle\bin"),
    (Join-Path $Tools "apktool"),
    (Join-Path $Tools "rea-cli\node_modules\.bin"),
    (Join-Path $env:ANDROID_HOME "cmdline-tools\latest\bin"),
    (Join-Path $env:ANDROID_HOME "platform-tools"),
    (Join-Path $env:ANDROID_HOME "build-tools\35.0.0")
)

$env:PATH = ($PrependedPaths -join ";") + ";" + $env:PATH
