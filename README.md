# PadDesk · 旧平板模块化能力宿主框架

> 把一台 Android 7.1 旧平板变成**可独立安装模块的桌面摆件与设备能力宿主**：框架只负责显示、切换、发现与能力仲裁，所有业务功能都是可插拔的独立模块。

- 当前版本：`0.15.0`（API Level 1，模块清单 Schema v1，规范基线 v1.11）
- 目标设备：希沃 XP22A（Android 7.1.2 / API 25 / 2GB RAM / 非 root / arm64-v8a）
- 渲染内核：内嵌 Mozilla GeckoView 131（不依赖系统 WebView）
- 展示页：[`docs/index.html`](docs/index.html)（可本地打开，也可开启 GitHub Pages 分享）

---

## 一、为什么做这个框架

这台平板的系统 WebView 停留在厂商签名的 72 版本且无法升级，常规混合应用难以运行；同时旧平板性能与存储有限，如果把功能全部写死在一个应用里，后续每加一个能力都要改核心、重新发版，也无法独立卸载或替换。

PadDesk 的做法是**契约先行、核心稳定、能力外置**：

1. **核心稳定，能力外置**：框架核心只负责生命周期、模块管理、权限、事件、存储、界面宿主、恢复与诊断；业务功能全部是模块。
2. **契约先行**：模块清单、权限、能力、通信协议、错误码、版本规则先标准化，再实现功能。
3. **默认拒绝**：模块默认没有任何敏感权限；系统能力、局域网、输入、媒体访问必须显式声明并经用户授权。
4. **隔离优先**：每个网页模块拥有独立本地来源（随机令牌 + HttpOnly Cookie + CSP + 沙箱 iframe），单个模块崩溃或删除不影响框架和其他模块。
5. **本地优先、离线可用**：无网络时框架和本地模块正常工作；局域网能力可选且可关闭。
6. **可独立安装、升级、回滚、卸载**：模块、插件、主题都是独立包，拥有独立版本与私有数据。
7. **资源有边界**：面向 2GB 内存旧平板，构建与运行时都限制内存与优先级。
8. **可诊断**：统一错误码、审计日志、环形运行日志与诊断页，不出现“黑盒白屏”。

---

## 二、成果总览

| 维度 | 成果 |
|---|---|
| 规范体系 | 4 份正式规范（框架总规范 / 局域网协议 / 设备服务 / 插件 SDK，约 1800 行）+ 3 个机器可校验契约（清单 Schema、权限目录、错误码表） |
| 框架实现 | 23 个 Java 核心类（约 8700 行）+ 内置 Web Shell（约 1900 行） |
| 权限与错误码 | 53 项标准权限、12 个错误码域共 63 个标准错误码 |
| 模块体系 | 支持 `web` / `app` / `plugin` / `bridge` / `theme` 五种模块类型；`web`、`app` 可用，`plugin` 可发现授权与 AIDL 调用；`web` 模块支持全屏与主页小部件两种展示模式 |
| 局域网运行时 | LAN Protocol v1：发现、TLS 1.2 指纹固定、PIN 配对、双向认证会话、RPC 幂等限流、流通道背压、重连退避；含局域网 Web 代理能力 `network.webproxy.open` |
| 设备能力 | 传感器、亮度/自动亮度、MediaProjection 录屏帧流、麦克风 PCM、摄像头预览/拍照、音频播放/录音、编码器查询 |
| 工具链 | 本机 `paddesk-tool`（env/new/validate/pack/inspect/discover/pair/deploy/modules/logs/remove）、模块与插件模板、AIDL 契约、协议测试对端 `lan-test-peer.py` |
| 示例模块 | `clock`（桌面时钟，web）、`chat`（Chatbox 应用，app）、`macrodeck`（Macro Deck 3 宏键盘面板，web） |
| 主页小部件 | 0.6.0 新增：`ui.defaultMode="widget"`，支持展开全屏、可见性通知、按需自动重载与差异更新；0.11.0 改为 16 列自由尺寸单页网格；0.12.0 扩展为 16 列 × 8 行（`w` 1–16、`h` 1–8），左上内置时间日期小部件 4×2，第 1 行第 16 列保留给右上角在线/菜单，模块卡片行固定底部，溢出保留为卡片；0.13.0 新增桌面编辑模式（长按虚线网格、拖动移动、布局持久化与重置） |
| 模块联动（0.15.0） | `provides` 能力自描述（`title`/`description`/`whenToUse`/`parameters`/`returns`/`examples`/`linkable`）+ `core.module.link` 权限 + `PadDesk.capabilities.list()/describe()` 能力目录 + 首次联动 Shell 手动确认与授权存储（`links.json`、菜单「模块联动」查看/撤销），语音确认预留 0.16.0 |
| 显示设置 | 0.10.0 新增：Shell「设置 → 屏幕亮度」，含手动亮度、自动亮度、息屏时间、睡眠模式（定时最低亮度）、模拟息屏显示（低亮度黑底时钟）；框架不再无条件常亮 |
| 无线模块部署 | 0.9.0 新增：电脑端经 P3 局域网加密通道配对后，直接上传并原子安装/更新/移除 web 模块（`module.deploy` / `module.inspect` 能力、`module.*` RPC 与 `module.package` 流），不依赖 ADB 与安卓系统；框架 APK 自身 OTA 仍需系统安装确认 |
| 真机验证 | 在 XP22A 上完成配对/重配/撤销、会话认证、RPC、流 pause/resume、平板主动配对 mock-host 验证（`lan-test-peer.py` 11/11 通过）；0.6.0 完成多小部件隔离、展开/返回、可见性、自动重载与超限回退卡片验证；0.9.0 完成无线配对请求 `module.deploy/module.inspect`、`paddesk-tool modules/logs/deploy/remove` 对米家模块与临时测试模块的真机验证 |

