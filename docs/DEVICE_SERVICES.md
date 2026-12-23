# PadDesk 设备能力服务规范（媒体 / 亮度 / 传感器）

- 文档版本：1.0
- 关联文档：`docs/FRAMEWORK_SPEC.md`、`docs/LAN_PROTOCOL.md`、`spec/permissions.json`、`spec/error-codes.json`
- 状态：正式规范基线，对应实施路线 P4（DisplayService / MediaService / SensorService 及对应插件）
- 适用设备：希沃 XP22A（Android 7.1.2，非 root，2GB RAM），并保留向更高 Android 版本迁移的边界

本文档定义平板摄像头、麦克风、屏幕亮度/自动亮度、陀螺仪等传感器的**标准调用方式**。所有能力必须通过 `CapabilityBroker` 调用，模块不能直接访问 Android 硬件 API；能力的具体实现由原生插件（`plugin` 类型 APK）提供，Core 负责权限、仲裁、生命周期、事件与错误映射。

---

## 1. 通用调用规则

1. **统一入口**：网页模块使用 JS Bridge `PadDesk.invoke(capability, args)` 或 `PadDesk.call(...)`；插件通过 AIDL 实现对应能力；局域网对端通过 LAN Protocol v1 的 `rpc.request` 调用（需额外 Peer 授权）。
2. **权限先行**：每个能力在 `spec/permissions.json` 有对应权限 ID。模块必须在 `manifest.json` 的 `permissions` 中声明，并在 `requires` 中声明所需能力（可选 `optional: true`）。
3. **默认拒绝**：危险能力（摄像头、麦克风、录屏、输入注入）默认拒绝；首次调用由框架弹出权限确认，必要时再触发 Android 系统运行时权限。
4. **会话化**：摄像头、麦克风等独占硬件使用会话（`sessionId`）模型；会话有明确状态机、超时、释放规则，模块停止/退出/切到后台时自动释放。
5. **异步与流**：所有采集/订阅接口异步返回；持续数据（音频帧、视频帧、高频传感器）通过流通道或分页事件传递，禁止把大块二进制塞进 JSON 控制消息。
6. **可诊断**：每次失败返回标准错误码、可读信息和 `retryable`；能力可用性、活动会话、权限状态在诊断页可见。
7. **不伪造能力**：设备没有的硬件（例如本机未暴露的陀螺仪）必须明确返回“不可用”，不得返回模拟/假数据；调用方应提供降级界面。

标准错误结构：

```json
{
  "ok": false,
  "error": {
    "code": "PAD-MED-002",
    "message": "media resource busy",
    "retryable": true,
    "details": { "resource": "camera", "holder": "local.camera" }
  }
}
```

---

## 2. 媒体服务（MediaService）

### 2.1 能力列表

| 能力 ID | 权限 | 说明 | 主要参数 | 返回 |
|---|---|---|---|---|
| `media.microphone.start` | `core.media.microphone` + Android `RECORD_AUDIO` | 打开麦克风采集会话 | `{ sampleRate?: 8000/16000/44100/48000, channels?: 1/2, encoding?: "pcm16", frameMs?: 20, echoCancellation?: bool, noiseSuppression?: bool }` | `{ sessionId, streamId, sampleRate, channels, encoding, frameMs }` |
| `media.microphone.stop` | 同上 | 关闭麦克风会话并释放硬件 | `{ sessionId }` | `{ ok: true }` |
| `voice.wakeword.start` | `core.voice.wakeword` + Android `RECORD_AUDIO` | 启动离线语音唤醒前台服务并监听 | `{ threshold?: 0.05..0.95 }` | `{ running, listening, triggered, paused, keyword, threshold, sampleRate }` |
| `voice.wakeword.stop` | 同上 | 停止唤醒服务并释放麦克风 | `{}` | `{ running: false, ... }` |
| `voice.wakeword.resume` | 同上 | 唤醒触发后恢复监听 | `{}` | 状态对象 |
| `voice.wakeword.status` | 同上 | 查询唤醒服务状态 | `{}` | 状态对象 |
| `media.camera.open` | `core.media.camera` + Android `CAMERA` | 打开摄像头预览/采集会话 | `{ facing?: "front"|"back", width?: int, height?: int, fps?: int, format?: "yuv420"|"jpeg" }` | `{ sessionId, streamId, facing, width, height, fps, format }` |
| `media.camera.close` | 同上 | 关闭摄像头会话 | `{ sessionId }` | `{ ok: true }` |
| `media.camera.snapshot` | `core.media.camera` | 单帧拍照（基于活动或新建会话） | `{ sessionId?, format?: "jpeg"|"png", quality?: 1..100 }` | `{ streamId, format, width, height, byteLength }` |
| `media.playback.start` | `core.media.playback` | 播放音频/视频文件或流 | `{ uri?: string, streamId?: string, volume?: 0.0..1.0, loop?: bool }` | `{ sessionId }` |
| `media.playback.stop` | `core.media.playback` | 停止播放并释放音频焦点 | `{ sessionId }` | `{ ok: true }` |
| `media.record.start` | `core.media.record` + 对应采集权限 | 录制音频/视频到模块私有文件 | `{ source: "microphone"|"camera"|"both", container: "m4a"|"mp4", path, maxDurationMs? }` | `{ sessionId, path }` |
| `media.record.stop` | `core.media.record` | 停止录制并封装文件 | `{ sessionId }` | `{ sessionId, path, durationMs, sizeBytes }` |
| `media.encode.info` | `core.media.encode` | 查询可用编解码器与硬件支持 | `{ kind: "audio"|"video" }` | `{ codecs: [{ name, hardware, maxWidth?, maxHeight?, maxFps? }] }` |

