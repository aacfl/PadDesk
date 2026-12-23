# PadDesk 框架标准规范（Framework Specification）

- 文档版本：1.11
- 目标框架版本：0.15.x（规范先行，运行时逐步对齐；P4 接口先标准化）
- 适用设备：希沃 XP22A（Android 7.1.2 / API 25，2GB RAM，非 root），同时为后续 Android 版本保留迁移边界
- 状态：正式基线规范。后续任何模块、插件、原生能力、局域网设备、副屏/输入/媒体/传感器功能都以此为准。
- 配套详细规范：
  - `docs/LAN_PROTOCOL.md`：局域网发现、配对、信任存储、会话认证、流通道与错误码
  - `docs/DEVICE_SERVICES.md`：摄像头、麦克风、屏幕亮度/自动亮度、传感器（陀螺仪等）标准调用
  - `docs/PLUGIN_SDK.md`：插件 ABI、本机开发/打包流程与工具链位置

---

## 1. 目标与设计原则

PadDesk 的定位不是“一个写死的桌面应用”，而是一个**可长期扩展的本地模块宿主与设备能力总线**。

核心原则：

1. **核心稳定，能力外置**：框架核心只负责生命周期、模块管理、权限、事件、存储、界面宿主、恢复与诊断；具体业务全部是模块。
2. **契约先行**：模块清单、权限、能力、通信协议、错误码、版本规则先标准化，再实现功能。
3. **默认拒绝**：模块默认没有任何敏感权限；所有系统能力、局域网、输入、媒体访问必须显式声明并经授权。
4. **隔离优先**：一个模块的崩溃、卡死、错误或恶意代码不得影响框架和其他模块。
5. **能力可插拔**：新系统能力通过插件/服务注册进入框架，不修改核心代码；新模块类型通过扩展规范接入。
6. **向前兼容**：模块只依赖公开契约；框架内部实现可以替换，旧模块在兼容范围内不因框架升级而失效。
7. **本地优先、离线可用**：无网络时框架和本地模块正常工作；局域网能力可选且可关闭。
8. **可独立安装、升级、回滚、卸载**：每个模块、插件、主题都是独立包，拥有独立版本与数据。
9. **资源有边界**：面向 2GB 内存旧平板，所有模块有存储、内存、网络、后台任务预算与降级策略。
10. **可诊断**：任何失败都有标准错误码、日志与恢复路径，不出现“黑盒白屏”。

---

## 2. 总体架构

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

### 2.1 进程模型

- **主进程**：UI Shell、Framework Core、本地回环服务。
- **Gecko 渲染进程**：网页模块与 Shell 页面运行在 GeckoView 引擎中；每个模块使用独立来源（origin）与沙箱。
- **插件进程**：原生插件为独立 APK，运行在各自进程/服务中，通过 AIDL/Binder 或受控 Intent 通信。
- **外部应用进程**：`app` 类型模块启动的外部 APK，框架只通过标准 Intent/结果协议交互。
- **远端设备**：通过局域网协议连接，不是 Android 进程，按 `Peer`（对端）管理。

### 2.2 分层职责

| 层 | 负责 | 不负责 |
|---|---|---|
| UI Shell | 首页、模块容器、导航、权限 UI、诊断 UI、系统状态 | 业务逻辑、设备协议实现 |
| Framework Core | 模块/包/权限/能力/事件/存储/网络/显示等标准接口与仲裁 | 具体录屏编码、输入注入等系统实现 |
| Native Plugin | 实现某一类系统能力（录屏、编码、输入注入、mDNS 等） | 业务页面与用户流程 |
| Web Module | 业务界面与交互，通过 Bridge 调用授权能力 | 直接访问系统 API、直接读写其他模块 |
| Bridge Module | 把局域网/远端设备映射为框架标准 Peer/Session | 绕过权限模型直接暴露网络端口 |
| External App | 独立应用，通过 app 模块声明启动与集成方式 | 修改框架内部状态 |

---

## 3. 命名与标识规范

- **模块 ID**：`^[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*$`，2–64 字符，全局唯一，建议反向域名（如 `local.clock`、`lan.secondscreen`）。ID 一经发布不可复用给其他模块。
- **能力 ID**：`domain.action[.subaction]`，小写点分（如 `display.capture`、`input.inject.pointer`、`net.lan.listen`）。
- **权限 ID**：`core.<category>.<action>`（如 `core.net.lan`、`core.display.capture`）。
- **事件主题**：`<moduleId>.<event>` 或 `core.<domain>.<event>`。
- **错误码**：`PAD-<域>-<三位数字>`（如 `PAD-MOD-001`）。
- **版本号**：语义化版本 `MAJOR.MINOR.PATCH`，兼容规则见第 12 节。
- **主题/资源命名空间**：模块内 CSS/JS/存储键必须带模块 ID 前缀，避免冲突。
- **保留字段/保留前缀**：`core.`、`system.`、`paddesk.`、`x-`（扩展字段）为保留命名空间，普通模块不得占用。

---

## 4. 模块体系

### 4.1 模块类型

| type | 说明 | 运行方式 | 最低能力 |
|---|---|---|---|
| `web` | 本地网页模块 | 隔离来源的 Gecko 视图/iframe，通过 Bridge 调用能力 | 静态资源 + `manifest.json` |
| `app` | 外部 Android 应用 | 通过 Intent 启动，可选结果/深链协议 | 已安装 APK 包名 |
| `plugin` | 原生能力插件 | 独立 APK 服务，AIDL/Binder 注册能力 | 插件 APK + provider 描述 |
| `bridge` | 局域网/远端设备适配模块 | 作为 plugin 或受控后台模块运行，连接 Peer | 网络权限 + 设备协议 |
| `theme` | 外观主题包 | 提供 Shell/模块可用的 CSS/字体/配色变量 | 主题资源 + 清单 |

> 未识别的 type 必须被标记为“不兼容/暂不支持”，不得导致框架崩溃或错误执行。

### 4.2 模块包格式

标准安装包可以是目录，也可是 `.pdpkg`（ZIP）：

```
<module-id>/
├─ manifest.json          # 必须，符合 spec/manifest.schema.json
├─ icon.png               # 可选
├─ payload/               # web/theme 静态资源；或插件说明/资源
├─ i18n/                  # 可选多语言
├─ checksums.sha256       # 可选但推荐：所有文件哈希
├─ signature.p7s          # 可选：发布者签名
└─ README.md              # 可选
```

部署位置（Android 7 兼容，同时保留 StorageProvider 抽象以便未来迁移）：

- 用户可见模块目录：`/sdcard/PadDesk/modules/<dir>/`
- 框架私有数据：应用私有目录 `files/framework/{config,state,logs,packages,plugins}/`
- 模块私有数据：`files/framework/modules/<moduleId>/`（不与其他模块共享）

### 4.3 模块清单（manifest.json）核心字段

完整 Schema 见 `spec/manifest.schema.json`。字段分为：

- **身份**：`schemaVersion`、`id`、`name`、`version`、`type`、`description`、`author`、`license`
- **兼容性**：`minFramework`、`maxFramework`、`minApiLevel`
- **入口**：`entry`（web/theme）、`package`（app/plugin/bridge）、`provider`（plugin/bridge 服务描述）
- **权限**：`permissions`（权限 ID 数组）
- **能力**：`provides`（提供的能力及版本，0.15.0 起为每个能力附带标准接口描述：`title`/`description`/`whenToUse`/`parameters`/`returns`/`examples`/`linkable`，见 5.5）、`requires`（依赖的能力，可选/必需；旧式显式声明，兼容保留）
- **依赖与冲突**：`dependencies`、`conflicts`
- **界面**：`ui`（默认窗口模式、方向、可缩放、主题变量、小部件布局 `widget`）
- **网络**：`network`（localhost/lan/internet、监听、发现、主机、端口、协议）
- **后台**：`background`（模式、前台服务、唤醒锁、开机启动）
- **存储**：`storage`（外部读写、配额）
- **事件**：`events`（发布/订阅主题）
- **完整性**：`integrity`（算法、哈希、签名）
- **展示**：`icon`、`accent`、`order`、`i18n`
- **扩展**：`x-*` 自定义字段（框架保留但忽略未知扩展）

### 4.4 模块生命周期状态机

```
discovered → validating → installed → disabled/enabled
                                      ↓
                                  starting → running ⇄ paused
                                      ↓         ↓
                                   stopping ← error
                                      ↓
                                  uninstalled
```

- 状态变化产生标准事件：`core.module.installed/started/paused/resumed/stopped/error/updated/uninstalled`。
- `validating` 阶段校验：JSON Schema、必填字段、版本兼容、权限 ID 是否存在、入口文件/包是否存在、哈希/签名（若声明）。
- 启动失败进入 `error`，记录标准错误码与原因，不影响其他模块；连续失败触发退避重启，超过阈值进入“安全模式禁用”，用户可手动重试。
- 卸载必须清理模块私有数据（可选保留用户数据），并通知依赖方。

