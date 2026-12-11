# PocketVM

PocketVM 是 Android 上的全系统虚拟机实验项目。它在独立来宾中启动 ARM64 Android 15，提供桌面、触控、暂停、恢复和关机，适合离线测试 Android 系统行为、应用本地化和自有定位功能。

## 运行原理

1. **虚拟机引擎**　宿主 APK 在非导出的应用进程中加载 QubeVM 的 JNI 接口和 QEMU。QEMU 使用 TCG 模拟 ARM64 CPU、显示、键盘、触控和磁盘。当前构建不依赖 KVM。
2. **来宾系统**　从 Android 文件选择器导入 Vetro Android 15 ZIP。PocketVM 检查各镜像文件的 SHA-256，在应用私有存储中使用只读基础盘和独立的 QCOW2 写入层。
3. **画面和输入**　PocketVM 通过私有 UNIX 套接字连接 QMP，读取来宾画面，并把触控和按键映射到虚拟设备。
4. **地区测试**　选择巴黎、东京或纽约后，来宾切换时区、系统语言、日期、数字和货币格式。桌面、快捷设置和设置可单独显示简体中文。位置来自 Android 来宾中带模拟标记的专用测试提供者。关闭模拟可恢复原时区与语言。

## 0.4 验证范围

| 功能 | 结果 |
| --- | --- |
| Android 15 启动、触控打开设置、Home 返回桌面 | 已在电脑 Android 宿主中运行 PocketVM APK 实测 |
| 三地档案及来宾应用格式回读 | 已实测切换、恢复和异常回滚 |
| 关机后重启、巴黎档案恢复、暂停与恢复 | 已实测 |
| 无 Root ARM64 实体手机上的完整启动与性能 | 待验证 |
| 公网、VPN 切换、断线保护、通用应用定位 | 待验证 |

当前构建禁用来宾网卡。Vetro 测试镜像内含 microG，该版本的 SELinux 为 permissive。请在测试实例中使用合成数据。对应的上游镜像、源码和许可证可从 Vetro 发行页获取。 [Vetro Android 15](https://github.com/1vcian/Vetro/releases/tag/image-160cb2d)

## 获取和构建

本仓库公开 PocketVM 0.4 的应用源码、诊断组件和构建脚本。可用附件及校验值见发行页。APK 中的 QEMU 加载库包含移植项目的附加代码，当前 APK 的合并分发许可仍待确认。 [发行页](https://github.com/wam006128/PocketVM/releases)

- [构建与安装说明](docs/build.md)
- [测试方法与结果](docs/validation.md)
- [依赖、版权与许可](docs/dependencies.md)
- [应用源码](phase0-probe/src/dev/pocketvm/phase0)
- [构建脚本](scripts)