> 能力版本初始均为 `1.0.0`。能力 ID 采用 `domain.action[.subaction]` 命名，新增能力必须更新本表与权限目录。

### 2.2 麦克风标准

- **默认参数**：`sampleRate: 16000`、`channels: 1`、`encoding: "pcm16"`、`frameMs: 20`；模块可按设备能力请求其他值，不支持时返回 `PAD-MED-003`。
- **数据通道**：`start` 返回 `streamId`；音频帧以二进制流（`kind: "audio"`）推送，每帧包含 `seq`、`tsMs`、`sampleRate`、`channels`、`encoding`、`payload`。JS Bridge 通过 `PadDesk.stream.read(streamId)` 或事件回调获取分块，不得用 base64 塞入普通事件。
- **权限**：框架权限 `core.media.microphone`（dangerous）+ Android `RECORD_AUDIO` 运行时权限。两者缺一返回 `PAD-MED-001`；用户拒绝系统权限时记录状态，下次调用可重新引导。
- **会话规则**：
  - 默认同一时刻只允许 1 个麦克风会话；被占用时返回 `PAD-MED-002`，`details.holder` 给出持有模块 ID。
  - 只有前台活动模块或获得 `core.system.foreground` 的前台服务可采集；模块切到后台/关闭时框架自动 `stop` 并释放。
  - 开始采集时框架在状态栏/诊断页显示麦克风使用状态；停止后立即释放 `AudioRecord`。
  - 采集期间不得同时被其他模块抢占；用户可在诊断页强制释放会话。
- **系统约束**：Android 7 上 `AudioRecord` 需在主线程外创建；采样率/缓冲区按设备支持选择，初始化失败返回 `PAD-MED-005`；权限被系统撤销返回 `PAD-MED-001`。

### 2.3 摄像头标准

- **参数**：`facing` 默认 `front`（本机有前置与后置/闪光灯特征，按 `CameraManager`/`Camera` 实际列表校验）；分辨率按设备支持列表取最接近值并在返回中给出实际 `width/height/fps`；默认 `format: "yuv420"` 供分析，`jpeg` 用于快照。
- **数据通道**：`open` 返回 `streamId`，视频帧以二进制流（`kind: "video"`）推送，携带 `seq`、`tsMs`、`width`、`height`、`format`、关键帧标记；预览表面由框架/插件管理，不直接暴露给网页模块。
- **权限**：`core.media.camera`（dangerous）+ Android `CAMERA` 运行时权限；缺一返回 `PAD-MED-001`。系统权限弹窗必须由框架引导，插件不得自行弹窗。
- **会话规则**：默认同一时刻只允许 1 个摄像头会话；占用返回 `PAD-MED-002`；模块停止/切后台自动释放；拍照 `snapshot` 结果通过 `streamId` 返回，不写入共享目录，除非模块有 `core.storage.shared.write`。
- **设备不可用**：设备无摄像头、被系统/其他应用占用、打开失败分别返回 `PAD-MED-004`、`PAD-MED-002`、`PAD-MED-007`。
- **隐私**：禁止后台静默打开摄像头；会话期间显示使用指示；插件必须在 `onDestroy`/`shutdown` 释放相机资源。