---

## 三、总体架构

```
┌──────────────────────────────────────────────────────────────┐
│                         UI Shell                            │
│  首页 / 模块容器 / 系统栏 / 权限弹窗 / 诊断页 / 多窗口管理     │
└───────────────┬──────────────────────────────┬───────────────┘
                │ JS Bridge / RPC              │ Surface / Intent
┌───────────────▼──────────────────────────────▼───────────────┐
│                     Framework Core                          │
│ 模块管理 | 包校验 | 生命周期 | 权限/能力代理 | 事件总线        │
│ 配置/状态/文件存储 | 本地服务 | 调度/后台 | 日志/恢复/诊断     │
│ 显示/输入/媒体/网络/设备会话抽象（接口层，不含具体实现）        │
└───────┬───────────────────────┬───────────────────────┬──────┘
        │ AIDL / Binder / Intent │ HTTP/WS (loopback)    │ RPC/Stream (LAN)
┌───────▼─────────┐   ┌───────────▼─────────┐   ┌─────────▼──────────┐
│  Native Plugins │   │    Web Modules      │   │  Bridge Modules    │
│ (独立 APK 插件) │   │ (隔离本地网页模块)   │   │ (局域网/远端适配)   │
│ 输入/录屏/媒体   │   │ 时钟/面板/控制栏     │   │ 副屏/Deck/远程设备  │
└─────────────────┘   └─────────────────────┘   └────────────────────┘
        │
┌───────▼──────────────────────────────────────────────────────┐
│  External Apps / Remote Peers (PC、手机、其他平板、局域网设备)  │
└──────────────────────────────────────────────────────────────┘
```

### 进程模型

- **主进程**：UI Shell、Framework Core、本地回环服务。
- **Gecko 渲染进程**：网页模块与 Shell 页面运行在 GeckoView 中；每个模块使用独立来源（origin）与沙箱。
- **插件进程**：原生插件为独立 APK，运行在各自进程/服务中，通过 AIDL/Binder 或受控 Intent 通信。
- **外部应用进程**：`app` 类型模块启动的外部 APK，框架只通过标准 Intent 交互。
- **远端设备**：通过局域网协议连接，按 `Peer`（对端）管理。

---

## 四、规范体系（正式基线 v1.11）

