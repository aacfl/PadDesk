# PadDesk 插件开发与打包规范（Host-only Toolchain）

- 文档版本：1.1
- 关联文档：`docs/FRAMEWORK_SPEC.md`、`docs/DEVICE_SERVICES.md`、`spec/manifest.schema.json`、`spec/permissions.json`、`spec/error-codes.json`
- 状态：正式规范基线，对应实施路线 P2（插件体系）与 P5（工具链）
- 核心原则：**插件开发、编译、校验、打包全部在本机完成，不在平板上完成**。平板只负责安装/加载已构建并校验通过的模块包或插件 APK。

---

## 1. 本机工具链位置

工具链统一放在项目目录内，便于版本跟随与离线使用：

```text
<repo>/tools/
├─ README.md                    工具链说明与命令速查
├─ paddesk-tool                 Python 3 单文件 CLI（validate / pack / new / inspect / env）
├─ sdk/
│  ├─ README.md                 插件 ABI 与 SDK 说明
│  └─ aidl/com/paddesk/plugin/
│     ├─ IPadDeskPlugin.aidl    插件主接口
│     └─ IPadDeskPluginCallback.aidl 插件事件回调接口
├─ templates/
│  ├─ web-module/               web 模块模板（manifest.json + index.html）
│  └─ plugin-module/            plugin 模块模板（manifest.json + AIDL + Java 骨架 + 构建脚本）
└─ out/                         打包输出目录（由 CLI 自动创建）
```

本机依赖路径（不放入项目、不复制到平板）：

- JDK 17：`$TOOLCHAIN/jdk-17`
- Android SDK：`$TOOLCHAIN/android-sdk`
  - `platforms/android-34/android.jar`
  - `build-tools/34.0.0/`（`aapt2`、`d8`、`zipalign`、`apksigner`、`aidl`）
- adb：`$TOOLCHAIN/android-sdk/platform-tools/adb`

本机构建约束（避免卡死主机）：

- 不在本机运行 Gradle；使用有界手动构建脚本或 `tools/paddesk-tool`。
- 编译/打包命令必须限制内存与优先级：`nice -n 10`、`javac -J-Xmx512m`、`d8 -JXmx768m`。
- 不在平板上执行编译、打包、签名或校验；平板只接收最终产物。

---

## 2. 插件模型

### 2.1 插件是什么

- 插件是一个独立签名的 Android APK，包含一个绑定服务（`Service`）和清单元数据；由框架 `PackageManagerService` 发现、校验、按需绑定。
- 插件实现一个或多个标准能力（`capability`），例如 `media.camera.open`、`media.microphone.start`、`display.brightness.set`、`sensors.subscribe`；Core 负责权限校验与调用路由。
- 插件不得包含业务页面/用户流程；界面与交互属于 `web` 模块或 Shell。
- 插件不得直接接受其他应用的 Binder 调用；服务必须通过框架权限保护，仅框架可绑定。

### 2.2 插件 APK 内清单

插件 APK 必须内置与 `spec/manifest.schema.json` 一致的清单，放在 APK 的：

```text
assets/paddesk/manifest.json
```

示例：

```json
{
  "schemaVersion": 1,
  "id": "local.plugin.media",
  "name": "本地媒体插件",
  "version": "1.0.0",
  "type": "plugin",
  "description": "提供摄像头与麦克风标准能力",
  "package": "local.plugin.media",
  "provider": {
    "authority": "local.plugin.media.provider",
    "service": "local.plugin.media.MediaService",
    "interfaceVersion": "1.0.0",
    "capabilities": [
      { "id": "media.microphone.start", "version": "1.0.0" },
      { "id": "media.camera.open", "version": "1.0.0" }
    ]
  },
  "permissions": [
    "core.media.microphone",
    "core.media.camera",
    "core.system.foreground"
  ],
  "minFramework": "0.4.0",
  "minApiLevel": 1
}
```

- `package` 必须与 APK 的 `applicationId`/`AndroidManifest.xml` 包名一致。
- `provider.service` 为插件服务的完整类名；`provider.interfaceVersion` 必须与 AIDL 接口版本兼容。
- `permissions` 是插件自身向框架声明的权限；插件仍需在 AndroidManifest 中声明对应的系统权限（如 `CAMERA`、`RECORD_AUDIO`），由框架引导用户授予。