### 4.5 兼容与依赖规则

- 框架声明 `frameworkVersion` 与 `apiLevel`；模块声明 `minFramework`/`minApiLevel`。
- `schemaVersion` 高于框架支持上限 → 标记不兼容，不运行。
- 依赖缺失且非 optional → 模块不可启用并给出缺失列表。
- 冲突声明同时启用 → 拒绝后启用者并提示。
- 升级模块时保留私有数据；若声明了数据迁移脚本/版本，框架在启用前执行并支持失败回滚。

### 4.6 小部件模式（Widget，0.6.0；自由网格 0.11.0，8 行网格与内置小部件 0.12.0，桌面编辑模式 0.13.0）

小部件不是新的模块类型，而是 `web` 模块的一种宿主展示方式：模块仍然是带 `entry` 的网页模块，继续使用独立的隔离来源、令牌、CSP、沙箱 iframe 与 `PadDesk` Bridge，不新增权限、不改变安全边界。

#### 清单声明

```json
{
  "type": "web",
  "entry": "index.html",
  "ui": {
    "defaultMode": "widget",
    "widget": { "w": 8, "h": 4, "expandable": true, "refresh": 0 }
  }
}
```

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `ui.defaultMode` | string | `fullscreen` | 增加 `"widget"`：允许在 Shell 主页以小部件 iframe 嵌入；仅 `web` 模块有效。 |
| `ui.widget.w` | integer 1–16 | 4 | 占用网格列数，超出按 1–16 夹取。 |
| `ui.widget.h` | integer 1–8 | 2 | 占用网格行数，超出按 1–8 夹取。 |
| `ui.widget.expandable` | boolean | true | 是否显示“展开”按钮并允许进入全屏模块视图。 |
| `ui.widget.refresh` | integer 0–86400 | 0 | 自动重载间隔（秒）；0 表示不自动重载，由模块自行更新；最小生效值 10 秒。 |

#### 网格标准（0.12.0：16 列 × 8 行）

- **固定网格**：Shell 主页小部件区域为 **8 行 × 16 列** 单页网格，共 128 个基础单元格；不横向滚动、不翻页。所有小部件都在这一页内展示。
- **保留位**：第 1 行第 16 列（右上角）保留给 Shell 悬浮控件（在线状态与菜单入口），不参与小部件放置；因此第 1 行实际可用 **15 列**，可用单元格共 127 个。
- **自由尺寸**：模块通过 `ui.widget.w`（列，1–16）与 `ui.widget.h`（行，1–8）声明矩形尺寸；`w×h` 不得超过 16×8 范围，越界值按上表范围夹取。例如：半屏为 `8×4`，整行为 `16×2`，四分之一宽为 `4×4`，小卡片可为 `4×2`、`2×2` 等。
- **网格基准**：16 列等分可用宽度，8 行均分主页剩余高度（Shell 基准行高约 56px、行列间距 12px；实际行高随屏幕可用高度弹性伸缩）。
- **内置小部件（0.12.0）**：Shell 可在网格中放置框架内置小部件（不经过 iframe、不占模块名额、不需要权限），与模块小部件共用同一网格和放置规则；内置小部件优先放置。0.12.0 内置时间日期小部件，固定声明为 `w=4, h=2`，位于第 1 列第 1–2 行（左上角），内部显示大号时钟与完整日期。
- **放置规则**：保留位与内置小部件先按声明位置占用网格；随后候选模块按清单 `order` 升序（相同 `order` 按 `id` 升序）依次放置，采用**行优先首次适配**：从第 1 行第 1 列开始扫描（跳过保留位与已占用格），选择第一个能容纳 `w×h` 的连续空矩形，允许回填此前留下的空洞；高度超过 2 行的模块小部件从内置小部件底行之后（第 3 行）开始扫描，避免与左上角内置小部件错位，高度 1–2 行的小部件可使用第 1 行其余 11 列；小部件之间不得重叠，不得只显示一部分。
- **溢出降级**：因网格空间不足而无法完整放置的小部件不嵌入，保留为普通模块卡片，并在小部件计数中提示未显示数量；不得为容纳更多小部件而突破 8 行或产生第二页。
- **兼容迁移**：`schemaVersion` 保持 1；0.11.0 起 `ui.widget.w/h` 按 16 列网格解释；0.12.0 起行数上限由 4 扩展为 8，旧清单的 `w/h` 数值直接按新网格解释（`8×4` 仍为半屏，`16×2` 为整行顶部）。0.6.0–0.10.x 中 `2×2`（占旧 4 列网格半宽）的小部件若需保持原尺寸，应将清单改为 `w=8, h=4`。

#### 规则

- 只有 `type=web`、`compatible=true`、`runtimeSupported=true`、`installed=true` 且 `ui.defaultMode="widget"` 的模块才作为小部件嵌入；其他模块（含 app/plugin/bridge/theme）即使声明 `widget` 也忽略并继续按卡片展示，工具链校验会报 `PAD-MOD-002`。
- `ui.widget` 缺省或字段缺失时使用上表默认值；框架对越界值夹取而不是崩溃。
- 小部件模块仍保留普通模块卡片：点击卡片或“展开”进入全屏模块视图。

#### 编辑模式（0.13.0）

- **进入/退出**：长按小部件网格空白区域、内置小部件或模块小部件标题栏 550ms 进入编辑模式（模块 iframe 内部的触摸无法被 Shell 捕获，因此不要求长按 iframe 内容）；编辑模式下右上角显示「完成」按钮，点击退出并恢复小部件交互。长按过程中移动超过 10px 视为普通滑动，不进入编辑。
- **虚线网格**：编辑模式显示完整的 8 行 × 16 列虚线单元格，右上角保留位（第 1 行第 16 列）不显示虚线；模块小部件外框以虚线高亮，内置小部件保持固定且不可拖动。
- **拖动移动**：编辑模式在网格上方启用透明拖拽层统一捕获触摸并屏蔽小部件 iframe 内部交互，按住模块小部件拖动时卡片跟随指针，目标矩形按网格实时吸附并显示预览（合法为强调色虚线，非法为红色虚线）；松手仅在目标不越界、不覆盖保留位/内置小部件/其他小部件时保存，否则回弹。拖动不改变小部件尺寸。编辑模式同时禁用主页文本选择，避免长按触发系统选择菜单。
- **布局持久化**：用户调整后的位置按模块 ID 保存到 Shell 本地存储（键 `paddesk.widgetLayout.v1`，格式 `{"version":1,"positions":{"<moduleId>":{"r":0,"c":0}}}`）；页面加载与模块刷新时优先应用已保存位置，若越界、冲突或模块尺寸变化导致无效则该模块回退自动放置；模块卸载后残留记录忽略。菜单提供「重置小部件布局」清除全部自定义位置。

#### 宿主（Shell）行为

- Shell 主页主区域为 8 行 × 16 列单页小部件网格（`#widgets`），按上述放置规则嵌入；不再使用 `MAX_WIDGETS=4` 数量上限，也不再横向滚动或提供翻页按钮。已安装模块卡片行固定在屏幕底部（横向滑动），框架状态与版本信息显示在底部极细页脚；右上角仅保留“在线”状态与“菜单”入口，悬浮于网格之上。
- 小部件通过 `/api/open?id=<id>&mode=widget` 获取隔离来源；全屏通过 `/api/open?id=<id>&mode=fullscreen`（不带 `mode` 时等价 `fullscreen`）。`/api/open` 返回 `mode` 字段；对未声明 `defaultMode=widget` 的模块请求 `mode=widget` 返回 `PAD-MOD-010`。
- 小部件区域按模块 ID 做差异更新：模块列表未变化时不重建 iframe；新增/移除只影响对应小部件，避免整页刷新造成资源浪费；位置或尺寸变化时只更新网格定位。
- Shell 为每个小部件 iframe 单独记录 `moduleId/origin`，所有 `PadDesk` RPC 与 `home()` 消息都按消息来源窗口（`event.source`）+ `event.origin` 路由到对应模块，禁止使用模块自报的 `moduleId`；多个小部件及全屏模块可同时存在。
- `PadDesk.home()` 语义：在全屏模块视图中调用 → 返回框架首页；在小部件中调用 → 展开为全屏模块视图。
- 可见性：当 Shell 被全屏模块或管理页（局域网/插件/诊断）遮挡时，Shell 向小部件 iframe 发送 `{type:"paddesk-visibility", visible:false}`，返回首页时发送 `visible:true`；小部件通过 `PadDesk.visibility.on(handler)` 监听、`PadDesk.visibility.isVisible()` 查询，用于暂停高频轮询/动画。`refresh>0` 的自动重载仅在可见时执行。
- 关闭全屏模块时，如果同一模块仍作为小部件存在，Shell 不调用 `/api/module/close`，避免清理小部件仍在使用的模块事件/会话资源。
- 小部件与全屏模块共享同一模块私有配置（`PadDesk.config`）与权限授权记录。