### 2.4 播放/录制与编解码

- 播放使用音频焦点策略：开始播放请求音频焦点，被其他应用/系统打断时暂停并发送 `core.media.playback.interrupted` 事件；停止时释放焦点与解码器。
- 录制文件只能写入模块私有目录或已授权的共享目录；路径必须经 `FileStore` 规范化校验，禁止 `..` 越界；配额超限返回 `PAD-STO-002`。
- 2GB 设备默认最多 1 路硬件编码会话；多路请求返回 `PAD-MED-002`；优先硬件编解码，不支持时返回 `PAD-MED-003` 或降级软件编码并在结果中标记 `hardware: false`。

### 2.5 媒体事件

- `core.media.microphone.started` / `stopped` / `error`
- `core.voice.wakeword.detected`：离线唤醒命中，payload `{ keyword, ts }`
- `core.media.camera.opened` / `closed` / `error`
- `core.media.playback.started` / `interrupted` / `stopped`
- `core.media.record.started` / `stopped` / `error`
- 事件 payload 包含 `moduleId`、`sessionId`、能力 ID、状态与错误码（如有）。

### 2.6 媒体插件契约

提供媒体能力的插件在 `manifest.json` 中声明：

```json
{
  "type": "plugin",
  "package": "local.plugin.media",
  "provider": {
    "authority": "local.plugin.media.provider",
    "service": "local.plugin.media.MediaService",
    "interfaceVersion": "1.0.0",
    "capabilities": [
      { "id": "media.microphone.start", "version": "1.0.0" },
      { "id": "media.camera.open", "version": "1.0.0" }
    ]
  }
}
```

插件实现 AIDL 方法 `openSession(capabilityId, paramsJson)`、`closeSession(sessionId)`、`snapshot(...)`、`ping()`、`getCapabilities()`、`shutdown()`；Core 在调用前完成权限与占用仲裁，插件内部只执行已授权的会话，不得绕过框架直接接受其他模块调用。

---

## 3. 显示亮度与自动亮度

亮度属于 `DisplayService`，分为两个作用域，避免模块随意修改系统设置：

| 作用域 | 影响范围 | 所需权限 | Android 约束 |
|---|---|---|---|
| `window` | 当前模块/框架窗口的表面亮度 | `core.display.brightness`（sensitive） | 通过 `WindowManager.LayoutParams.screenBrightness`，无需系统设置权限 |
| `system` | 系统全局亮度/自动亮度模式 | `core.display.brightness` + `core.system.settings` | 修改 `Settings.System.SCREEN_BRIGHTNESS` / `SCREEN_BRIGHTNESS_MODE` 需用户授予 `WRITE_SETTINGS`（`Settings.ACTION_MANAGE_WRITE_SETTINGS` 引导页） |

### 3.1 能力接口

| 能力 ID | 权限 | 参数 | 返回 |
|---|---|---|---|
| `display.brightness.get` | `core.display.brightness` | `{ scope: "window"|"system" }` | `{ scope, level: 0..255, mode: "manual"|"auto", autoSupported, hasLightSensor }` |
| `display.brightness.set` | `core.display.brightness`（`system` 另需 `core.system.settings`） | `{ scope, level?: 0..255, mode?: "manual"|"auto" }` | `{ scope, level, mode }` |

- `level` 统一为 `0..255` 整数；超出范围返回 `PAD-DSP-003`。
- `scope: "window"` 只影响调用模块所在表面，不改变系统全局亮度；模块关闭/切后台时恢复默认。
- `scope: "system"` 需先检查 `Settings.System.canWrite(context)`；未授权返回 `PAD-DSP-007`（`retryable: true`），框架通过系统设置页引导用户授权，不得静默修改或使用反射绕过。
- 设置自动亮度：`mode: "auto"` 映射到 `SCREEN_BRIGHTNESS_MODE_AUTOMATIC`；`mode: "manual"` 映射到 `SCREEN_BRIGHTNESS_MODE_MANUAL` 并应用 `level`。
- 自动亮度可用性判断：
  1. 设备存在环境光传感器（`Sensor.TYPE_LIGHT`）；
  2. 系统存在亮度模式设置项并允许写入；
  3. 两者满足时 `autoSupported: true`；否则 `autoSupported: false`，调用 `mode: "auto"` 返回 `PAD-DSP-006`（不可用），不得伪造自动亮度。
