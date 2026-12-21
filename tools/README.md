# PadDesk 本机工具链

本目录是**电脑端（本机）**的开发与打包工具链；平板只负责安装/运行，不在平板上编译或打包。

## 目录

```text
tools/
├─ paddesk-tool           Python 3 CLI：env / new / validate / pack / inspect / discover / pair / deploy / modules / logs / remove
├─ lan-test-peer.py       局域网协议 v1 测试对端（发现/配对/会话/RPC/流背压/模拟主机）
├─ sdk/aidl/...           插件 AIDL 契约（IPadDeskPlugin / IPadDeskPluginCallback）
├─ templates/
│  ├─ web-module/         网页模块模板
│  └─ plugin-module/      插件模板（含本机有界构建脚本 build.sh）
└─ out/                   .pdpkg 默认输出目录
```

本机依赖（路径可用环境变量 `PAD_TOOLCHAIN` / `ANDROID_SDK` / `JAVA_HOME` 覆盖）：

- JDK 17：`$TOOLCHAIN/jdk-17`
- Android SDK：`$TOOLCHAIN/android-sdk`（`android-34`、`build-tools/34.0.0`）
- adb：`$TOOLCHAIN/android-sdk/platform-tools/adb`

## 常用命令

```bash
TOOL=tools/paddesk-tool

$TOOL env
$TOOL new local.myweb --type web --name "我的网页模块" --dir ~/pad-work/local.myweb
$TOOL new local.myplugin --type plugin --name "我的插件" --package local.myplugin --dir ~/pad-work/local.myplugin
$TOOL validate ~/pad-work/local.myweb
$TOOL pack ~/pad-work/local.myweb
$TOOL inspect tools/out/local.myweb-1.0.0.pdpkg

# 无线部署（需要 Python cryptography；首次先配对一次）
$TOOL discover
$TOOL pair <ip> <port> --pin <6位PIN>
$TOOL deploy ~/pad-work/local.myweb
$TOOL modules --json
$TOOL logs --lines 80
$TOOL remove local.myweb
```

插件模板构建（不运行 Gradle，限制内存与优先级）：

```bash
cd ~/pad-work/local.myplugin
sh build.sh
# 输出 build/plugin-debug.apk
```

局域网协议自测（需要 Python 3 与 `cryptography`）：

```bash
python3 tools/lan-test-peer.py discover                 # UDP 45892 发现设备
python3 tools/lan-test-peer.py pair <ip> <port>         # 对端发起 PIN 配对
python3 tools/lan-test-peer.py test <ip> <port>         # 握手/RPC/幂等/流背压/错误码自测
python3 tools/lan-test-peer.py probe <ip> <port>        # 撤销后应返回 PAD-NET-009
python3 tools/lan-test-peer.py mock-host --port 45893   # 模拟主机（配合 adb reverse 测试 PadDesk 主动配对/连接）
```

## 规范

- 插件开发与打包规范：`docs/PLUGIN_SDK.md`
- 局域网/配对规范：`docs/LAN_PROTOCOL.md`
- 摄像头/麦克风/亮度/传感器规范：`docs/DEVICE_SERVICES.md`
- 总规范：`docs/FRAMEWORK_SPEC.md`