### 4.7 无线模块部署（0.9.0）

面向“电脑端 AI Agent 制作/修改模块 → 无线安装到平板 → 检查日志与模块状态”的流程，框架在 P3 局域网协议之上提供标准的模块部署通道；**不依赖 ADB、USB 或 root**。

- **传输**：复用 LAN Protocol v1 的发现、PIN 配对、TLS 1.2 指纹固定、会话认证、RPC 与流通道；配对时对端需请求 `module.deploy`（部署/移除）与 `module.inspect`（列表/日志）能力，并由平板用户确认。
- **接口**：`module.list`、`module.logs`、`module.deploy.begin`、`module.deploy.commit`、`module.deploy.abort`、`module.remove`；包内容通过 `kind="module.package"` 流通道上传（协议细节见 `docs/LAN_PROTOCOL.md` §6.1）。
- **支持范围**：0.9.0 支持 `type=web` 模块（含 `theme` 之外的网页模块与主页小部件）；`app`/`plugin`/`bridge` 涉及 Android 安装或原生代码，仍走系统安装流程并返回 `PAD-MOD-009`。
- **校验与安全**：上传前校验声明大小与 SHA-256（上限 16MB），上传后校验 `.pdpkg` 的 ZIP 路径安全、`checksums.sha256` 全量覆盖、`manifest.json` Schema/权限/框架版本/入口文件；禁止路径穿越、重复条目、未列出的文件与超限解压。
- **原子安装**：解压到 `/sdcard/PadDesk/staging/`，将旧版本移至备份后原子替换 `/sdcard/PadDesk/modules/<id>/`，失败自动恢复旧版本；默认拒绝版本降级（`PAD-PKG-005`）；安装/移除写入审计日志（`module.deploy.begin/install/fail`、`module.remove`）。
- **检查**：`module.list` 返回框架版本与模块列表（含 `compatible/runtimeSupported/installed/reason`）；`module.logs` 返回框架最近日志；Shell 首页定时刷新（15 秒）或手动刷新即可看到新模块。
- **工具链**：`tools/paddesk-tool` 新增 `discover / pair / deploy / modules / logs / remove` 子命令；`deploy` 接受模块目录（自动校验并打包 `.pdpkg`）或现成 `.pdpkg`，适合 AI Agent 调用。
- **框架 APK 本身**：0.9.0 的无线部署只覆盖模块；框架 APK 的无线 OTA 需要 Android 系统安装确认（非 root 设备无法静默安装），后续可作为独立更新流程实现“无线下载 + 平板确认安装”。

### 4.8 显示设置（0.10.0）

框架 Shell 新增「设置」入口，首个设置为「屏幕亮度」，用于解决旧平板长期常亮耗电问题；设置状态保存在 `files/framework/display.json`，通过本地接口 `/api/display/settings`（GET/POST）、`/api/display/write-settings`、`/api/display/idle` 由 Shell 管理。

- **手动调节**：滑块 0–255 调整系统亮度（`Settings.System.SCREEN_BRIGHTNESS`，需 `WRITE_SETTINGS`）；无写入权限时降级为当前窗口亮度覆盖。
- **自动亮度**：切换系统 `SCREEN_BRIGHTNESS_MODE`；必须同时存在环境光传感器且已授予 `WRITE_SETTINGS`，否则返回 `PAD-DSP-006` / `PAD-DSP-007`，不伪造自动亮度。
- **息屏时间**：写入 `Settings.System.SCREEN_OFF_TIMEOUT`（15 秒～30 分钟）；选择「永不」由框架通过 `FLAG_KEEP_SCREEN_ON` 保持常亮。框架启动时不再无条件常亮，默认遵循系统息屏时间。
- **睡眠模式**：开关 + 开始/结束时间（默认 22:00–07:00，支持跨午夜）；时段内自动降到最低亮度，不修改系统息屏时间，常亮设置保持生效；时段结束后恢复用户亮度；框架每 15 秒检查一次并立即响应设置变更。设置页读取并返回系统实际 `SCREEN_OFF_TIMEOUT`，睡眠时段内修改息屏时间同样写入系统。
- **息屏显示**：开关 +「立即进入」；开启后框架保持唤醒，Shell 按 `/api/display/idle` 的触摸空闲时长在达到息屏时间后显示黑底低亮度时钟，轻触任意位置退出并恢复亮度。受 Android 7.1 非 root 限制，本机不是硬件级 AOD，屏幕背光仍点亮，仅作为低亮度桌面时钟模式。
- **说明与限制**：`WRITE_SETTINGS` 未授予时 Shell 提供「去授权」跳转系统页；所有设置仅作用于框架自身与系统显示设置，不改变模块私有数据。

---

## 5. 权限与能力模型

### 5.1 两类概念

- **权限（Permission）**：模块被允许“做什么”（声明式、默认拒绝、可撤销）。
- **能力（Capability）**：框架/插件“能提供什么”（由 Core 或 plugin 注册，带版本和提供者）。

模块不能直接调用 Android 系统 API；只能通过 `CapabilityBroker` 请求已授权能力。

### 5.2 权限分级

| 风险级 | 说明 | 授权方式 |
|---|---|---|
| normal | 低风险，如读取自身配置 | 安装时展示，默认允许 |
| sensitive | 存储、局域网、通知、剪贴板等 | 首次使用时弹窗确认 |
| dangerous | 录屏、麦克风、摄像头、输入注入、安装应用、后台常驻 | 每次/每次会话确认或系统权限+框架确认 |
| system | 开机启动、默认桌面、设备管理 | 明确系统设置引导 + 用户确认 |

授权记录：`permissions`、`grantedAt`、`scope`、`expiresAt`（可选）、`grantedBy`。所有权限变更写入审计日志。

### 5.3 权限目录（摘要）

完整机器可读定义见 `spec/permissions.json`。主要分类：

- `core.ui.*`：模块界面、全屏、悬浮层、多窗口
- `core.storage.*`：模块私有存储、共享模块目录读/写、用户文件
- `core.net.*`：localhost、局域网、互联网、监听端口、服务发现、配对
- `core.apps.*`：查询已安装应用、启动应用、接收结果
- `core.display.*`：屏幕捕获、虚拟显示、外接/远端显示呈现、截图、屏幕/窗口亮度与自动亮度
- `core.input.*`：指针/键盘/触摸注入、无障碍服务、全局快捷键
- `core.media.*`：摄像头、麦克风、音频播放/录制、媒体编码
- `core.voice.*`：离线语音唤醒（`core.voice.wakeword`，后台常驻麦克风关键词检测）
- `core.system.*`：开机启动、前台服务、唤醒锁、修改系统设置、安装/更新包、默认桌面
- `core.sensors.*`：设备传感器（加速度、陀螺仪、磁力计、光、距离等）、位置、蓝牙、USB、NFC
- `core.notify.*`：通知、声音、震动
- `core.clipboard.*`：剪贴板读写
- `core.events.*`：事件发布/订阅
- `core.module.*`：模块联动（`core.module.link`：读取其他模块公开的能力接口介绍并按需调用，首次与某提供方模块联动需用户确认）
- `core.bridge.*`：设备发现、会话、流通道

### 5.4 能力描述

插件注册能力时声明：

```json
{
  "id": "display.capture",
  "version": "1.0.0",
  "provider": "local.plugin.screencast",
  "permissions": ["core.display.capture"],
  "modes": ["virtual-display", "screen-mirror"],
  "constraints": { "minApi": 24, "requiresUserConsent": true }
}
```

能力调用必须携带调用方模块 ID、权限令牌、超时与取消信号；Core 负责校验权限、路由到提供者、超时与错误映射。

### 5.5 模块能力自描述与联动（0.15.0）

**目标**：新增模块无需修改其他模块的代码或提示词。提供方在清单中自带标准接口介绍；调用方（例如语音助手）联动前先通过框架读取能力目录与介绍，再按介绍构造参数调用。框架负责发现、首次联动确认与授权记录。

#### 能力接口描述（`provides`）