- 自动亮度仅由系统/用户策略控制时，模块不得持续抢占覆盖；如用户手动设置 `level` 与系统自动模式冲突，以最后一次经授权的显式调用为准并广播事件。

### 3.2 事件

- `core.display.brightness.changed`：`{ scope, level, mode, source: "module"|"system"|"user" }`
- `core.display.brightness.mode.changed`：`{ scope, mode, autoSupported, hasLightSensor }`

### 3.3 设备能力说明（XP22A 实测基线）

- 硬件传感器列表：重力传感器（系统上报为 `accelerometer`）、距离传感器（`proximity`）、光传感器（`light`）。
- 系统亮度设置存在（`screen_brightness`、`screen_brightness_mode` 可读），因此：
  - `scope: "window"` 的亮度控制具备基础条件；
  - `scope: "system"` 的自动亮度在用户授予 `WRITE_SETTINGS` 且环境光传感器可用时支持；否则返回 `PAD-DSP-006` / `PAD-DSP-007`。
- 其他设备/未来 Android 版本按同样规则先探测再声明可用性。

---

## 4. 传感器服务（SensorService）

### 4.1 权限与原则

- 统一权限：`core.sensors.device`（sensitive，首次使用时框架弹窗确认）；位置、蓝牙、USB 分别使用 `core.sensors.location`、`core.sensors.bluetooth`、`core.sensors.usb`，不得混用。
- 仅活动模块可订阅传感器；后台订阅需要 `core.system.foreground` + 前台服务，并由用户确认。
- 传感器数据可能推断用户行为，属于敏感数据：不写入日志、不默认通过局域网暴露、不持久化原始高频数据。
- 未声明/不存在的传感器返回 `PAD-SEN-001`，不得返回模拟数据；调用方必须处理不可用情况。

### 4.2 能力接口

| 能力 ID | 权限 | 参数 | 返回/说明 |
|---|---|---|---|
| `sensors.availability` | `core.sensors.device` | `{ types?: string[] }` | `{ sensors: [{ type, present, maxRateHz?, minDelayUs?, wakeUp? }] }`；不暴露硬件序列号/厂商敏感信息 |
| `sensors.subscribe` | `core.sensors.device` | `{ types: string[], rateHz?: number, maxLatencyMs?: number }` | `{ subscriptionId, sensors: [{ type, rateHz }], eventTopic: "core.sensors.data" }` |
| `sensors.unsubscribe` | `core.sensors.device` | `{ subscriptionId }` | `{ ok: true }` |
| `sensors.read` | `core.sensors.device` | `{ type: string, timeoutMs?: 100..5000 }` | 单次采样 `{ type, timestampNs, accuracy, values }`；无数据超时返回 `PAD-SEN-002` 或 `PAD-CAP-004`（按场景） |

### 4.3 标准传感器类型映射

| 标准类型 ID | Android 常量 | 单位 | values 顺序/含义 |
|---|---|---|---|
| `accelerometer` | `TYPE_ACCELEROMETER` (1) | m/s² | `[x, y, z]`，包含重力 |
| `gyroscope` | `TYPE_GYROSCOPE` (4) | rad/s | `[x, y, z]` |
| `magnetometer` | `TYPE_MAGNETIC_FIELD` (2) | µT | `[x, y, z]` |
| `light` | `TYPE_LIGHT` (5) | lux | `[lux]` |
| `proximity` | `TYPE_PROXIMITY` (8) | cm（部分设备为 near/far） | `[distance]` |
| `gravity` | `TYPE_GRAVITY` (9) | m/s² | `[x, y, z]` |
| `linear_acceleration` | `TYPE_LINEAR_ACCELERATION` (10) | m/s² | `[x, y, z]` |
| `rotation_vector` | `TYPE_ROTATION_VECTOR` (11) | 单位四元数 | `[x, y, z, w]`（由 Android 旋转向量归一化得到；无 w 时补算） |
| `step_counter` | `TYPE_STEP_COUNTER` (19) | 步 | `[count]` |
| `step_detector` | `TYPE_STEP_DETECTOR` (18) | — | `[1]` 事件 |
| `pressure` | `TYPE_PRESSURE` (6) | hPa | `[hPa]` |
| `ambient_temperature` | `TYPE_AMBIENT_TEMPERATURE` (13) | °C | `[°C]` |
| `relative_humidity` | `TYPE_RELATIVE_HUMIDITY` (12) | % | `[%]` |
| `orientation` | 由 `rotation_vector` 派生 | 度 | `[azimuth, pitch, roll]` |