| 文档 | 内容 |
|---|---|
| [`docs/FRAMEWORK_SPEC.md`](docs/FRAMEWORK_SPEC.md) | 框架总规范：设计原则、分层架构、命名、模块体系、权限与能力模型、核心服务契约、JS Bridge、主页小部件模式、插件 ABI、LAN 协议、显示/输入/媒体/亮度/传感器服务、存储、安全、恢复、版本兼容、工程验收、扩展规则、实施路线 |
| [`docs/LAN_PROTOCOL.md`](docs/LAN_PROTOCOL.md) | 局域网协议 v1.1：发现、设备身份与密钥、PIN 配对状态机、信任存储、会话握手与认证、消息信封与 RPC、流通道、权限映射、错误码与验收 |
| [`docs/DEVICE_SERVICES.md`](docs/DEVICE_SERVICES.md) | 摄像头、麦克风、屏幕亮度/自动亮度、传感器（加速度/陀螺仪/环境光等）标准调用规范 |
| [`docs/PLUGIN_SDK.md`](docs/PLUGIN_SDK.md) | 插件 ABI、AIDL 契约、`.pdpkg` 包格式、本机开发/打包/签名流程 |
| [`spec/manifest.schema.json`](spec/manifest.schema.json) | 模块清单 `manifest.json` v1 的机器可校验 Schema |
| [`spec/permissions.json`](spec/permissions.json) | 53 项标准权限目录与风险等级 |
| [`spec/error-codes.json`](spec/error-codes.json) | 12 个域共 63 个统一错误码 |

---

## 五、已实现能力

### 5.1 核心加固（P1）

- 清单校验与版本兼容（`minFramework` / `maxFramework` / `minApiLevel` / `schemaVersion`）
- 核心 API 令牌保护；每个网页模块独立本地来源：随机令牌 + HttpOnly Cookie + CSP + 沙箱 iframe
- JS Bridge：`PadDesk.info/config/capability/home/on/off/stream.read`
- 权限默认拒绝与框架内授权弹窗，授权结果持久化
- 每模块原子 JSON 配置存储（模块私有数据互不可见）
- 环形运行日志、审计日志 `audit.log`、诊断页
- GeckoView 会话崩溃自动恢复、沉浸式全屏、开机自启接收器

### 5.2 网页模块 JS Bridge（v1）

```js
await PadDesk.info();                                   // 模块信息
await PadDesk.config.get('key');                        // 读取模块私有配置
await PadDesk.config.set('key', { a: 1 });              // 原子持久化写入
await PadDesk.capability.invoke('core.diag.ping', {});  // 调用已声明且授权的能力
await PadDesk.capability.invoke('sensors.read', { type: 'accelerometer' });
await PadDesk.capability.invoke('network.status', {});  // 需 core.net.lan
await PadDesk.capability.invoke('network.rpc', { peerId: 'pc-xxxx', method: 'net.echo', params: {} });
const off = PadDesk.on('core.sensors.data', (payload) => {}); // 订阅事件，返回取消函数
await PadDesk.stream.read(streamId);                    // 读取录屏/麦克风/摄像头数据块
PadDesk.home();                                         // 全屏：返回框架首页；小部件：展开为全屏
const offVis = PadDesk.visibility.on((visible) => {});  // 小部件被遮挡/恢复可见
PadDesk.visibility.isVisible();                         // 当前是否可见
```

### 5.3 插件体系基础（P2）

- 扫描已安装的插件 APK 并校验 `assets/paddesk/manifest.json`
- 首次发现时在框架内提示授权（展示框架权限、系统权限、提供能力），确认结果持久化到 `plugins.json`
- 通过 AIDL `IPadDeskPlugin` 绑定插件服务并调用能力（`example.echo` 已真机验证）
- 支持撤销授权、跳转系统权限设置、插件死亡记录
- 权限/能力/插件事件写入审计日志 `audit.log`，提供“插件管理”页

### 5.4 局域网运行时（P3，LAN Protocol v1）

- **发现**：UDP 45892 广播 + mDNS/NSD（`_paddesk._tcp.`）+ 手动连接
- **安全通道**：TLS 1.2 控制通道，ECDSA P-256 自签证书 + 公钥指纹固定
- **配对**：6 位 PIN 配对与框架内首次确认；120 秒窗口、5 次失败锁定 5 分钟、3 次认证失败退避 30 秒
- **信任存储**：`files/framework/trust/peers.json` 原子写；长期 token 仅存私有 `secrets.json`，日志只出现哈希前缀
- **会话**：两轮 `hello` / `welcome` 认证，心跳与断线重连（1/2/5/15/30 秒退避）
- **RPC**：幂等缓存与速率限制；流通道采用 24 字节帧头，支持 `stream.pause/resume` 背压
- **管理界面**：“局域网”页支持开关、配对窗口、发现列表、配对确认弹窗、已配对设备连接/撤销/RPC 测试、会话与流统计
- **事件与能力**：`network.*` 模块能力与 `core.net.*` 事件；明文兼容模式默认关闭
- **局域网 Web 代理**：`LanWebProxy` 提供受控本机回环代理（固定外壳端口 45890），模块清单声明 `network.hosts/ports/protocols` 并经 `core.net.lan` 授权后，CSP 才放行对应局域网地址