模块在 `manifest.json` 的 `provides` 中为每个对外能力提供标准描述（Schema 见 `spec/manifest.schema.json` 的 `providesItem`）：

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 能力 ID，全局唯一，建议 `<模块域>.<对象>.<动作>` |
| `version` | 是 | 能力 SemVer 版本 |
| `title` | 标准要求 | 能力短名称（1–80 字），供用户与调用方模型识别 |
| `description` | 标准要求 | 能力说明（≤2000 字）：做什么、参数含义、限制与副作用；面向用户与模型，不写调用方私有信息 |
| `whenToUse` | 推荐 | 适用场景字符串数组（≤8 条，每条 ≤200 字） |
| `parameters` | 标准要求 | 调用参数 JSON Schema（顶层 `type: "object"`、`properties`、`required` 等） |
| `returns` | 标准要求 | 返回结果 JSON Schema |
| `examples` | 推荐 | 调用示例数组（≤5 条），每条 `{ description?, args?, result? }` |
| `linkable` | 否 | 是否允许其他模块通过 `core.module.link` 动态发现并调用，默认 `true`；`false` 时不进入能力目录且禁止动态联动 |

示例：

```json
"provides": [
  {
    "id": "mihome.devices.list",
    "version": "1.0.0",
    "title": "获取米家设备列表",
    "description": "列出当前小米账号下的全部米家设备，返回设备名称、did、型号、在线状态与房间；控制设备前可先调用本能力确认设备。",
    "whenToUse": [
      "用户询问家里有哪些设备或某设备是否在线",
      "控制设备前需要确定设备名称或 did"
    ],
    "parameters": {
      "type": "object",
      "properties": {
        "refresh": { "type": "boolean", "description": "是否强制刷新云端设备列表" }
      }
    },
    "returns": {
      "type": "object",
      "properties": {
        "devices": { "type": "array", "items": { "type": "object" } }
      }
    },
    "examples": [
      { "description": "列出全部设备", "args": { "refresh": false } }
    ],
    "linkable": true
  }
]
```

规则：
- 新增/重构模块按标准填写全部字段；旧模块缺失字段仍可被发现，但调用方应视为介绍不完整，不猜测未声明的参数。
- `parameters`/`returns` 使用 JSON Schema 子集（`type`/`properties`/`required`/`enum`/`items`/`description`）。
- 能力版本变化时调用方应重新读取介绍；能力不兼容变更提升 `version` 主版本，返回 `PAD-CAP-002`。

#### 能力目录（框架发现接口）

声明 `core.module.link` 权限的模块可使用 Bridge 发现接口：

```js
// 读取全部可联动能力
const caps = await PadDesk.capabilities.list();
// [{ module: { id, name, version, icon, accent },
//    capability: { id, version, title, description, whenToUse, parameters, returns, examples, linkable },
//    linked: false }]

// 按能力 ID 读取单条介绍（不存在返回 PAD-CAP-001）
const one = await PadDesk.capabilities.describe("mihome.devices.list");
```

规则：
- 仅返回已安装、兼容、运行时可用的 `web` 模块中 `linkable != false` 的能力，不包含调用方自身。
- `linked` 表示调用方与该提供方模块之间是否已有联动授权。
- 读取目录需声明 `core.module.link`，否则返回 `PAD-PRM-001`。
- 目录只含元数据，不触发提供方模块启动。

#### 首次联动确认（手动确认，0.15.0）

调用方用 `PadDesk.invoke(capId, args)` 调用未在自身 `requires` 中显式声明的其他模块能力时：

1. 调用方必须声明 `core.module.link`，且目标能力 `linkable != false`；否则返回 `PAD-PRM-001` / `PAD-CAP-001`。
2. 框架查找提供方模块；若调用方与提供方之间尚无联动授权，Shell 弹出「模块联动确认」，展示调用方名称、提供方名称、能力标题与说明。
3. 用户点「拒绝」：返回 `PAD-PRM-001`（`module link denied by user`），不建立调用、不保存授权。
4. 用户点「允许」：框架将授权写入 `files/framework/links.json`（`caller`、`provider`、`grantedAt`、`method: "manual"`），写入审计日志 `module.link.grant`，本次调用继续路由到提供方。
5. 之后同一对模块的联动直接放行（按模块对记录，覆盖该提供方所有 `linkable` 能力）。用户可在首页菜单「模块联动」查看并撤销授权（`POST /api/links/revoke`，审计 `module.link.revoke`）。
6. 多个并发首次请求串行弹窗，不丢失请求；提供方按需启动隐藏 service iframe；提供方不可用/未注册/超时返回 `PAD-CAP-003` / `PAD-CAP-004`。
7. 兼容旧方式：调用方在 `requires` 中显式声明能力 ID 时保持原路径，不弹联动确认（用于已知固定依赖）。新模块推荐只声明 `core.module.link` + 读取能力目录，不写死其他模块 ID。

#### 标准联动流程（调用方义务）

1. 启动时或联动前调用 `PadDesk.capabilities.list()` 读取能力目录，按模块版本缓存；模块版本变化后重新读取。
2. 根据 `capability.title/description/whenToUse/parameters/returns` 生成工具定义或提示词，不依赖写死的模块 ID 或能力名。
3. 用户意图命中后按 `parameters` 构造 `args`，调用 `PadDesk.invoke(capability.id, args)`。
4. 按错误码处理失败：`PAD-PRM-001`（被拒绝/未授权）、`PAD-CAP-001`（无提供者/不可联动/不存在）、`PAD-CAP-003`（提供者未运行）、`PAD-CAP-004`（超时）。
5. 不猜测未声明参数；介绍不完整时提示用户升级对应模块。

#### 语音确认（预留，0.16.0）

- 后续版本支持用语音完成同一「模块联动确认」，与手动确认共用确认会话、`links.json` 授权记录与撤销入口，授权记录 `method: "voice"`。
- 确认提示文本与一次性确认令牌由框架生成，语音助手模块只负责朗读与回传识别结果，不得自行伪造确认；待确认会话默认 30 秒过期。
- 语音确认需新增权限 `core.voice.confirm`（sensitive，0.16.0 定义），仅语音助手类模块可声明；事件主题与桥接接口在 0.16.0 规范中固化。
- 0.15.0 仅实现手动确认；语音确认完成前不得通过模块间私有约定绕过手动确认。

---

## 6. 核心服务契约（Core Services）

以下为框架必须提供的标准服务接口。接口以 Java/Android 抽象层实现，网页模块通过 JS Bridge 访问，插件通过 AIDL/Service 访问，LAN 对端通过协议访问。

| 服务 | 职责 | 主要能力 |
|---|---|---|
| `LifecycleManager` | 模块/插件/会话生命周期 | 启动、暂停、恢复、停止、崩溃恢复 |
| `ModuleManager` | 发现、校验、启用、更新、卸载模块 | 列表、查询、状态事件、依赖解析 |
| `PackageManagerService` | `.pdpkg`/目录包解析与校验 | Schema 校验、哈希/签名、安装/回滚 |
| `CapabilityBroker` | 能力注册、发现、权限校验、调用路由 | 调用、订阅、能力版本协商 |
| `PermissionManager` | 权限申请、授予、撤销、审计 | 查询、请求、策略、会话授权 |
| `EventBus` | 进程内/跨模块/跨插件/跨设备事件 | 发布、订阅、过滤、限流、持久化事件 |
| `ConfigStore` | 框架与模块配置 | 命名空间、Schema 校验、变更事件 |
| `StateStore` | 运行时/持久状态 | 原子写、版本迁移、恢复默认 |
| `FileStore` | 模块文件与用户文件访问 | 隔离根目录、配额、原子写、清理 |
| `LocalServer / ModuleHost` | 回环 HTTP 服务与模块来源隔离 | 每模块独立来源、令牌、静态服务、Bridge 入口 |
| `UiShell` | 首页、模块容器、窗口/焦点/返回键管理 | 打开/关闭模块、权限弹窗、诊断页 |
| `DisplayService` | 显示表面、亮度与显示会话抽象 | 创建表面、虚拟显示、远端呈现、分辨率/帧率协商、窗口/系统亮度与自动亮度 |
| `InputService` | 输入事件抽象 | 注入指针/键盘/手势、坐标映射、快捷键 |
| `MediaService` | 音视频与录屏抽象 | 麦克风/摄像头会话、采集、编解码、播放、资源仲裁与授权 |
| `SensorService` | 设备传感器抽象 | 可用性探测、订阅/单次读取、节流合并、单位/坐标标准化 |
| `NetworkService` | 网络传输抽象 | 回环、LAN 发现、连接、TLS/配对、带宽策略 |
| `PeerManager` | 局域网设备/对端管理 | 发现、配对、信任、会话、能力握手、重连 |
| `SchedulerService` | 定时与后台任务 | 延迟任务、周期任务、前台服务约束 |
| `RecoveryService` | 看门狗与自恢复 | 健康检查、崩溃重启、安全模式 |
| `UpdateService` | 框架/模块/插件升级 | 检查、下载、校验、安装、回滚 |
| `LogService` | 结构化日志与诊断 | 环形缓冲、错误上报、导出诊断包 |

每个服务必须提供版本化接口与标准错误码，不允许模块直接依赖框架内部类。

---

## 7. 通信与 API 标准