- **坐标系**：采用 Android 设备自然方向坐标系（x 向右、y 向上、z 垂直屏幕向外）；屏幕旋转时是否旋转坐标由 `coordinateSpace` 参数决定，默认保持设备自然坐标并在返回中标记 `coordinateSpace: "device"`。
- **时间戳**：`timestampNs` 为 Android 传感器单调时钟（`SystemClock.elapsedRealtimeNanos` 基准），不是 wall clock。
- **精度**：`accuracy` 映射 Android `SENSOR_STATUS_*`：`0=unreliable`、`1=low`、`2=medium`、`3=high`。
- 未知类型或设备不支持该类型返回 `PAD-SEN-002` / `PAD-SEN-001`；请求频率超过设备上限时按设备上限降频并在返回中给出实际 `rateHz`，不得报错丢弃。

### 4.4 采样率、节流与资源预算

- 默认采样率：网页模块默认 `15Hz`；可请求到 `50Hz`；更高频率仅允许插件/原生会话，并需在诊断页可见。
- 请求间隔映射到 `SensorManager.registerListener` 的 `samplingPeriodUs`；Android 7 无传感器批处理（batching），Core 负责按 `rateHz` 节流/合并后投递。
- 限制：单模块同时最多 4 个订阅、全框架最多 8 个活动订阅；超限返回 `PAD-SEN-003`。
- 高频数据（>25Hz 或单帧较大）通过流通道投递；普通事件 `core.sensors.data` 仅用于低频/合并数据，避免阻塞 Bridge。
- 模块停止/关闭/切后台时框架自动取消其所有订阅；传感器对象释放后不得继续回调。

### 4.5 事件

`core.sensors.data`：

```json
{
  "v": 1,
  "topic": "core.sensors.data",
  "source": "core.sensors",
  "target": "local.module.id",
  "ts": 1760000000000,
  "payload": {
    "subscriptionId": "sub-7",
    "type": "accelerometer",
    "timestampNs": 123456789000000,
    "accuracy": 3,
    "values": [0.12, 9.78, 0.34]
  }
}
```

`core.sensors.availability.changed`：设备传感器插拔/可用性变化（例如 USB 传感器）。

### 4.6 设备能力说明（XP22A 实测基线）

- 系统当前暴露的硬件传感器：`accelerometer`（重力）、`proximity`、`light`。
- 系统**未暴露** `gyroscope`、`magnetometer` 等传感器：`sensors.availability` 必须返回 `present: false`；订阅 `gyroscope` 返回 `PAD-SEN-001`，不得用加速度积分伪造陀螺仪数据。
- 若后续系统/固件暴露更多传感器，框架按同一映射自动可用，无需修改模块接口。

---

## 5. 权限、会话与审计对照表

| 能力/资源 | 框架权限 | Android 权限/系统授权 | 风险 | 默认 |
|---|---|---|---|---|
| 麦克风 | `core.media.microphone` | `RECORD_AUDIO`（运行时） | dangerous | 拒绝，首次弹窗 |
| 语音唤醒 | `core.voice.wakeword` | `RECORD_AUDIO`（运行时） | dangerous | 拒绝，首次弹窗 |
| 摄像头 | `core.media.camera` | `CAMERA`（运行时） | dangerous | 拒绝，首次弹窗 |
| 音频播放 | `core.media.playback` | 无（音频焦点） | sensitive | 首次确认 |
| 录制 | `core.media.record` | 对应采集权限 | dangerous | 拒绝，首次弹窗 |
| 窗口亮度 | `core.display.brightness` | 无 | sensitive | 首次确认 |
| 系统亮度/自动亮度 | `core.display.brightness` + `core.system.settings` | `WRITE_SETTINGS`（设置页授权） | dangerous | 拒绝，设置页引导 |
| 设备传感器 | `core.sensors.device` | 无（部分传感器系统权限） | sensitive | 首次确认 |
| 位置 | `core.sensors.location` | `ACCESS_FINE/COARSE_LOCATION` | dangerous | 拒绝，首次弹窗 |