### 5.5 设备能力运行时（P4，内置过渡实现）

- `SensorService`：可用性查询、订阅/退订、单次读取；缺失传感器返回 `PAD-SEN-001`
- `DisplayService`：窗口亮度、系统亮度/自动亮度、`MediaProjection` 录屏 JPEG 帧流
- `MediaService`：麦克风 PCM 流、摄像头预览流与拍照、音频播放、录音、编码器查询
- 占用冲突返回 `PAD-MED-002`；首次使用引导系统权限；运行中通知栏显示麦克风/摄像头/录屏提示
- 进程内事件总线（`PadDesk.on/off`）与有界字节流通道（Base64 分块）

### 5.6 主页小部件模式（0.6.0）

- **标准先行**：`ui.defaultMode` 新增 `"widget"`；`ui.widget { w, h, expandable, refresh }` 仅 `web` 模块可用，`schemaVersion` 保持 1 向后兼容
- **自由网格（0.12.0）**：小部件区固定 16 列 × 8 行单页网格，`w` 1–16、`h` 1–8（默认 4×2），左上 4×2 为框架内置时间日期小部件，第 1 行第 16 列保留给在线/菜单，其余按 `order` 行优先首次适配放置；模块行固定底部；空间不足保留为卡片并提示
- **宿主行为**：Shell 在模块卡片上方嵌入小部件；已有 iframe 按模块 ID 差异更新，不重复重建
- **编辑模式（0.13.0）**：长按网格空白/小部件标题栏进入编辑，显示 8×16 虚线网格，可拖动移动小部件并吸附网格，非法位置回弹，布局保存到本地存储，菜单可重置
- **隔离不变**：小部件复用网页模块的独立来源、随机令牌、HttpOnly Cookie、CSP 与 Bridge，不新增权限
- **交互**：支持“展开”按钮进入全屏；`PadDesk.home()` 在全屏中返回首页、在小部件中展开全屏；关闭全屏时若同模块仍有小部件则不销毁模块资源
- **可见性与刷新**：被全屏/管理页遮挡时 Shell 推送 `paddesk-visibility`，Bridge 提供 `PadDesk.visibility.isVisible/on`；`refresh` 仅在可见时按最小 10 秒间隔自动重载
- **多 iframe 路由**：RPC 与 `home()` 按 `event.source` 映射到 `{moduleId, origin, mode}` 并校验 `event.origin`，不信任模块自报身份
- **错误码**：`/api/open?id=<id>&mode=widget` 对未声明小部件的模块返回 `PAD-MOD-010`，非法 `mode` 返回 `PAD-MOD-002`

### 5.7 无线模块部署（0.9.0）

- **目标**：电脑（Windows/Linux/macOS）与平板在同一局域网时，无需 ADB、无需安卓系统能力即可无线安装/更新/移除网页模块
- **能力与授权**：新增 `module.deploy`（写入）与 `module.inspect`（只读列表/日志），配对请求时由平板弹窗确认并授予
- **流程**：`module.deploy.begin` 预登记大小与 SHA-256 → `stream.open(module.package)` 分帧上传 → `module.deploy.commit` 校验并原子替换 → `module.deploy.abort` / `module.remove`
- **包校验**：ZIP 路径安全、最多 512 文件、解压总量 ≤64MB、必须包含 `manifest.json` 与 `checksums.sha256` 且校验覆盖全部文件；清单规则与 `paddesk-tool validate` 一致；当前仅支持 `web` 模块，拒绝降级（`PAD-PKG-005`）
- **原子安装**：解压到 `PadDesk/staging/work-<uploadId>`，旧目录移到 `backup-<uploadId>` 后重命名替换，失败回滚；部署与移除写入审计日志
- **工具链**：`paddesk-tool discover / pair / deploy / modules / logs / remove`，状态文件默认 `~/.paddesk_lan_peer.json`，依赖 Python `cryptography`
- **框架 OTA**：非 root 设备无法静默安装 APK，框架自身升级仍由用户确认系统安装；无线 OTA 作为后续独立流程

### 5.8 显示设置（0.10.0）