### 7.1 网页模块 JS Bridge

网页模块**不得直接访问** Core 的 `/api/*` 内部接口。模块只使用框架注入/提供的 `PadDesk` Bridge（通过 `postMessage` 或本地隔离来源的 SDK 脚本）：

```js
// 请求/响应
const result = await PadDesk.call("storage.get", { key: "settings" });

// 事件订阅
const off = PadDesk.on("core.net.peer.connected", (payload) => { ... });
off();

// 能力调用
await PadDesk.invoke("net.lan.discover", { timeoutMs: 3000 });

// 读取其他模块公开的能力接口介绍（0.15.0，需 core.module.link）
const caps = await PadDesk.capabilities.list();
const info = await PadDesk.capabilities.describe("mihome.devices.list");
```

请求信封：

```json
{
  "v": 1,
  "id": "req-123",
  "method": "capability.invoke",
  "moduleId": "local.clock",
  "params": { "capability": "net.lan.discover", "args": {} },
  "timeoutMs": 5000
}
```

响应信封：

```json
{
  "v": 1,
  "id": "req-123",
  "ok": true,
  "result": {},
  "error": null
}
```

错误信封：

```json
{
  "v": 1,
  "id": "req-123",
  "ok": false,
  "error": { "code": "PAD-PRM-001", "message": "permission denied", "retryable": false }
}
```

规则：

- `moduleId` 由宿主根据来源/令牌绑定，模块不能伪造。
- 方法白名单由模块 `permissions` 与 `requires` 决定；未授权调用直接返回 `PAD-PRM-001`。0.15.0 起：声明 `core.module.link` 的模块可读取能力目录并动态联动其他模块 `linkable` 能力，首次与某提供方模块联动需用户在 Shell 手动确认（见 5.5）。
- 事件订阅需 `core.events.subscribe` 权限；只允许订阅声明过的主题或公共主题。
- Bridge 不支持同步阻塞调用；长任务必须返回任务 ID 并通过事件/流上报。
- 传输二进制数据使用 `ArrayBuffer`/分块流接口，不塞入 JSON。
- `PadDesk.home()`：全屏模块中返回框架首页；小部件中展开为全屏模块视图（0.6.0）。
- 可见性：`PadDesk.visibility.on(handler)` / `PadDesk.visibility.isVisible()` 用于小部件感知是否被全屏模块或管理页遮挡，便于暂停轮询/动画（0.6.0）。

### 7.2 内部事件总线

统一信封：

```json
{
  "v": 1,
  "topic": "core.net.peer.connected",
  "source": "core.peer",
  "target": "*",
  "ts": 1760000000000,
  "correlationId": "sess-1",
  "payload": {}
}
```

- 主题命名遵循第 3 节；payload 必须有对应 Schema/文档。
- 高频事件必须限流/合并；大负载通过流通道或文件引用传递。
- 事件总线支持进程内、插件跨进程、跨 LAN 设备三种传输，但对模块呈现同一语义。

### 7.3 原生插件 ABI

- 每个插件是独立 APK，声明 `provider` 服务与 `interfaceVersion`。
- 插件通过 AIDL/Binder 暴露接口（契约见 `tools/sdk/aidl/com/paddesk/plugin/IPadDeskPlugin.aidl`）；框架通过 `PackageManager` 元数据发现并按需绑定。
- 插件服务必须使用签名级权限保护（`com.paddesk.app.permission.BIND_PLUGIN`）或由框架校验证书指纹白名单；仅框架可绑定。
- 接口版本规则：`MAJOR` 不兼容升级需新接口名；`MINOR` 只加可选方法/字段；`PATCH` 修复。
- 插件必须实现 `ping()`、`getCapabilities()`、`openSession(capabilityId, paramsJson)`、`invoke(...)`、`closeSession(...)`、`shutdown()` 等基础方法，支持超时与取消。
- 插件崩溃由系统进程隔离，Core 捕获 `DeathRecipient` 并标记能力不可用，不拖垮主进程。
- 插件权限由框架在绑定时校验，插件自身仍需在 AndroidManifest 声明所需系统权限。
- **开发与打包不在平板上完成**：插件工程、AIDL 编译、APK 打包、`.pdpkg` 校验与签名全部在本机工具链完成，详细流程与目录见 `docs/PLUGIN_SDK.md`；工具链位置为 `<repo>/tools/`。

### 7.4 局域网/远端设备协议（LAN Protocol v1）

用于副屏、控制栏、鼠标/键盘、文件传输、状态同步等一切局域网设备交互。完整协议见 `docs/LAN_PROTOCOL.md`，核心约定如下：

**角色与发现**：
- `host`（平板/框架）与 `peer`（PC/手机/其他平板/服务端）；一个设备可同时具备多种角色与能力。
- mDNS/NSD（`_paddesk._tcp`）+ UDP 广播兜底；携带 `deviceId`、`name`、`protoVersion`、`capabilities` 摘要；发现不等于信任。

**配对与认证**：
- 首次配对必须由本机用户在框架内确认，支持 6 位 PIN 码或二维码，交换设备公钥/指纹与长期 token；禁止自动接受。
- 配对窗口默认 120 秒、5 次失败锁定 5 分钟；信任存储记录 Peer、公钥指纹、授权能力、时间与撤销状态（`files/framework/trust/peers.json`）。
- 之后使用长期 token（可撤销）+ 会话随机数；默认 TLS 1.2（自签证书固定指纹），明文仅允许用户显式开启的兼容模式。
- 信任可单独撤销，撤销立即断开该 Peer 活动会话并写审计日志；所有配对/连接/撤销事件进入审计。

**连接与能力协商**：
- `hello/welcome` 交换协议版本、设备身份、角色与能力；认证失败返回 `PAD-NET-003`，版本不兼容返回 `PAD-NET-004`。
- 能力调用必须映射到本机权限与 Peer 授权范围的交集；危险能力默认每次会话确认，未授权一律拒绝。

**消息与流**：
- 消息类型：`hello/welcome`、`pair.request/challenge/prove/response`、`rpc.request/response/error`、`event`、`stream.open/accept/reject/data/close`、`ping/pong`、`bye`。
- 控制消息与流通道分离；流帧头固定 24 字节，支持分片、背压、实时丢帧与文件可靠重传。
- 心跳 5s、超时 15s、指数退避重连；控制消息幂等键；端口默认动态分配，仅监听必要接口。
- 协议错误码：`PAD-NET-001`~`PAD-NET-009`（含配对过期、尝试锁定、信任已撤销）。

### 7.5 错误码标准

统一结构：`{ code, message, retryable, details? }`。完整表见 `spec/error-codes.json`。

| 前缀 | 域 |
|---|---|
| `PAD-MOD-xxx` | 模块/清单/生命周期 |
| `PAD-PKG-xxx` | 包校验/安装/更新 |
| `PAD-PRM-xxx` | 权限/授权 |
| `PAD-CAP-xxx` | 能力/插件 |
| `PAD-NET-xxx` | 网络/局域网/配对 |
| `PAD-DSP-xxx` | 显示/副屏 |
| `PAD-INP-xxx` | 输入注入/无障碍 |
| `PAD-MED-xxx` | 媒体/音视频 |
| `PAD-STO-xxx` | 存储/配额 |
| `PAD-SYS-xxx` | 系统/后台/开机 |
| `PAD-RUN-xxx` | 运行时/崩溃/恢复 |

---

## 8. 显示、输入、媒体、亮度与传感器服务标准

这些是副屏、控制栏、鼠标/键盘、摄像头/麦克风、亮度与传感器能力的基础，必须先抽象为标准服务，不能写死在某个模块里。详细接口、参数、事件与错误码见 `docs/DEVICE_SERVICES.md`。

### 8.1 显示服务（DisplayService）

- **表面（Surface）模型**：`shell`、`module`、`overlay`、`virtual-display`、`remote-display`。
- **显示会话（DisplaySession）**：状态 `negotiating → active → paused → closed/error`。
- **参数协商**：分辨率、缩放、旋转、刷新率、编码格式、码率、延迟/清晰度偏好。
- **能力接口**：
  - `display.capture.start/stop`（需 `core.display.capture` + 系统录屏授权）
  - `display.present.create/attach/update/close`（远端/第二显示呈现）
  - `display.snapshot`（截图，需权限）
- **Android 7 约束**：屏幕捕获必须经 `MediaProjection` 用户确认，不能静默后台录屏；非 root 无法真正创建系统级“扩展桌面”，副屏通过镜像/虚拟显示呈现框架内容或受控应用画面实现；插件负责编码与传输，Core 负责会话/权限/生命周期。
- **降级策略**：性能不足时自动降低分辨率/帧率/码率，并在诊断页可见。

### 8.2 输入服务（InputService）