### 2.3 AndroidManifest.xml 要求

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="local.plugin.media">

    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />

    <application>
        <service
            android:name="local.plugin.media.MediaService"
            android:exported="true"
            android:permission="com.paddesk.app.permission.BIND_PLUGIN">
            <intent-filter>
                <action android:name="com.paddesk.action.PLUGIN" />
            </intent-filter>
        </service>
    </application>
</manifest>
```

- `com.paddesk.app.permission.BIND_PLUGIN` 为签名级权限；插件 APK 必须使用与框架兼容的签名密钥签名（本机 `tools` 配置的调试/发布密钥），或由框架在绑定前校验 APK 证书指纹白名单。
- 服务不得导出为 `exported="false"` 后由框架跨应用绑定（Android 7 不允许）；必须使用上述权限保护。
- 插件进程崩溃由系统隔离；插件需实现 `ping()`、`getCapabilities()`、`shutdown()` 与资源释放。

### 2.4 AIDL 接口契约

标准 AIDL 位于 `tools/sdk/aidl/com/paddesk/plugin/`：

`IPadDeskPlugin.aidl`：

```aidl
package com.paddesk.plugin;

import com.paddesk.plugin.IPadDeskPluginCallback;

interface IPadDeskPlugin {
    String ping();
    String getCapabilities();
    String openSession(String capabilityId, String paramsJson);
    String invoke(String sessionId, String method, String paramsJson);
    void closeSession(String sessionId);
    void registerCallback(IPadDeskPluginCallback callback);
    void unregisterCallback(IPadDeskPluginCallback callback);
    void shutdown();
}
```

`IPadDeskPluginCallback.aidl`：

```aidl
package com.paddesk.plugin;