- **入口**：Shell 顶部「设置」→「屏幕亮度」，状态保存到 `files/framework/display.json`
- **手动调节**：0–255 亮度滑块，写系统亮度（需 `WRITE_SETTINGS`，未授权时退化为窗口亮度）
- **自动亮度**：切换系统自动亮度模式，要求存在环境光传感器且已授予 `WRITE_SETTINGS`
- **息屏时间**：15 秒 / 30 秒 / 1 / 2 / 5 / 10 / 30 分钟 / 永不；框架启动时不再强制 `FLAG_KEEP_SCREEN_ON`
- **睡眠模式**：设定开始/结束时段，时段内自动降到最低亮度并保持常亮设置，息屏时间仍按上方设置生效，结束后恢复用户亮度
- **息屏显示**：静置达到息屏时间后以最低亮度显示黑底时钟，轻触唤醒；非 root 设备非硬件级 AOD，屏幕背光仍点亮

### 5.9 模块生态与示例

| 模块 | 类型 | 说明 |
|---|---|---|
| `modules/clock` | web | 全屏时钟与日期 |
| `modules/chat` | app | 启动外部 Chatbox 应用 |
| `modules/macrodeck` | web | 连接电脑端 Macro Deck 3 网页客户端，把平板变成可编程宏键盘面板 |

---

## 六、安全与隔离模型

- **权限默认拒绝**：53 项权限按 `core.<category>.<action>` 命名并标注风险等级；敏感权限逐项弹窗确认。
- **来源隔离**：网页模块通过独立来源加载，随机令牌 + HttpOnly Cookie 鉴权，响应头带 CSP，页面运行于沙箱 iframe。
- **存储隔离**：模块只能读写自己的 `config`/`state`；框架数据与模块数据分离，敏感 token 不进入共享存储。
- **网络最小权限**：`manifest.json` 的 `network` 字段显式声明 localhost/lan/internet、主机、端口与协议；未配对设备无任何 RPC 权限。
- **审计可追溯**：配对/撤销/敏感能力调用/插件事件统一写入私有审计日志；诊断导出只含摘要与哈希前缀。

---

## 七、目录结构

```
PadDesk/
├─ app/                          框架 APK（GeckoView 壳 + Framework Core）
│  ├─ src/main/java/com/paddesk/app/
│  │  ├─ MainActivity.java       GeckoView 宿主与全屏/导航栏适配
│  │  ├─ LocalServer.java        本地回环服务与核心 API
│  │  ├─ ModuleServer.java       模块资源服务与来源隔离
│  │  ├─ ModuleStore.java        清单校验、版本兼容、模块扫描
│  │  ├─ PermissionManager.java  权限目录与授权持久化
│  │  ├─ PluginManager.java      插件发现、AIDL 绑定、能力调用
│  │  ├─ NetworkService.java     局域网运行时（发现/配对/会话/RPC/流）
│  │  ├─ NetCrypto.java          TLS 证书、指纹、挑战签名
│  │  ├─ NetProtocol.java        协议常量与消息编解码
│  │  ├─ TrustStore.java         信任记录与密钥存储
│  │  ├─ SensorService.java      传感器服务
│  │  ├─ DisplayService.java     亮度与录屏帧流
│  │  ├─ MediaService.java       麦克风/摄像头/播放/录音
│  │  ├─ EventBus.java / StreamService.java / ConfigStore.java
│  │  ├─ AuditService.java / LogService.java / BootReceiver.java
│  │  └─ LanWebProxy.java        局域网 Web 代理
│  └─ src/main/assets/shell/     框架首页（index.html / app.js / style.css）
├─ modules/                      示例模块（部署到平板 /sdcard/PadDesk/modules）
│  ├─ clock/  chat/  macrodeck/
├─ docs/                         正式规范与展示页
│  ├─ FRAMEWORK_SPEC.md
│  ├─ LAN_PROTOCOL.md
│  ├─ DEVICE_SERVICES.md
│  ├─ PLUGIN_SDK.md
│  └─ index.html                 成果展示页（可用于 GitHub Pages）
├─ spec/                         Schema / 权限目录 / 错误码表
├─ tools/                        本机工具链
│  ├─ paddesk-tool               env / new / validate / pack / inspect
│  ├─ lan-test-peer.py           局域网协议测试对端（含 mock-host）
│  ├─ sdk/aidl/                  插件 AIDL 契约
│  └─ templates/                 网页模块与插件模板
├─ build-manual.sh               有界内存、无 Gradle 的手动构建脚本
└─ README.md
```

---

## 八、快速开始

### 8.1 构建框架 APK

本机使用不依赖 Gradle 的手动构建脚本（限制 JVM 内存与优先级，避免旧机器卡死）：