- 权限授予记录 `moduleId`、`permission`、`grantedAt`、`scope`、`expiresAt`（可选）到框架私有权限存储，并写审计日志。
- 敏感会话（摄像头/麦克风/系统亮度）在诊断页显示活动持有者与开始时间，用户可强制结束。
- 局域网对端调用这些能力时，默认禁止；若未来开放，必须在 Peer 授权中逐项授予并叠加本机权限。

---

## 6. 错误码

| 错误码 | 说明 | retryable |
|---|---|---|
| `PAD-MED-001` | 媒体权限未授予（框架或 Android 运行时权限） | false（授权后重试） |
| `PAD-MED-002` | 媒体资源忙（被其他会话占用） | true |
| `PAD-MED-003` | 编解码格式/参数不支持 | false |
| `PAD-MED-004` | 摄像头不可用/不存在 | false |
| `PAD-MED-005` | 麦克风不可用/不存在 | false |
| `PAD-MED-006` | 需要前台/活动模块会话才能使用 | false |
| `PAD-MED-007` | 媒体硬件或系统错误 | true |
| `PAD-DSP-003` | 亮度参数非法/不受支持 | false |
| `PAD-DSP-005` | 亮度控制不可用 | false |
| `PAD-DSP-006` | 设备不支持自动亮度或缺少环境光传感器 | false |
| `PAD-DSP-007` | 缺少系统设置写入授权（`WRITE_SETTINGS`） | true |
| `PAD-SEN-001` | 传感器不存在/不可用 | false |
| `PAD-SEN-002` | 传感器类型/采样率/参数不受支持 | false |
| `PAD-SEN-003` | 传感器订阅超限或后台订阅被拒绝 | false |

---

## 7. 模块调用示例

```js
// 摄像头：先声明权限 core.media.camera 与 requires media.camera.open
const cam = await PadDesk.capability.invoke("media.camera.open", {
  facing: "front", width: 640, height: 480, fps: 15, format: "yuv420"
});
const frame = await PadDesk.stream.read(cam.streamId);
await PadDesk.capability.invoke("media.camera.close", { sessionId: cam.sessionId });

// 麦克风：默认 16kHz 单声道 20ms 帧
const mic = await PadDesk.capability.invoke("media.microphone.start", {
  sampleRate: 16000, channels: 1, frameMs: 20
});
await PadDesk.capability.invoke("media.microphone.stop", { sessionId: mic.sessionId });

// 自动亮度：先探测，再按权限设置
const info = await PadDesk.capability.invoke("display.brightness.get", { scope: "system" });
if (info.autoSupported) {
  await PadDesk.capability.invoke("display.brightness.set", { scope: "system", mode: "auto" });
}

// 传感器：先查可用性，再订阅
const avail = await PadDesk.capability.invoke("sensors.availability", {
  types: ["accelerometer", "gyroscope", "light"]
});
if (avail.sensors.find(s => s.type === "gyroscope").present) {
  const sub = await PadDesk.capability.invoke("sensors.subscribe", {
    types: ["gyroscope"], rateHz: 15
  });
}
```

---

## 8. 验收标准（P4）

1. 未授权模块调用摄像头/麦克风/传感器/系统亮度全部被拒绝并返回标准错误码。
2. 麦克风/摄像头会话开始、占用冲突、模块关闭自动释放、权限被撤销均有可复现测试。
3. 亮度 `window` 与 `system` 作用域分离；自动亮度在设备不支持/无环境光传感器/无 `WRITE_SETTINGS` 时返回明确错误，不静默失败。
4. 传感器类型、单位、坐标系、时间戳与精度符合第 4.3 节；不存在的传感器返回 `PAD-SEN-001`。
5. 诊断页显示活动媒体会话、传感器订阅、权限状态；日志不记录原始传感器数据与音视频内容。