- 输入事件统一模型：`pointer`（move/down/up/scroll）、`key`（down/up/text）、`gesture`（tap/swipe/pinch）、`axis`。
- 坐标系统一为相对显示会话的归一化坐标或像素坐标，带 `displayId`、`surfaceId`、时间戳。
- 能力接口：`input.inject.pointer/key/gesture`、`input.capture`（如未来支持）。
- **Android 7 约束**：非 root 注入需用户启用 `AccessibilityService`（API 24+ 支持 `dispatchGesture`）；插件声明 `core.input.accessibility`，框架引导用户在系统设置中开启并检测状态。
- 安全：输入注入默认关闭，必须按会话授权并显示明显指示；禁止后台静默控制。

### 8.3 媒体服务（MediaService）

- 能力：`media.microphone.start/stop`、`media.camera.open/close/snapshot`、`media.playback.start/stop`、`media.record.start/stop`、`media.encode.info`。
- 权限：`core.media.camera` / `core.media.microphone` / `core.media.record` 等（dangerous）+ 对应 Android 运行时权限（`CAMERA`、`RECORD_AUDIO`）；缺一返回 `PAD-MED-001`。
- 会话：摄像头/麦克风使用 `sessionId` 会话；默认单路独占，冲突返回 `PAD-MED-002`；模块停止/切后台/关闭自动释放；仅前台活动模块或前台服务可采集。
- 数据：音频/视频帧通过二进制流（`streamId`）传输，不塞入 JSON；帧带序号、时间戳与格式参数。
- 隐私：禁止后台静默采集；会话期间在状态栏/诊断页显示使用状态；插件必须在关闭/销毁时释放硬件。
- 设备能力：本机具备前置/后置摄像头特征与麦克风；不存在/不可用返回 `PAD-MED-004`/`PAD-MED-005`，格式不支持返回 `PAD-MED-003`，硬件/系统错误返回 `PAD-MED-007`。
- 性能：2GB 内存设备优先硬件编解码；限制同时活动媒体会话数量并给出标准错误 `PAD-MED-002`（资源忙）。

#### 8.3.1 语音唤醒服务（WakeWordService，0.14.0）

- **定位**：框架核心能力，离线关键词唤醒（KWS）；任何模块可订阅唤醒事件并执行自己的业务。使用 sherpa-onnx 中文 zipformer KWS 模型（wenetspeech 3.3M mobile，拼音声母/韵母建模，模型约 4.6MB，随 APK 打包，完全离线）。
- **运行形态**：Android 前台服务（常驻通知“PadDesk 语音唤醒”，`foregroundServiceType="microphone"`，持有 `PARTIAL_WAKE_LOCK`）；`AudioRecord` 16kHz 单声道 PCM16，每 0.1s 送入 KWS。默认唤醒词“小爱同学”（`keywords.txt` 可在构建时替换）。
- **能力**（权限 `core.voice.wakeword`，dangerous + Android `RECORD_AUDIO`，缺失返回 `PAD-MED-001`）：
  - `voice.wakeword.start({ threshold?: 0.05..0.95 })`：启动并开始监听；默认阈值 0.25，越低越灵敏；返回 `{ running, listening, triggered, paused, keyword, threshold, sampleRate }`。
  - `voice.wakeword.stop()`：停止服务并释放麦克风。
  - `voice.wakeword.resume()`：唤醒触发后（框架已释放麦克风）由业务模块在完成录音/回复后调用，恢复监听。
  - `voice.wakeword.status()`：查询状态。
- **事件**：检测到唤醒词后先释放 `AudioRecord`，再向事件总线发布 `core.voice.wakeword.detected`（payload `{ keyword, ts }`）。若 30 秒内未收到 `resume`，框架自动恢复监听（若麦克风正被模块会话占用则稍后重试）。
- **与麦克风会话互斥**：监听期间模块调用 `media.microphone.start` 时，框架自动暂停唤醒监听并释放硬件；麦克风会话停止后自动恢复。唤醒触发后的录音由业务模块正常调用 `media.microphone.start` 完成。
- **错误**：初始化/模型失败返回 `PAD-MED-007`；启动超时返回 `PAD-MED-007`（retryable）。

### 8.4 亮度与自动亮度（DisplayService）

- **作用域分离**：
  - `window`：只调整当前模块/框架表面亮度（`WindowManager.LayoutParams.screenBrightness`），需要 `core.display.brightness`（sensitive），无需系统设置权限。
  - `system`：调整系统全局亮度或自动亮度模式（`Settings.System.SCREEN_BRIGHTNESS` / `SCREEN_BRIGHTNESS_MODE`），需要 `core.display.brightness` + `core.system.settings`，并由用户通过系统设置页授予 `WRITE_SETTINGS`。
- **能力接口**：`display.brightness.get({scope})` 返回 `{level:0..255, mode:"manual"|"auto", autoSupported, hasLightSensor}`；`display.brightness.set({scope, level?, mode?})` 执行设置。
- **自动亮度可用性**：必须同时满足“存在环境光传感器（`TYPE_LIGHT`）”与“系统亮度模式设置可写”才返回 `autoSupported: true`；否则 `mode:"auto"` 返回 `PAD-DSP-006`，不得伪造或模拟自动亮度。
- **权限错误**：缺少 `WRITE_SETTINGS` 返回 `PAD-DSP-007`（可引导用户授权后重试）；参数非法返回 `PAD-DSP-003`。
- **事件**：`core.display.brightness.changed`、`core.display.brightness.mode.changed`。
- **本机现状**：XP22A 有环境光传感器且系统亮度设置存在，窗口亮度可用；系统自动亮度需用户授予 `WRITE_SETTINGS` 后启用，否则按不可用处理。

### 8.5 传感器服务（SensorService）

- 权限：统一使用 `core.sensors.device`（sensitive，首次使用弹窗确认）；位置/蓝牙/USB 分别使用独立权限，不得混用。
- 能力接口：`sensors.availability({types?})`、`sensors.subscribe({types, rateHz?, maxLatencyMs?})`、`sensors.unsubscribe({subscriptionId})`、`sensors.read({type, timeoutMs?})`。
- 标准类型：`accelerometer`、`gyroscope`、`magnetometer`、`light`、`proximity`、`gravity`、`linear_acceleration`、`rotation_vector`、`step_counter`、`step_detector`、`pressure`、`ambient_temperature`、`relative_humidity`、`orientation`；映射、单位、坐标与精度定义见 `docs/DEVICE_SERVICES.md` 第 4 节。
- 数据：事件 `core.sensors.data` 携带 `subscriptionId/type/timestampNs/accuracy/values`；高频数据走流通道；仅活动模块可订阅，后台订阅需 `core.system.foreground` 并用户确认。
- 节流与预算：网页模块默认 15Hz、上限 50Hz；单模块最多 4 个订阅、全框架最多 8 个；超限返回 `PAD-SEN-003`；模块停止自动取消订阅。
- 不可用：设备不存在该传感器返回 `PAD-SEN-001`，不得返回模拟数据；类型/频率不支持返回 `PAD-SEN-002`。
- **本机现状**：XP22A 当前暴露 `accelerometer`（重力）、`proximity`、`light`；未暴露 `gyroscope`、`magnetometer`，调用这些类型必须返回 `PAD-SEN-001` 并由调用方降级。

---

## 9. 数据与存储规范

- **框架私有目录**（应用内部，其他应用不可直接访问）：配置、状态、日志、插件缓存、模块私有数据。
- **模块可见目录**：`/sdcard/PadDesk/modules/<dir>/`（Android 7 兼容）；未来通过 `StorageProvider` 抽象迁移到 SAF/应用专属目录。
- **命名空间**：`ConfigStore`/`StateStore`/`FileStore` 按 `moduleId` 隔离；模块只能访问自己的命名空间和明确授权的共享区域。
- **原子写**：配置/状态采用“写临时文件 + fsync + 重命名”，避免断电损坏。
- **配额**：模块存储配额（默认 100MB，可声明调整），超限返回 `PAD-STO-002`；日志/缓存有上限与轮转。
- **备份与恢复**：框架配置/模块清单/权限可导出诊断包；恢复时校验版本并执行迁移。
- **敏感数据**：token、配对密钥、密码不得明文写入共享存储；使用应用私有存储或 Android Keystore（如设备支持）。Peer 信任记录存放于 `files/framework/trust/peers.json`（原子写、仅框架进程可读），长期 token/私钥通过 `secretRef` 指向私有加密存储。
- **审计**：配对/撤销/敏感能力调用记录写入私有审计日志；诊断导出只包含摘要与哈希前缀，不包含密钥、token 明文或原始媒体/传感器数据。

---

## 10. 安全模型

### 10.1 信任等级