```bash
# 工具链路径可用环境变量覆盖：PAD_TOOLCHAIN / ANDROID_SDK / JAVA_HOME / GRADLE_CACHE
sh build-manual.sh
# 产物：build-manual/PadDesk-debug.apk
```

脚本依次调用 `aapt2` / `javac` / `d8` / `zipalign` / `apksigner`，需要：
- JDK 17
- Android SDK（`platforms/android-34`、`build-tools/34.0.0`）
- 本地 Gradle 缓存中的 GeckoView 131 与 AndroidX AAR

安装到平板：

```bash
adb install -r build-manual/PadDesk-debug.apk
adb shell mkdir -p /sdcard/PadDesk/modules
adb push modules/clock /sdcard/PadDesk/modules/
adb push modules/macrodeck /sdcard/PadDesk/modules/
```

### 8.2 模块开发工具链

```bash
TOOL=tools/paddesk-tool
$TOOL env
$TOOL new local.myweb --type web --name "我的网页模块" --dir ~/pad-work/local.myweb
$TOOL validate ~/pad-work/local.myweb
$TOOL pack ~/pad-work/local.myweb
$TOOL inspect tools/out/local.myweb-1.0.0.pdpkg
```

插件模板（含 AIDL 与 Java 骨架，有界本机构建）：

```bash
$TOOL new local.myplugin --type plugin --name "我的插件" --package local.myplugin --dir ~/pad-work/local.myplugin
cd ~/pad-work/local.myplugin && sh build.sh
```

### 8.3 无线配对与部署

```bash
$TOOL discover
$TOOL pair 192.168.1.126 33153
$TOOL modules
$TOOL deploy ~/pad-work/local.myweb
$TOOL logs --lines 50
$TOOL remove local.myweb
```

### 8.4 局域网协议自测

```bash
python3 tools/lan-test-peer.py --help
```

---

## 九、分阶段实施路线与当前状态

| 阶段 | 内容 | 状态（0.10.0） |
|---|---|---|
| P0 规范 | 总规范 + 清单 Schema + 权限/错误码表 + LAN/设备/插件详细规范 + 小部件模式与无线部署规范 | 已完成（v1.11） |
| P1 核心加固 | 清单校验/版本兼容、模块来源隔离、Bridge 令牌、权限管理、存储、日志/诊断、崩溃恢复、主页小部件模式 | 已完成 |
| P2 插件体系 | 插件 APK 发现/绑定、AIDL 接口、能力注册、前台服务、权限审计 | 基础完成；独立前台服务与插件崩溃重绑待补 |
| P3 网络与设备 | NetworkService、PeerManager、LAN 协议、发现/配对/TLS、流通道、重连、无线模块部署 | 已完成基础运行时与无线模块部署；副屏/控制栏等业务插件待基于该标准开发 |
| P4 显示/输入/媒体 | Display/Input/Media/SensorService、亮度、息屏时间/睡眠模式/模拟息屏显示、录屏、无障碍输入、副屏示例 | 部分完成；无障碍输入注入与硬件能力插件化待实现 |
| P5 工具链 | `.pdpkg` 打包/校验 CLI、模板、SDK、无线配对/部署/检查 CLI、自动化测试、发布签名、离线依赖仓库 | 部分完成；自动化测试与离线仓库待完善 |

---

## 十、已知限制与关键决策

- **Android 7.1 限制**：MediaProjection 必须用户确认；输入注入依赖无障碍服务且需用户手动开启；非 root 无法实现系统级扩展桌面/静默安装/真正 USB HID 设备模式；后台保活受系统限制。
- **真机硬件实测（XP22A）**：系统声明前后置摄像头与麦克风；传感器仅暴露 `accelerometer`（重力）、`proximity`、`light`，未暴露 `gyroscope`/`magnetometer`；框架按实际探测结果返回可用性，不模拟缺失硬件。
- **GeckoView**：固定 131，APK 约 75MB，需按 2GB 内存预算管理；升级引擎需回归测试。
- **存储**：当前 `/sdcard/PadDesk` 适用于 Android 7 平板；未来由 `StorageProvider` 抽象承接迁移。
- **模块信任**：用户手动放入的模块视为 local 信任级，敏感权限逐项确认；不承诺沙箱抵御内核级攻击，但保证框架 API 层面的权限边界。

---

## 十一、许可

本项目以 MIT License 开源，详见 [`LICENSE`](LICENSE)。
