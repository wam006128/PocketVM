# Phase 0 依赖与许可

| 代码或工具 | 实测版本或来源 | 许可证依据 |
| --- | --- | --- |
| QubeVM Android 移植和 JNI | `071aa74ff49c1699a91c65d527981fcc84a44a1c` | 项目包含 GPL-3.0 文本和不同许可证的第三方文件。 [源码](https://github.com/rhn-1k/QubeVM/tree/071aa74ff49c1699a91c65d527981fcc84a44a1c) |
| QEMU 及默认键盘映射资源 | `11.1.4` | QEMU 主体按 GPLv2 发布，组件按对应文件声明。 [上游说明](https://www.qemu.org/docs/master/about/license.html) |
| GLib | `2.90.2` | 以 GLib 源码各组件许可证为准。 [GNOME 发布归档](https://download.gnome.org/sources/glib/2.90/) |
| libffi 与 Pixman | `3.8.3`、`0.46.4` | 源码分别携带 `LICENSE` 和 `COPYING`。 [libffi 发布](https://github.com/libffi/libffi/releases/tag/v3.8.3) · [Pixman 发布](https://www.cairographics.org/releases/) |
| libslirp、libepoxy、virglrenderer | `4.9.8`、`1.5.10`、`1.3.0` | libslirp 携带 `LICENSE`，libepoxy 和 virglrenderer 携带 `COPYING`。 [libslirp](https://gitlab.freedesktop.org/slirp/libslirp) · [libepoxy](https://github.com/anholt/libepoxy) · [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer) |
| dtc/libfdt 与 Meson 子项目 | 版本来自归档自带的 `.wrap` | 复现时保留 `.wrap`、源码归档或提交与对应许可证。 [QEMU dtc 包配置](https://gitlab.com/qemu-project/qemu/-/blob/v11.1.4/subprojects/dtc.wrap) |
| Android NDK 与 D8 | `30.0.16248370`、`8.10.21` | NDK 使用 Google SDK 许可及包内通知。D8 属于 R8 开源项目。 [Android NDK](https://developer.android.com/ndk/downloads) · [R8 许可证](https://r8.googlesource.com/r8/+/refs/heads/main/LICENSE) |

`scripts/fetch-phase0-sources.sh` 列出主要源码归档的来源与哈希。原生构建叠加锁定提交中的 QubeVM 补丁。当前 APK 用于本地测试。公开分发前应完成组件级许可核验，将适用的版权声明、许可证、完整对应源代码与构建资料和二进制一起提供。


## 0.4 的来宾镜像及对外发布范围

PocketVM 使用 Vetro 公开的 160cb2d 镜像，系统配置经过重新封装。来宾的各组件沿用上游许可证。Vetro 发行的 gpl-sources-160cb2d.tar 含对应内核和 GPL／LGPL 源码。镜像准备脚本使用同一发行清单及固定 Vetro 源码版本的磁盘组装函数。 [Vetro 镜像、源码与许可](https://github.com/1vcian/Vetro/releases/tag/image-160cb2d)

PocketVM 的本地调试 APK 同时使用 QubeVM 移植层与 QEMU。构建把 QubeVM 附加代码编译进 QEMU 库。上游分别声明 GPLv3 和 GPLv2，当前公开仓库提供 PocketVM 源码及独立来宾镜像，组合 APK 的分发许可待确认。上游组件保留各自的版权和许可声明。 [QubeVM 许可证](https://github.com/rhn-1k/QubeVM/blob/071aa74ff49c1699a91c65d527981fcc84a44a1c/COPYING) · [QEMU 许可证](https://www.qemu.org/docs/master/about/license.html)