# 构建 libqatfork.so（NDK clang）—— 老安卓车机的 bionic 兼容 shim
#
#   arm64-v8a   ：只有 __register_atfork（Android 5.x 的 64 位车机用），API 21 编译。
#   armeabi-v7a ：__register_atfork + qlegacy_compat.c 里 Android 4.1~4.4 缺的 20 个符号，
#                 必须按 API 16 编译 —— NDK r24 起最低只到 API 19/21，所以这一半要用
#                 r21~r23 的 NDK（-LegacyNdkPath）。
#
# 编完后对 armeabi-v7a 的 libovmsink.so / libusbio.so 跑 patch_legacy_elf.py：
# 补 DT_HASH、把 libqatfork.so 写进 DT_NEEDED（已打过补丁则空操作）。
#
# 用法：
#   .\build.ps1
#   .\build.ps1 -NdkPath D:\Android\ndk\26.3.11579264 -LegacyNdkPath D:\Sdk\ndk\21.4.7075529
#
# 产物直接覆盖 source/app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libqatfork.so，
# Gradle 打包时自动进 APK（injectIccoaDex 不插手 jniLibs）。

param(
    [string]$NdkPath = "D:\Android\ndk\26.3.11579264",
    [string]$LegacyNdkPath = "D:\Sdk\ndk\21.4.7075529",
    [string]$JniLibs = "..\..\source\app\src\main\jniLibs"
)

$ErrorActionPreference = "Stop"
$bin = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path $bin)) { throw "找不到 NDK toolchain：$bin（先 sdkmanager 装 ndk;26.3.11579264）" }
$legacyBin = Join-Path $LegacyNdkPath "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path $legacyBin)) { throw "找不到支持 API 16 的 NDK：$legacyBin（需要 r21~r23，例如 ndk;21.4.7075529）" }

$v7a = Join-Path $JniLibs "armeabi-v7a"

& "$bin\aarch64-linux-android21-clang.cmd" -shared -fPIC -O2 `
    -o (Join-Path $JniLibs "arm64-v8a\libqatfork.so") (Join-Path $PSScriptRoot "qatfork.c")
if ($LASTEXITCODE -ne 0) { throw "arm64-v8a 编译失败" }

# --hash-style=both：4.x 加载器只认 DT_HASH；-fno-builtin：别让编译器把 strlen 等替换成内建实现。
& "$legacyBin\clang.exe" --target=armv7a-linux-androideabi16 -shared -fPIC -O2 `
    -fno-stack-protector -fno-builtin `
    "-Wl,--hash-style=both" "-Wl,--no-undefined" "-Wl,-soname,libqatfork.so" `
    -o (Join-Path $v7a "libqatfork.so") `
    (Join-Path $PSScriptRoot "qatfork.c") (Join-Path $PSScriptRoot "qlegacy_compat.c")
if ($LASTEXITCODE -ne 0) { throw "armeabi-v7a 编译失败" }
& "$legacyBin\llvm-strip.exe" --strip-unneeded (Join-Path $v7a "libqatfork.so")

foreach ($lib in "libovmsink.so", "libusbio.so") {
    & python (Join-Path $PSScriptRoot "patch_legacy_elf.py") (Join-Path $v7a $lib)
    if ($LASTEXITCODE -ne 0) { throw "$lib 打补丁失败" }
    & python (Join-Path $PSScriptRoot "patch_legacy_elf.py") --verify (Join-Path $v7a $lib)
    if ($LASTEXITCODE -ne 0) { throw "$lib 校验失败" }
}

Get-ChildItem (Join-Path $JniLibs "arm64-v8a\libqatfork.so"), (Join-Path $v7a "libqatfork.so") |
    ForEach-Object { "built: $($_.FullName) ($($_.Length) B)" }