| 等级 | 来源 | 策略 |
|---|---|---|
| builtin | 框架内置 | 完全信任，仍受权限约束 |
| signed | 可验证签名/哈希的发布包 | 允许安装，权限按声明审批 |
| local | 用户手动放入目录的模块 | 默认最小权限，敏感能力逐项确认，提示风险 |
| untrusted | 来源不明/校验失败 | 拒绝启用 |

### 10.2 网页模块隔离

- **独立来源**：每个网页模块使用独立 origin（独立回环端口或受控隔离来源），不得与 Shell 或其他模块同源。
- **iframe sandbox**：限制 `allow-same-origin`/`allow-top-navigation`/`allow-popups` 等，默认最小集合。
- **CSP**：模块页面默认禁止内联远程脚本、未声明外部连接；网络访问按权限与白名单。
- **无直接 Core API**：模块只能通过 Bridge 调用经授权能力；不能访问 `/api/modules`、`/api/launch` 等内部接口。
- **令牌**：Shell/Bridge 使用每次启动随机令牌，模块绑定独立会话令牌；令牌不出现在日志。
- **应用启动**：禁止任意 `pkg` 启动；仅允许 `app` 模块声明且已安装的包，或经用户确认的 Intent。
- **本地服务**：仅监听 `127.0.0.1`，校验 Host/Origin/令牌，限制请求大小与并发，防止本机其他应用滥用。
- **完整性**：包支持 SHA-256 校验与签名；校验失败拒绝加载并记录 `PAD-PKG-*`。
- **审计**：权限授予/撤销、敏感能力调用（摄像头/麦克风/系统亮度/传感器/输入注入）、配对/连接/撤销、安装/卸载写入审计日志。
- **局域网配对安全**：未配对设备无任何 RPC 权限；配对必须用户确认并校验公钥指纹；默认 TLS 1.2 + token 认证；明文兼容模式默认关闭且界面持续提示；Peer 权限按能力逐项授予，可随时撤销。
- **硬件与传感器隐私**：摄像头/麦克风/传感器/亮度均经权限与会话管理；禁止后台静默采集；传感器原始数据不落盘、不写日志、不默认暴露给局域网；不存在的硬件不得伪造数据。
- **工具链与签名**：插件/模块开发打包仅在本机完成，平板不保存签名密钥、不运行构建工具；插件 APK 需签名级绑定权限或证书指纹校验。

---

## 11. 稳定性、恢复与资源约束

- **进程隔离**：网页模块运行于 Gecko 内容进程；插件运行于独立 APK 进程；外部 app 独立进程。任一崩溃不拖垮主进程。
- **渲染崩溃恢复**：监听 Gecko 内容进程/会话崩溃与无响应，记录错误码，自动重建会话并回到安全页面；连续失败进入安全模式。
- **看门狗**：核心服务心跳与卡顿检测；模块启动超时/调用超时强制终止或标记异常。
- **退避重启**：模块崩溃后 1s/5s/15s 退避，超过阈值禁用并通知用户，可手动恢复。
- **安全模式**：仅加载内置 Shell 与禁用第三方模块，提供诊断页、日志导出、修复/回滚入口。
- **开机与桌面**：可选设为默认桌面/开机自启；启动后恢复上次状态（若配置允许）；全屏沉浸、屏幕常亮、返回键语义标准化。
- **网络恢复**：Wi-Fi 切换/断网/休眠唤醒后自动重新发现与重连；离线状态 UI 明确。
- **存储/权限异常**：存储满、权限被撤销、模块目录被删除时返回标准错误并可恢复。
- **资源预算（2GB 设备基线）**：框架主进程目标 < 120MB PSS；同时仅允许有限个活动 Gecko 模块视图（建议 1 个前台 + 预加载策略可配置；主页小部件受 8 行 × 16 列单页网格容量限制，空间不足时保留为卡片）；媒体/录屏会话默认单路；后台任务必须声明并可被系统/用户限制。
- **诊断**：环形日志（默认 2MB/模块 + 2MB 核心）、错误码、健康状态、能力列表、网络会话、导出诊断包。

---

## 12. 版本与兼容规范

- **框架版本**：`frameworkVersion`（SemVer）+ `apiLevel`（整数，破坏性接口变更递增）。
- **清单版本**：`schemaVersion`（整数）；框架支持范围明确，超出范围标记不兼容。
- **能力版本**：每个能力独立 SemVer；调用方声明最低版本，提供者协商返回实际版本。
- **插件 ABI 版本**：`interfaceVersion`（整数/语义版本），MAJOR 变更需新接口，不静默降级。
- **LAN 协议版本**：`protoVersion`，握手协商；不兼容明确报错。
- **兼容承诺**：
  - 同一 `apiLevel` 内只新增可选字段/方法/权限，不改变已有语义。
  - 废弃能力先标记 `deprecated` 至少一个小版本周期，再移除。
  - 框架升级不得删除模块私有数据；迁移失败可回滚。
- **清单演进**：新增字段必须可选或有默认值；未知 `x-*` 字段保留；`schemaVersion` 升级提供迁移器。0.6.0 新增的 `ui.defaultMode="widget"` 与 `ui.widget` 为可选增量，保持 `schemaVersion=1`；旧框架忽略未知 `ui` 值并按普通卡片展示。0.11.0 将小部件网格扩展为 16 列（`w` 1–16）；0.12.0 将网格扩展为 16 列 × 8 行（`w` 1–16、`h` 1–8，默认 4×2）并引入框架内置小部件（时间日期 4×2），保留第 1 行第 16 列给右上角控件；0.13.0 增加桌面编辑模式（长按进入、虚线网格、拖动移动与本地布局持久化），仍保持 `schemaVersion=1`；旧清单数值按新网格解释。0.15.0 为 `provides` 增加可选标准接口描述字段（`title`/`description`/`whenToUse`/`parameters`/`returns`/`examples`/`linkable`），新增权限 `core.module.link` 与能力目录桥接、首次联动手动确认与授权存储，保持 `schemaVersion=1`，旧清单与旧式 `requires` 调用继续兼容。

---

## 13. 工程化、构建与验收标准

- **构建可复现**：依赖版本固定并本地/离线仓库可用；构建脚本不依赖个人临时目录；输出带版本号与校验和。
- **签名**：发布使用正式签名密钥（非调试签名）；支持升级签名校验。
- **自动化检查**：
  - 清单 JSON Schema 校验
  - 模块包哈希/签名校验
  - 单元测试（权限、版本比较、协议编解码、存储）
  - 设备冒烟测试（安装、启动、打开模块、返回、重启恢复、断网重连）
  - 升级/降级/回滚测试
- **文档**：每个能力有接口文档、权限说明、错误码、示例；每个模块有 README。
- **本机工具链**：模块/插件开发、清单校验、`.pdpkg` 打包、签名与插件 APK 编译均在本机 `<repo>/tools/` 与既定 JDK 17/Android SDK 路径完成，不依赖平板端构建；工具链使用有界内存与低优先级，禁止在本机运行 Gradle 构建框架。详见 `docs/PLUGIN_SDK.md`。
- **验收清单（Definition of Done）**：
  1. 新模块只需清单 + 资源/APK，不改框架代码即可安装运行。
  2. 新原生能力以插件 APK 接入，Core 无需改动或仅注册元数据。
  3. 未授权调用全部被拒绝并返回标准错误码。
  4. 模块崩溃/删除不影响框架和其他模块。
  5. 断网/重连/配对失败有明确状态与恢复。
  6. 重启后可恢复配置/模块状态；崩溃可自动恢复或进入安全模式。
  7. 诊断页能看到模块状态、权限、日志与错误。

---

## 14. 扩展规则：以后加新功能怎么做

1. **纯界面/交互功能** → 新建 `web` 模块，只声明所需权限与能力，通过 Bridge 调用。
2. **需要系统权限/原生代码** → 新建 `plugin` APK，实现标准能力接口并注册能力；模块通过 `requires` 调用，不直接绑定插件。
3. **局域网/远端设备** → 新建 `bridge` 模块（或 plugin），使用 `NetworkService`/`PeerManager` 与 LAN Protocol v1；设备能力映射为标准 Capability。
4. **副屏/投屏/录制** → 通过 `display.*` 能力组合：捕获插件 + 编码插件 + 传输桥 + 显示端呈现；Core 只管理会话与权限。
5. **鼠标/键盘/控制栏** → 通过 `input.*` 能力 + `bridge` 传输；输入注入由无障碍插件提供。
6. **摄像头/麦克风/媒体** → 通过 `media.*` 能力与 `MediaService` 会话模型；采集插件负责硬件，Core 负责权限/占用/生命周期。
7. **屏幕亮度/自动亮度** → 通过 `display.brightness.get/set`，区分 `window`/`system` 作用域；自动亮度先探测环境光传感器与系统设置能力，不支持则返回标准错误。
8. **陀螺仪等传感器** → 通过 `sensors.*` 能力与 `SensorService`；只使用标准类型与单位，设备不存在时返回 `PAD-SEN-001`。
9. **新模块类型/新服务域** → 在规范中新增类型定义、权限前缀、错误码域与 Schema 字段，提升 `apiLevel`/`schemaVersion`，提供迁移与兼容期。
10. **禁止**：模块直接修改框架数据库/配置、绕过 Bridge 调系统 API、硬编码依赖某个插件实现、在 Core 中写业务分支、在平板上构建插件/模块包。

