# 构建与安装

已验证的环境为 Windows 11、x86_64 Ubuntu WSL2、Android NDK r30、OpenJDK 17 和 QEMU TCG。编译与签名针对本地调试。

## 来宾镜像

构建桌面 APK 时，需把对应的 `guest-manifest.txt` 放到 `out/phase0/`。仓库的 `guest/guest-manifest.txt` 锁定五个文件的长度与 SHA-256。配套镜像 ZIP 保持原样导入。 [上游基础镜像及对应源码](https://github.com/1vcian/Vetro/releases/tag/image-160cb2d) · [PocketVM 发行页](https://github.com/wam006128/PocketVM/releases)

## Android 构建

在 WSL 安装构建工具，包括 `git`、`make`、`gcc`、`g++`、`autoconf`、`automake`、`libtool-bin`、`pkgconf`、`flex`、`bison`、`gettext`、`rsync`、`unzip`、`meson`、`ninja-build`、`python3-mako`、`python3-yaml`、`python3-venv`、`openjdk-17-jdk-headless`、`aapt`、`android-framework-res`、`android-sdk-platform-23`、`apksigner`、`zipalign`、`openssl` 和 `curl`。

从 Google 获取 Android NDK r30 Linux x86_64 ZIP，并将 R8 8.10.21 JAR 放到 `.local/downloads/r8-8.10.21.jar`。构建脚本会核验归档摘要。 [NDK](https://developer.android.com/ndk/downloads) · [R8 8.10.21](https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.10.21/r8-8.10.21.jar)

```powershell
New-Item -ItemType Directory -Force out/phase0 | Out-Null
Copy-Item -LiteralPath guest/guest-manifest.txt -Destination out/phase0/guest-manifest.txt
pwsh -File scripts/Build-Phase0Native.ps1 -NdkZip 'D:\Downloads\android-ndk-r30-linux.zip' -Jobs 8
wsl.exe -d Ubuntu --exec bash scripts/package-phase0-probe.sh --desktop --sign
```

APK 输出到 `out/phase0/pocketvm-android15-debug.apk`。上面的命令会创建或使用当前构建环境的调试签名。覆盖安装要求新旧 APK 使用相同签名。若要在 x86_64 Android 宿主测试，构建额外的 x86_64 引擎并打包两套库。

```powershell
$buildDirectory = (Get-Content -LiteralPath .local/wsl-build-dir.txt -Raw).Trim()
wsl.exe -d Ubuntu --exec bash scripts/build-phase0-native.sh $buildDirectory 8 x86_64
wsl.exe -d Ubuntu --exec bash scripts/package-phase0-probe.sh --desktop --sign --with-x86_64
```

可从 `phase0-probe/build-apk.sh` 查看 APK 资源与签名流程。来宾诊断包源码位于 `scripts/region-fixture/`。使用同一签名和经过核验的同一来宾诊断 APK 有利于保留测试数据并复测旧档案。

## 安装与导入

1. 在 Android 11 或更新的测试环境安装生成的 APK。
2. 打开 PocketVM，点「导入镜像」，选 `pocketvm-android15-guest.zip`。
3. 核验完成后点「启动 Android」，等待桌面出现。
4. 从来宾顶端下拉两次，点齿轮进入设置，点来宾 Home 键返回。
5. 通过「停止」等待写盘完成后再退出。