interface IPadDeskPluginCallback {
    void onEvent(String eventJson);
    void onError(String errorJson);
}
```

约定：

- 所有 JSON 参数/返回使用 UTF-8 字符串；返回统一为 `{ "ok": true, "result": ... }` 或 `{ "ok": false, "error": { code, message, retryable, details? } }`。
- `openSession(capabilityId, paramsJson)` 返回 `{ "ok": true, "result": { "sessionId": "...", "streamId": "...", ... } }`；`invoke` 用于会话内操作；`closeSession` 必须释放硬件资源。
- `getCapabilities()` 返回能力描述数组（id、version、constraints）。
- `interfaceVersion` 遵循 SemVer：MAJOR 不兼容升级需新接口名，MINOR 只新增可选方法/字段，PATCH 修复。
- 插件不得自行弹出权限申请对话框；权限由框架统一申请后，Core 只向已授权插件路由调用。

---

## 3. 模块/插件包格式（`.pdpkg`）

### 3.1 目录与压缩包

`.pdpkg` 是 ZIP 容器，根目录直接包含模块内容（不额外套一层目录）：

```text
<id>.pdpkg
├─ manifest.json          # 必须，符合 spec/manifest.schema.json
├─ payload/               # web/theme/bridge 静态资源；或插件 APK 等
│  └─ ...
├─ icon.png               # 可选
├─ i18n/                  # 可选
├─ checksums.sha256       # 打包工具生成：所有文件 SHA-256
├─ signature.p7s          # 可选：发布者签名（对 checksums.sha256 的分离签名）
└─ README.md              # 可选
```

- `manifest.json` 位于压缩包根目录，不能包含 `..`、绝对路径、符号链接或可执行脚本逃逸。
- 插件包额外包含 `payload/plugin.apk`（已签名 APK），或直接分发插件 APK（APK 内 `assets/paddesk/manifest.json` 为清单）。
- `checksums.sha256` 格式：每行 `<64位小写hex>  <相对路径>`，路径按字典序排序，不包含 `checksums.sha256` 与 `signature.p7s` 自身。
- `signature.p7s` 为可选 CMS/PKCS#7 分离签名，覆盖 `checksums.sha256`；框架按信任等级校验，失败返回 `PAD-PKG-002`/`PAD-PKG-003`。

### 3.2 网页小部件模块（0.6.0；16×8 自由网格 0.12.0）

网页模块（`type=web`）在清单的 `ui` 中声明 `"defaultMode": "widget"` 即可在 PadDesk 主页以小部件形式嵌入，不需要新的模块类型或新的权限：

```json
"ui": {
  "defaultMode": "widget",
  "widget": { "w": 8, "h": 4, "expandable": true, "refresh": 0 }
}
```

- `w`/`h`：占用 16 列 × 8 行单页网格的列数/行数（`w` 1–16，默认 4；`h` 1–8，默认 2）；`expandable`：是否显示“展开”按钮（默认 true）；`refresh`：自动重载秒数（0 关闭，最小生效 10 秒）。
- 网格放置：按清单 `order` 升序、行优先首次适配；`8×4` 等于半屏（与原 2×2 小部件视觉一致），`16×2` 占满整行；高度超过 2 行的小部件从内置时间小部件下方（第 3 行）开始放置，高度 1–2 行的小部件可使用第 1 行其余 11 列；放不下的小部件保留为普通卡片。
- 小部件与全屏模块使用同一隔离来源与 `PadDesk` Bridge；`PadDesk.home()` 在小部件中展开全屏，在全屏中返回首页；`PadDesk.visibility.on(handler)` / `PadDesk.visibility.isVisible()` 感知是否被其他页面遮挡。
- Shell 小部件区固定 16 列 × 8 行单页展示，不横向滚动或翻页；左上 4×2 为框架内置时间日期小部件，第 1 行第 16 列保留给右上角在线/菜单；空间不足或非 `web` 模块仍以普通卡片展示。`/api/open?id=<id>&mode=widget` 用于获取小部件入口，未声明时返回 `PAD-MOD-010`。
- 桌面编辑：0.13.0 起用户可长按网格空白或小部件标题栏进入编辑模式，显示 8×16 虚线网格并拖动移动小部件位置，位置按模块 ID 保存在 Shell 本地存储；菜单「重置小部件布局」可恢复自动排布。
- 本机校验：`tools/paddesk-tool validate <模块目录>` 会检查 `ui.defaultMode`、`ui.widget` 字段与 web 类型限制。

### 3.3 版本与完整性

- 模块版本遵循 SemVer；升级保留私有数据；降级默认拒绝（`PAD-PKG-005`），除非用户显式确认并兼容。
- 包校验顺序：结构/路径安全 → manifest Schema → 版本兼容 → 权限 ID 合法性 → 哈希 → 签名（若声明）→ 依赖/冲突。
- 安装/卸载/回滚均由 `PackageManagerService` 在框架进程执行；平板端不执行任何构建工具。

### 3.4 模块能力自描述与联动（0.15.0）

对外提供能力的模块在清单 `provides` 中为每个能力填写标准接口介绍，供用户界面与其他模块（例如语音助手）阅读，调用方无需写死该模块的 ID 或工具定义：

```json
{
  "id": "mihome.devices.list",
  "version": "1.0.0",
  "title": "获取米家设备列表",
  "description": "列出当前小米账号下的全部米家设备（名称、did、型号、在线状态、房间）。",
  "whenToUse": ["用户询问家里有哪些设备", "控制设备前确认设备名称"],
  "parameters": {
    "type": "object",
    "properties": { "refresh": { "type": "boolean", "description": "是否强制刷新云端列表" } }
  },
  "returns": {
    "type": "object",
    "properties": { "devices": { "type": "array", "items": { "type": "object" } } }
  },
  "examples": [{ "description": "列出全部设备", "args": { "refresh": false } }],
  "linkable": true
}
```

- `linkable` 默认 `true`；设为 `false` 时能力不进入能力目录且禁止其他模块动态联动（旧式 `requires` 显式依赖仍兼容）。
- 提供方实现：`PadDesk.provide("mihome.devices.list", async (args) => result)`（现有方式不变）。
- 调用方声明权限 `core.module.link`，联动前读取目录与介绍：

```js
const caps = await PadDesk.capabilities.list();        // 全部可联动能力 + linked 状态
const info = await PadDesk.capabilities.describe("mihome.devices.list");
const res = await PadDesk.invoke(info.capability.id, args); // 首次联动由框架弹窗让用户手动确认
```

- 首次调用某提供方模块的能力时，Shell 弹出「模块联动确认」（调用方、提供方、能力标题与说明），用户允许后写入 `files/framework/links.json` 并继续调用；拒绝返回 `PAD-PRM-001`。授权可在首页菜单「模块联动」中查看与撤销。
- 语音确认（0.16.0 预留）：与手动确认共用授权记录与撤销入口，授权 `method="voice"`；提示文本与一次性令牌由框架生成。0.15.0 只提供手动确认。
- 校验：`paddesk-tool validate` 会检查 `provides` 新增字段的类型与长度；旧模块缺少新字段仍可通过校验，但新模块应按标准填写完整介绍。

---

## 4. 本机命令行工具（`tools/paddesk-tool`）

Python 3 标准库实现，不依赖第三方包；在项目根目录或任意目录执行均可。

```bash
# 查看本机工具链路径与可用性
<repo>/tools/paddesk-tool env