---

## 15. 分阶段实施路线（与当前实现对照）

| 阶段 | 内容 | 当前状态（0.15.0：P0–P1 完成，P2 基础与模块能力自描述/手动联动确认、P3 局域网运行时与无线模块部署、P4 部分运行时完成，规范 v1.11） |
|---|---|---|
| P0 规范 | 本文档 + manifest Schema + 权限/错误码表 + LAN/设备/插件详细规范 | 已完成（当前规范 v1.11：含 0.9.0 无线模块部署标准、0.14.0 离线语音唤醒、0.15.0 模块能力自描述与联动；权限/错误码目录同步扩展） |
| P1 核心加固 | 清单校验/版本兼容、每模块独立来源与沙箱、Bridge 令牌、权限管理、配置/状态存储、日志/诊断、崩溃恢复、全屏/默认桌面/开机自启、主页小部件宿主 | 已完成：随机令牌核心 API、每模块独立本地来源 + CSP + 沙箱 iframe、JS Bridge、权限默认拒绝/弹窗/持久化、模块原子配置存储、环形日志与诊断页、GeckoView 会话崩溃恢复、沉浸式全屏、开机自启接收器、清单兼容校验；0.6.0 新增小部件模式（`ui.defaultMode=widget`、`ui.widget`、`/api/open?mode=widget`、多 iframe RPC 路由、可见性通知与差异更新）；0.11.0 改为 16 列自由尺寸单页网格；0.12.0 扩展为 16 列 × 8 行（`w` 1–16、`h` 1–8，行优先首次适配放置，溢出保留为卡片），新增框架内置时间日期小部件（16×2）与底部固定模块行 |
| P2 插件体系 | 插件 APK 发现/绑定、AIDL 接口、能力注册、前台服务、权限审计 | 基础已完成：插件 APK 发现与清单校验、首次安装授权确认与持久化、AIDL 绑定与能力调用、权限/能力/插件审计（`audit.log`）、插件管理页；独立前台服务与插件崩溃/重绑完善待补 |
| P3 网络与设备 | NetworkService、PeerManager、LAN 协议、发现/配对/TLS、流通道、重连 | 已完成基础运行时：UDP 45892 + NSD 发现、TLS 1.2 + 自签证书/指纹固定、PIN 配对与确认/锁定/过期/撤销、信任与密钥存储、两轮会话握手/心跳/退避重连、RPC 幂等与限流、24 字节帧头流通道与背压、明文兼容模式（默认关闭）、`network.*` 模块能力与 `core.net.*` 事件、局域网管理页与审计；0.9.0 新增无线模块部署（`module.*` RPC、`module.package` 流上传、校验/原子安装/回滚、`paddesk-tool deploy`）；副屏/控制栏等具体业务插件待后续基于该标准开发 |
| P4 显示/输入/媒体 | DisplayService/InputService/MediaService/SensorService、亮度/自动亮度、录屏插件、无障碍输入插件、副屏/控制栏示例 | 部分完成：内置 SensorService（可用性/订阅/读取）、DisplayService（窗口/系统/自动亮度、MediaProjection 录屏 JPEG 帧流、Shell 显示设置：手动/自动亮度、息屏时间、睡眠模式、模拟息屏显示）、MediaService（麦克风/摄像头预览与拍照/播放/录音/编码器查询）、事件总线与字节流通道、前台活动通知；无障碍输入注入与硬件能力插件化待实现 |
| P5 工具链 | `.pdpkg` 打包/校验 CLI、模块模板、SDK、自动化测试、发布签名、离线依赖仓库 | 部分：手动构建脚本 + 本机 `tools/`（`paddesk-tool`、模板、SDK/AIDL、插件构建脚本）；0.9.0 新增 `paddesk-tool discover/pair/deploy/modules/logs/remove` 无线部署与检查命令；自动化测试与离线仓库待完善 |

> 在 P2–P4 完成前，现有 `web`/`app` 模块继续可用；新功能应优先按规范设计接口，避免把临时逻辑写进 Shell/Core。规范新增的权限/错误码已进入目录，运行时在对应阶段实现能力前会拒绝未实现的调用并返回标准错误。

---

## 16. 已知限制与关键决策

- **Android 7.1 限制**：MediaProjection 必须用户确认；输入注入依赖无障碍服务且需用户手动开启；非 root 无法实现系统级扩展桌面/静默安装/真正 USB HID 设备模式；后台保活受系统限制；修改系统亮度/自动亮度/息屏时间需 `WRITE_SETTINGS` 用户授权（`Settings.ACTION_MANAGE_WRITE_SETTINGS`）；非 root 无法实现硬件级息屏显示，框架以最低亮度黑底时钟模拟。
- **本机硬件实测（XP22A）**：系统特征声明摄像头（前后置、闪光灯、自动对焦）与麦克风；传感器仅暴露 `accelerometer`（重力）、`proximity`、`light`，未暴露 `gyroscope`/`magnetometer`；系统亮度设置存在（`screen_brightness`、`screen_brightness_mode`）。框架必须按实际探测结果返回可用性，不得模拟缺失硬件。
- **GeckoView**：当前固定 131（非最新但可运行）；APK 体积约 75MB，内存占用需按 2GB 设备预算管理；升级引擎需按兼容矩阵回归测试。
- **存储**：当前 `/sdcard/PadDesk` 适用于这台 Android 7 平板；未来迁移由 `StorageProvider` 抽象承接。
- **局域网安全**：默认要求配对令牌；明文/TLS 策略可配置，但禁止未认证设备直接调用敏感能力。
- **模块信任**：用户手动放入的模块视为 local 信任级，敏感权限逐项确认；不承诺沙箱能抵御内核级攻击，但保证框架 API 层面的权限边界。
- **小部件资源**：主页小部件区域为固定 16 列 × 8 行单页网格（0.12.0），第 1 行第 16 列保留给右上角控件，内置时间日期小部件占左上 4×2，其余按 `order` 顺序以行优先首次适配放置，空间不足的小部件保留为卡片；小部件与全屏模块共用同一个 Gecko 会话进程，长时间常驻会占用内存，模块应通过 `PadDesk.visibility` 在不可见时暂停轮询；`ui.widget.refresh` 最小生效 10 秒且仅可见时触发。

---

## 17. 术语表

- **Module（模块）**：独立安装的功能单元，有 `manifest.json`。
- **Plugin（插件）**：提供原生系统能力的独立 APK。
- **Capability（能力）**：可被授权调用的功能接口，带版本与提供者。
- **Permission（权限）**：模块调用能力/访问资源的许可。
- **Bridge（桥）**：网页模块与框架之间的受控通信层；也指局域网设备适配模块类型。
- **Peer（对端）**：通过局域网协议连接的远端设备。
- **Surface（表面）**：显示输出目标（本机窗口、虚拟显示、远端显示）。
- **Session（会话）**：一次显示/输入/网络交互的生命周期实例。
- **Stream（流）**：用于音视频/文件/大批量数据的二进制通道。
- **安全模式**：禁用第三方模块、仅保留核心与诊断的最小运行模式。
- **Trust Store（信任存储）**：保存已配对 Peer 公钥指纹、授权能力与撤销状态的框架私有记录。
- **Auto Brightness（自动亮度）**：由环境光传感器与系统亮度模式共同支持的屏幕亮度策略；硬件或系统不支持时不得模拟。

---

## 18. 相关规范文档

| 文档 | 内容 |
|---|---|
| `docs/FRAMEWORK_SPEC.md` | 总规范：架构、模块、权限/能力、服务、通信、存储、安全、恢复、版本、工程、路线 |
| `docs/LAN_PROTOCOL.md` | 局域网发现、配对状态机、信任存储、会话认证、RPC、流通道、错误码 |
| `docs/DEVICE_SERVICES.md` | 摄像头/麦克风会话、播放录制、窗口/系统亮度与自动亮度、传感器类型/单位/节流/错误码 |
| `docs/PLUGIN_SDK.md` | 插件 ABI、AIDL 契约、`.pdpkg` 格式、本机开发/打包/签名流程与工具链位置 |
| `spec/manifest.schema.json` | 模块清单 JSON Schema v1 |
| `spec/permissions.json` | 标准权限目录与风险等级 |
| `spec/error-codes.json` | 统一错误码表（含 `PAD-SEN` 传感器域） |