# 从模板新建 web 模块
<repo>/tools/paddesk-tool new local.myweb --type web --name "我的网页模块" --dir ~/pad-work/local.myweb

# 从模板新建 plugin 模块（含 AIDL 与 Java 骨架）
<repo>/tools/paddesk-tool new local.myplugin --type plugin --name "我的插件" --package local.myplugin --dir ~/pad-work/local.myplugin

# 校验清单（Schema、必填字段、权限目录、入口文件）
<repo>/tools/paddesk-tool validate ~/pad-work/local.myweb

# 打包 .pdpkg（自动生成 checksums.sha256，输出到 tools/out/）
<repo>/tools/paddesk-tool pack ~/pad-work/local.myweb

# 查看 .pdpkg 内容与校验和
<repo>/tools/paddesk-tool inspect <repo>/tools/out/local.myweb-1.0.0.pdpkg

# 无线部署（0.9.0）：先配对一次，之后可直接 deploy 目录或 .pdpkg
<repo>/tools/paddesk-tool discover
<repo>/tools/paddesk-tool pair <HOST> <PORT> --pin <6位PIN>
<repo>/tools/paddesk-tool deploy ~/pad-work/local.myweb
<repo>/tools/paddesk-tool modules --json
<repo>/tools/paddesk-tool logs --lines 80
<repo>/tools/paddesk-tool remove local.myweb
```

退出码：`0` 成功；`1` 参数/IO 错误；`2` 校验失败。错误输出包含标准错误码（如 `PAD-MOD-001`、`PAD-MOD-002`、`PAD-MOD-004`、`PAD-PRM-004`）。

### 4.1 模板内容

- `templates/web-module/`：`manifest.json`、`index.html`、`README.md`，演示通过 `PadDesk.info()` 与 `PadDesk.home()` 与框架交互。
- `templates/plugin-module/`：`manifest.json`、`AndroidManifest.xml`、`src/main/aidl/.../IPadDeskPlugin.aidl`、`src/main/java/.../PluginService.java` 骨架、`README.md`、`build.sh` 本机有界构建脚本（使用 JDK 17 / Android SDK 的 `aidl`、`aapt2`、`javac`、`d8`、`zipalign`、`apksigner`，不运行 Gradle）。

### 4.2 插件本机构建流程（不运行 Gradle）

在插件目录执行：

```bash
cd ~/pad-work/local.myplugin
sh build.sh
```

脚本默认使用：

```text
JAVA_HOME=$TOOLCHAIN/jdk-17
ANDROID_SDK=$TOOLCHAIN/android-sdk
```

并以 `nice -n 10`、`javac -J-Xmx512m`、`d8 -JXmx768m` 限制资源。输出：

```text
build/local.myplugin-debug.apk
```

安装到平板由用户显式执行（不在构建脚本中自动安装）：

```bash
ADB=$TOOLCHAIN/android-sdk/platform-tools/adb
$ADB push build/local.myplugin-debug.apk /data/local/tmp/plugin.apk
$ADB shell pm install -r /data/local/tmp/plugin.apk
$ADB shell rm /data/local/tmp/plugin.apk
```

> 注意：P2 插件运行时（框架发现/绑定/能力注册）尚未实现前，插件 APK 可以独立构建与安装，但框架不会启用其能力；这是预期的阶段状态。

### 4.3 无线部署模块（0.9.0）

网页模块（`type=web`）可通过 PadDesk 局域网协议直接从电脑端安装到平板，不依赖 USB/ADB/root：

1. **平板端准备**：打开 PadDesk「局域网」页，开启局域网并打开配对窗口（120 秒）。
2. **首次配对**：电脑执行 `paddesk-tool pair <HOST> <PORT> --pin <屏幕PIN>`；对端会请求 `module.deploy` 与 `module.inspect` 能力，在平板配对弹窗核对设备名/指纹后点“允许”。
3. **开发与部署**：修改模块目录后执行 `paddesk-tool deploy <模块目录>`（自动 `validate`、打包临时 `.pdpkg`、上传、校验、原子安装并替换旧版本）；也可以 `deploy <文件.pdpkg>`。
4. **检查**：`paddesk-tool modules --json` 查看框架版本、模块列表与 `compatible/runtimeSupported/installed/reason`；`paddesk-tool logs --lines 80` 查看框架日志；平板 Shell 首页每 15 秒刷新模块列表（或手动点刷新）。
5. **移除**：`paddesk-tool remove <模块ID>`。
6. **限制**：无线部署目前只支持 `type=web`；`app`/`plugin`/`bridge` 需要 Android 安装器，返回 `PAD-MOD-009`。`deploy` 依赖 Python `cryptography`（用于 TLS 与配对），`validate/pack/inspect` 仍只依赖标准库。

协议与错误码细节见 `docs/LAN_PROTOCOL.md` §6.1。

---

## 5. 开发流程标准（Definition of Done）

1. **新建**：用 `paddesk-tool new` 生成模块/插件骨架，填写 `manifest.json`（`schemaVersion: 1`、唯一 `id`、SemVer `version`、准确 `type`）。
2. **权限最小化**：只声明实际使用的权限；权限 ID 必须存在于 `spec/permissions.json`；未定义权限会导致校验失败（`PAD-MOD-003` / `PAD-PRM-004`）。
3. **能力声明**：对外提供能力的模块在 `provides` 中填写标准接口介绍（`title`/`description`/`whenToUse`/`parameters`/`returns`/`examples`/`linkable`，见 3.4）；需要联动其他模块的调用方声明 `core.module.link` 权限，通过 `PadDesk.capabilities.list()/describe()` 读取介绍后再调用，不写死其他模块 ID；旧式 `requires` 仅用于固定依赖并兼容保留；插件在 `provider.capabilities` 与 `provides` 中声明提供的能力与版本。
4. **本机校验**：`paddesk-tool validate <dir>` 通过；`pack` 生成 `.pdpkg`；检查 `checksums.sha256`。
5. **本机签名**：发布包使用正式签名密钥；调试包使用本地调试密钥；不得在平板保存签名密钥。
6. **文档**：模块/插件包含 `README.md`，说明权限、能力、错误处理与隐私影响（摄像头/麦克风/传感器/局域网必须说明数据去向）。
7. **测试**：清单校验、权限拒绝/授权、资源释放、错误码映射；涉及硬件的能力需在真机验证不可用/被占用/权限撤销场景。

---

## 6. 安全与隐私要求

- 插件 APK 与 `.pdpkg` 只能通过框架校验后启用；校验失败不得部分加载。
- 插件不得在日志、诊断包、共享存储中保存 token、密钥、摄像头/麦克风原始数据或传感器原始高频数据。
- 插件申请的系统权限必须在清单与 AndroidManifest 中同时声明；框架只向用户展示实际需要的最小权限。
- 插件服务必须验证调用方为框架（签名权限/UID 校验），拒绝其他应用绑定或伪造调用。
- 本机工具链目录不放入平板；签名密钥、调试 keystore 仅保存在本机安全位置，不随模块包分发。
