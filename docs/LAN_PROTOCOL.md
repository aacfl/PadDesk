# PadDesk 局域网协议与配对规范（LAN Protocol v1）

- 文档版本：1.1
- 关联文档：`docs/FRAMEWORK_SPEC.md`、`docs/DEVICE_SERVICES.md`、`spec/permissions.json`、`spec/error-codes.json`
- 状态：正式规范基线，对应实施路线 P3（NetworkService / PeerManager / Bridge 模块）；1.1 新增 0.9.0 无线模块部署约定
- 适用设备：希沃 XP22A（Android 7.1.2，非 root，仅局域网）及后续 PC/手机/平板对端

---

## 1. 范围与角色

本协议用于 PadDesk 与局域网内其他设备之间的一切受控交互，包括：

- 副屏/投屏（`display.*`）
- 控制栏、鼠标/键盘/手势（`input.*`）
- 文件传输与状态同步
- 远端设备能力调用与事件订阅

角色：

| 角色 | 说明 |
|---|---|
| `host` | 运行 PadDesk 的平板/框架，持有本地能力与用户授权 |
| `peer` | PC、手机、其他平板或服务端，可提供或消费能力 |
| `bridge` | 框架内的适配模块，把某个 Peer/设备协议映射为标准能力 |

一个设备可以同时具备多个 `role` 与多项 `capabilities`，但**角色声明不等于授权**：任何远端能力调用都必须经过本机权限模型和用户确认。

---

## 2. 传输与发现

### 2.1 传输约束

- 仅允许局域网/本机链路，默认不监听公网地址，不启用 UPnP/NAT 穿透。
- 控制通道：TCP，优先 TLS 1.2+；默认端口动态分配，发现记录中通告实际端口。
- 发现：mDNS/NSD 首选，UDP 广播兜底；固定发现端口 `45892/UDP`，控制端口由设备动态选择并在 TXT/发现包中通告。
- 流通道：独立 TCP 连接（或同一 TLS 连接上的独立流多路复用），不得与控制消息共用同一条阻塞队列。
- 所有监听仅在用户开启“局域网设备”或对应 Bridge 模块后启动；关闭后立即停止监听并断开活动会话。

### 2.2 mDNS/NSD 记录

服务类型：`_paddesk._tcp.local.`

TXT 字段（最小披露原则，禁止放用户隐私、token、完整设备名以外的信息）：

```text
proto=1
deviceId=<uuid>
name=<displayName>
roles=host,display,input
caps=display.capture@1.0.0,input.inject@1.0.0
pairing=0|1
port=<controlPort>
```

- `pairing=1` 表示当前处于配对窗口，未配对设备才能看到“可配对”状态。
- 未配对设备只能获得发现摘要，不能读取能力详情、不能调用任何 RPC。
- UDP 广播兜底包与 TXT 使用同一 JSON 结构，限制在 1200 字节以内，禁止分片。

### 2.3 手动连接与二维码

- 支持手动输入 `host:port` 或扫描二维码发起连接；二维码内容包含 `proto`、`hostDeviceId`、地址列表、一次性配对会话 ID、过期时间与主机公钥指纹。
- 二维码/手动地址不绕过配对流程；仍必须完成第 4 节认证与用户确认。

---

## 3. 设备身份与密钥

### 3.1 设备身份

- `deviceId`：首次启动生成的随机 UUID（v4），保存在应用私有目录；卸载重装视为新设备。
- 显示名：用户可修改，仅用于展示，不作为身份依据。
- 身份与信任绑定的是**公钥指纹**，不是显示名或 IP。

### 3.2 密钥算法（Android 7 兼容基线）

| 用途 | 算法 |
|---|---|
| 设备长期身份签名 | ECDSA P-256 + SHA-256（Android Keystore 可用时优先） |
| 会话密钥协商 | ECDHE P-256（TLS 1.2 套件） |
| 传输加密 | TLS 1.2，`ECDHE_ECDSA_WITH_AES_128_GCM_SHA256` 或 `ECDHE_RSA_WITH_AES_128_GCM_SHA256` |
| 配对证明/会话认证 | HMAC-SHA-256 |
| 长期配对密钥 | 256-bit 随机数，应用私有存储或 Keystore 包装 |
| 指纹展示 | 公钥 DER 的 SHA-256，显示为 8 组十六进制（每组 4 位） |

- 私钥不得导出到共享存储、日志、诊断包或备份。
- 未配对设备的公钥仅在配对流程中使用；配对失败后丢弃临时会话材料。

---

## 4. 配对流程（Pairing）

### 4.1 原则

- **发现不等于信任**：未配对设备一律为 `untrusted`，只能看到可配对状态。
- **用户确认**：配对必须由本机用户在框架内显式确认，禁止自动接受、禁止默认信任局域网设备。
- **一次性**：每次配对窗口默认 120 秒，绑定随机 `pairId` 与 `nonce`，过期即失效。
- **限流**：同一 `deviceId`/来源 5 次失败后锁定 5 分钟；全局失败次数写入审计日志。
- **可撤销**：每个 Peer 的信任和权限可单独撤销，撤销后立即断开该 Peer 的活动会话。
- **审计**：配对请求、确认、拒绝、撤销、认证失败全部写入核心审计日志（不含 token 明文）。

### 4.2 配对方式

| 方式 | 流程 | 安全要求 |
|---|---|---|
| PIN 码 | 本机显示 6 位随机码，对端输入或计算证明 | 配对窗口内有效；5 次失败锁定；默认推荐 |
| 二维码 | 本机生成二维码，对端扫码得到配对会话与主机指纹 | 二维码 120 秒过期；必须校验主机公钥指纹 |
| 兼容模式（无 TLS） | 仅用户显式开启，限本地局域网，仍需 PIN 证明 | 界面持续提示风险；默认关闭，不推荐 |

配对阶段优先建立 TLS 1.2 连接；若处于兼容模式，至少保证 PIN 证明不包含明文码，并由用户确认设备指纹。

### 4.3 状态机

```text
idle → discovered → pairing.requested → pairing.challenge_sent
     → pairing.proof_received → pairing.user_confirm → paired
                              ↘ rejected / expired / failed
paired → revoked / expired(可选)
```

状态变化事件：`core.net.pair.requested`、`core.net.pair.confirmed`、`core.net.pair.rejected`、`core.net.pair.expired`、`core.net.peer.revoked`。

### 4.4 PIN 配对消息序列

1. 对端 → 主机：`pair.request`

```json
{
  "v": 1,
  "type": "pair.request",
  "protoVersion": 1,
  "pairId": "pair-7f3a",
  "deviceId": "pc-9c1e",
  "name": "MyPC",
  "role": ["peer", "display", "input"],
  "capabilities": [
    { "id": "display.present", "version": "1.0.0" },
    { "id": "input.inject", "version": "1.0.0" }
  ],
  "publicKey": "<base64 DER ECDSA P-256>",
  "nonce": "<base64 32B>",
  "method": "pin"
}
```

2. 主机校验协议版本、字段长度和来源，进入配对窗口，生成本机 6 位 PIN、`nonceH`，并在框架界面显示“设备 MyPC（指纹 XXXX-XXXX）请求配对，PIN：123456”。主机 → 对端：`pair.challenge`

```json
{
  "v": 1,
  "type": "pair.challenge",
  "pairId": "pair-7f3a",
  "protoVersion": 1,
  "hostDeviceId": "pad-001",
  "hostName": "DeskPad",
  "hostPublicKey": "<base64 DER>",
  "nonce": "<base64 32B>",
  "method": "pin",
  "expiresInMs": 120000
}
```

3. 对端 → 主机：`pair.prove`

```json
{
  "v": 1,
  "type": "pair.prove",
  "pairId": "pair-7f3a",
  "deviceId": "pc-9c1e",
  "proof": "<base64 HMAC-SHA256>"
}
```

`proof = HMAC-SHA256(key = UTF8(pin), msg = deviceId_peer || deviceId_host || nonce_peer || nonce_host || publicKey_peer || publicKey_host)`（各字段按协议顺序拼接，长度前缀编码，避免歧义）。

> **规范化编码（0.5.0 实现约定）**：每个字段编码为 `uint32 大端长度(4B) || 原始字节` 后依次拼接。`deviceId` 用 UTF-8 字节；`nonce` 用 Base64 解码后的 32 字节原始值；`publicKey` 用 Base64 解码后的 DER 字节。`hello.auth` 的 `protoVersion` 同样作为一个字段（4 字节大端整数）参与长度前缀拼接。PIN 只在本机显示，不通过网络发送。

4. 主机校验 `proof` 与配对窗口；界面请求用户确认（显示双方名称与公钥指纹）。用户确认后，主机生成 256-bit 长期 token `T`，通过 TLS（或兼容模式下加密通道）返回 `pair.response`：

```json
{
  "v": 1,
  "type": "pair.response",
  "pairId": "pair-7f3a",
  "ok": true,
  "hostDeviceId": "pad-001",
  "token": "<base64 32B>",
  "scope": {
    "capabilities": ["display.present", "input.inject"],
    "expiresAt": null
  },
  "session": { "controlPort": 45893, "tls": true }
}
```

5. 双方保存信任记录并进入 `paired`；主机广播事件 `core.net.peer.paired`。若用户拒绝或校验失败，返回 `pair.response { ok:false, error }`，状态回到 `idle`/`rejected`。

> 说明：`token` 明文只在配对响应中出现一次；之后只存储在本机私有存储（或 Keystore 包装），日志与诊断包中只能出现 token 的哈希前缀。

### 4.5 信任存储（Trust Store）

路径：应用私有目录 `files/framework/trust/peers.json`（原子写，权限仅框架进程可读）。

```json
{
  "version": 1,
  "peers": [
    {
      "peerId": "pc-9c1e",
      "name": "MyPC",
      "fingerprint": "A1B2-C3D4-E5F6-0718-192A-2B3C-4D5E-6F70",
      "roles": ["peer", "display", "input"],
      "capabilities": ["display.present", "input.inject"],
      "permissions": {
        "display.present": { "granted": true, "scope": "session" },
        "input.inject": { "granted": true, "scope": "session" }
      },
      "secretRef": "peer:pc-9c1e",
      "pairedAt": 1760000000000,
      "lastSeenAt": 1760000100000,
      "revokedAt": null
    }
  ]
}
```

- `secretRef` 指向私有密钥/token 存储条目，信任文件本身不保存 token 明文。
- `permissions` 记录该 Peer 被允许调用的能力；默认仅保存用户确认的范围，危险能力（录屏、输入注入、摄像头/麦克风）建议 `scope: "session"`，每次会话重新确认。
- 撤销：删除或标记 `revokedAt`，删除 secret，断开活动会话，广播 `core.net.peer.revoked`。
- 同一 `peerId` 重新配对时替换旧记录并轮换 token。

---

## 5. 会话握手与认证

### 5.1 连接建立

1. Peer 通过发现记录或手动地址连接控制端口。
2. 优先 TLS 1.2 握手并校验证书/公钥指纹是否与信任记录一致；首次配对阶段允许自签证书，但必须通过配对流程绑定指纹。
3. 双方发送 `hello` / `welcome`，交换协议版本、能力摘要与随机数。

`hello` 示例：

```json
{
  "v": 1,
  "type": "hello",
  "protoVersion": 1,
  "deviceId": "pc-9c1e",
  "sessionNonce": "<base64 32B>",
  "role": ["peer", "display", "input"],
  "capabilities": [
    { "id": "display.present", "version": "1.0.0" },
    { "id": "input.inject", "version": "1.0.0" }
  ],
  "auth": "<base64 HMAC-SHA256>"
}
```

- `auth = HMAC-SHA256(key = token, msg = deviceId_peer || deviceId_host || sessionNonce_peer || sessionNonce_host || protoVersion)`；首次 `hello` 时 `sessionNonce_host` 可来自上一轮 `welcome` 挑战，或由 TLS 通道绑定后按实现顺序定义，双方必须使用同一规范化编码。
- 主机校验 token、设备指纹、协议版本与能力白名单后返回 `welcome`，分配 `sessionId` 与能力交集。
- 协议版本不兼容返回 `PAD-NET-004`；认证失败返回 `PAD-NET-003`，同一来源失败 3 次断开并退避 30 秒。

**0.5.0 实现约定：两轮挑战握手**

1. 对端 → 主机：`hello`，`auth` 为空字符串，携带 `sessionNonce = nonce_peer`。
2. 主机校验协议版本、已配对且未撤销的 `deviceId`、TLS 证书公钥指纹与信任记录一致后，生成 32 字节 `nonce_host`，返回 `welcome`：`{ ok:true, challenge:true, hostDeviceId, hostName, sessionNonce: b64(nonce_host), protoVersion:1, capabilities, heartbeatMs }`。
3. 对端 → 主机：再次发送 `hello`，携带同一 `sessionNonce` 与 `auth = HMAC-SHA256(token, canonical(peerId, hostId, nonce_peer, nonce_host, protoVersion))`。
4. 主机校验通过后返回最终 `welcome`：`{ ok:true, sessionId, hostDeviceId, protoVersion:1, capabilities:[...], heartbeatMs }`，双方进入会话状态。

TLS 证书由设备长期 ECDSA P-256 身份密钥自签；指纹为公钥 DER 的 SHA-256 前 16 字节（8 组 4 位十六进制）。指纹变化视为新设备，必须重新配对（`PAD-NET-003`）；已撤销对端返回 `PAD-NET-009`。0.5.0 中双方在 TLS 握手中出示设备证书：主机以 `wantClientAuth` 请求客户端证书并在协议层固定校验公钥指纹（对端未出示证书时仍由 HMAC token 认证），PadDesk 作为客户端连接对端时同样出示本机证书并校验对端证书指纹。

### 5.2 会话参数

- `sessionId`：主机生成随机 ID，会话内所有消息携带。
- 序号/幂等：RPC 请求带唯一 `id`，重复 `id` 在 30 秒窗口内返回缓存结果；事件不保证幂等。
- 心跳：`ping`/`pong` 间隔 5 秒，15 秒无响应判定断线（`PAD-NET-002`）；重连指数退避 1s/2s/5s/15s/30s，最大 30s。
- 时钟：允许 ±5 分钟偏差；超时与过期以本机单调时钟为准。
- 单会话控制消息上限 64KB，超限拒绝并记录错误；大负载走流通道。

---

## 6. 消息信封与 RPC

统一信封：

```json
{
  "v": 1,
  "type": "rpc.request",
  "id": "msg-42",
  "sessionId": "sess-9",
  "method": "display.present.create",
  "payload": {},
  "ts": 1760000000000
}
```

消息类型：

| type | 方向 | 说明 |
|---|---|---|
| `hello` / `welcome` | 双向 | 会话握手与能力协商 |
| `pair.request` / `pair.challenge` / `pair.prove` / `pair.response` | 双向 | 配对流程 |
| `rpc.request` / `rpc.response` / `rpc.error` | 双向 | 受控能力调用 |
| `event` | 双向 | 事件通知（订阅后推送） |
| `stream.open` / `stream.accept` / `stream.reject` / `stream.data` / `stream.close` | 双向 | 二进制流控制 |
| `ping` / `pong` | 双向 | 心跳 |
| `bye` | 双向 | 主动断开 |

规则：

- 远端 RPC 只能调用本机明确暴露且用户/Peer 授权的能力；不得直接调用框架内部 API 或文件系统。
- 每个 RPC 必须有 `timeoutMs`（默认 10 秒，长任务返回 `taskId` 并通过事件上报进度）。
- 错误统一使用 `{ code, message, retryable, details? }`，映射到 `spec/error-codes.json` 的 `PAD-NET-*` / `PAD-CAP-*` / `PAD-PRM-*`。
- 事件订阅必须声明主题并校验权限；高频事件（传感器/输入/显示帧）必须走流通道或限流合并。

### 6.1 模块无线部署（0.9.0）

用于电脑端（含 AI Agent）无线安装、更新、移除和检查网页模块。对端在配对请求的 `capabilities` 中声明所需能力，平板用户在配对弹窗中确认后生效：

| 能力 ID | 允许的 RPC | 说明 |
|---|---|---|
| `module.inspect` | `module.list`、`module.logs` | 只读：模块列表/兼容状态与框架最近日志 |
| `module.deploy` | `module.deploy.begin`、`module.deploy.commit`、`module.deploy.abort`、`module.remove`、流 `module.package` | 写入：部署、更新、移除模块 |

**流程**：

1. `module.deploy.begin`：`payload = { id?, version?, filename?, size, sha256 }`，其中 `size` 为正整数且不超过 16MB，`sha256` 为 64 位小写十六进制（整个 `.pdpkg` 的 SHA-256）。主机创建临时上传并返回 `{ uploadId, maxBytes, expiresInMs }`；上传默认 10 分钟过期。
2. 对端以 `stream.open { kind:"module.package", params:{ uploadId } }` 打开流，按 §7 的 24 字节帧格式发送 `.pdpkg` 原始字节；发送完成后关闭流连接。主机边收边写临时文件，流结束时校验大小与 SHA-256，并等待 `module.deploy.commit` 触发安装。
3. `module.deploy.commit { uploadId }`：主机校验包结构、`checksums.sha256`、`manifest.json`、权限、框架版本与入口文件，解压到 `/sdcard/PadDesk/staging/` 后原子替换 `/sdcard/PadDesk/modules/<id>/`（保留旧版本备份，失败恢复），返回 `{ id, name, version, type, dir, action, files, bytes, sha256, frameworkVersion }`。
4. `module.deploy.abort { uploadId }`：放弃上传并清理临时文件。
5. `module.remove { id }`：移除已安装模块目录并返回 `{ id, removed:true }`。
6. `module.list`：返回 `{ frameworkVersion, apiLevel, manifestSchemaVersion, modules:[...] }`，其中 `modules` 与 Shell 首页模块列表结构一致。
7. `module.logs { limit? }`：返回 `{ lines:[...] }`（默认 100 行，范围 1–200），用于无线检查框架日志。

**包与安全约束**：

- 0.9.0 仅支持 `type=web` 的 `.pdpkg`；`app`/`plugin`/`bridge` 等需要 Android 安装的模块返回 `PAD-MOD-009`，仍走系统安装器。
- `.pdpkg` 根目录必须包含 `manifest.json` 与 `checksums.sha256`；`checksums.sha256` 必须覆盖除自身与可选 `signature.p7s` 外的全部文件；禁止绝对路径、`..`、反斜杠、重复条目、符号链接逃逸、未列出的文件与超过 64MB 的解压总量。
- 清单校验与 `tools/paddesk-tool validate` 保持一致：`schemaVersion=1`、ID/版本/权限合法、`minFramework/maxFramework` 与当前框架兼容、`ui`/`ui.widget` 合法、入口文件存在。
- 默认拒绝版本降级（`PAD-PKG-005`）；同版本覆盖与升级保留原目录名。
- 所有部署/移除操作写入审计日志；失败返回标准错误码：`PAD-PRM-001`（未授予能力）、`PAD-CAP-001`（未知方法）、`PAD-PKG-001/002/004/005`、`PAD-MOD-001/002/003/004/009`、`PAD-PRM-004`。

**电脑端工具**：

```sh
# 发现平板
python3 tools/paddesk-tool discover
# 首次配对（平板端打开局域网页并允许配对窗口；按屏幕提示输入/确认 PIN）
python3 tools/paddesk-tool pair 192.168.1.126 39830 --pin 123456
# 无线部署模块目录（自动校验 + 打包）或 .pdpkg
python3 tools/paddesk-tool deploy ~/pad-work/mi-home
python3 tools/paddesk-tool deploy tools/out/mi-home-0.1.3.pdpkg
# 检查模块状态与框架日志
python3 tools/paddesk-tool modules --json
python3 tools/paddesk-tool logs --lines 80
# 移除模块
python3 tools/paddesk-tool remove mi-home
```

> 首次配对后 token 保存在本机 `~/.paddesk_lan_peer.json`；后续命令可省略 `--host/--port`（只有一个已配对设备时自动使用保存的地址）。需要 Python `cryptography`（与 `lan-test-peer.py` 相同）。

---

## 7. 流通道（Stream）

用于视频帧、音频、文件分块、批量输入事件等二进制数据。

- 每个流独立 `streamId`，由 `stream.open` 协商 `kind`、`codec`、`width/height/fps/bitrate`（视频）、`sampleRate/channels/format`（音频）或 `name/size/sha256`（文件）。
- 帧头固定 24 字节（大端）：`magic(2B) | version(1B) | flags(1B) | streamId(4B) | seq(4B) | tsMs(8B) | payloadLen(4B)`，随后为 payload。
- 实时媒体流允许丢帧（`flags` 标记关键帧/可丢弃）；文件传输必须分片确认与重传，完成后校验 SHA-256。
- 背压：接收端窗口不足时发送 `stream.pause`/`stream.resume` 或通过 `rpc` 反馈；持续拥塞返回 `PAD-NET-005`，实时流优先降码率/丢帧，不阻塞控制通道。
- 流关闭必须双方确认并释放缓冲；会话断开时自动关闭所有流。

**0.5.0 实现约定：独立流连接与背压**

- 对端通过控制连接发送 `stream.open { id, kind, params }`；主机校验该 Peer 的信任权限（`display.capture` / `display.present` / `bridge.stream` 至少一项）与单 Peer 流数量上限（4）后返回 `stream.accept { id, streamId, token, controlPort, tls, headerBytes:24, maxFrameBytes:65536 }`。
- 对端新建一条到同一控制端口的 TCP/TLS 连接，先发送一行 JSON `stream.attach { streamId, token }`；主机校验一次性 token（30 秒有效）并返回 `stream.accept { ok:true, streamId }`，随后该连接只传输 24 字节帧头 + payload。
- 主机为每个流维护有界接收队列（8 帧）。队列满时向控制连接发送 `stream.pause { streamId, reason:"backpressure" }` 并丢弃后续实时帧；消费端读取到队列低于一半时发送 `stream.resume`。持续拥塞（暂停后仍收到超过 8 帧）标记 `congested` 并记录 `PAD-NET-005`，不阻塞控制通道。
- 控制消息（`stream.pause`/`stream.resume`/`stream.close`）与控制通道复用；大负载仅走独立流连接。

---

## 8. 权限映射与安全策略

### 8.1 本机权限映射

| 远端能力示例 | 本机权限（`spec/permissions.json`） | 默认策略 |
|---|---|---|
| `display.capture.*` | `core.display.capture` | 每次会话用户确认 + 系统录屏授权 |
| `display.present.*` | `core.display.present` | 已配对 Peer 可会话级授权 |
| `input.inject.*` | `core.input.inject.pointer/key/gesture` + `core.input.accessibility` | 危险，默认关闭，会话级确认并显示指示 |
| 文件/状态同步 | `core.storage.shared.*` / `core.bridge.*` | 按目录/主题白名单 |
| 摄像头/麦克风 | `core.media.camera` / `core.media.microphone` | 默认禁止远端调用；如未来开放必须每次会话确认 |
| 传感器/亮度 | `core.sensors.device` / `core.display.brightness` | 默认仅本机模块可用；远端共享需显式授权 |

- 远端请求的权限是**本机权限的子集**：Peer 的 `scope` 只能在用户授予的本机权限内生效。
- 未配对、已撤销、超出 scope、协议版本不兼容一律拒绝并返回标准错误码。
- 所有危险能力调用产生审计记录（Peer、能力、结果、时间），诊断页可查看。

### 8.2 传输与滥用防护

- 默认强制 TLS；兼容模式（明文）仅用户显式开启，且仍要求 token 认证，不提供任何默认明文监听。
- 发现广播不包含设备公钥之外的敏感信息；配对窗口外不响应 `pair.request`。
- 限制单 Peer 并发连接数（默认 4）、RPC 速率（默认 20 次/秒）、流数量（默认 4）与最大消息/帧大小。
- 网络切换（Wi-Fi 断开/重连/休眠唤醒）触发重新发现与重连；断开期间拒绝缓存未授权请求。
- 证书/指纹变化视为新设备，必须重新配对；禁止静默信任新指纹。
- 诊断导出不包含 token、私钥、完整配对证明；只导出哈希前缀与审计摘要。

---

## 9. 错误码与事件

| 错误码 | 场景 | retryable |
|---|---|---|
| `PAD-NET-001` | 网络不可用 | true |
| `PAD-NET-002` | 对端未连接/已断开/心跳超时 | true |
| `PAD-NET-003` | 配对失败/认证令牌无效 | false |
| `PAD-NET-004` | 协议版本不兼容 | false |
| `PAD-NET-005` | 流通道拥塞/背压超限 | true |
| `PAD-NET-006` | 目标地址/端口不在白名单 | false |
| `PAD-NET-007` | 配对窗口已过期或已取消 | true（重新发起） |
| `PAD-NET-008` | 配对尝试次数过多，已暂时锁定 | false（等待锁定结束） |
| `PAD-NET-009` | 对端信任已被撤销 | false |

标准事件主题：

- `core.net.state.changed`（offline/discovering/ready/error）
- `core.net.peer.discovered` / `core.net.peer.paired` / `core.net.peer.connected` / `core.net.peer.disconnected` / `core.net.peer.revoked`
- `core.net.session.opened` / `core.net.session.closed` / `core.net.session.error`
- `core.net.pair.requested` / `core.net.pair.confirmed` / `core.net.pair.rejected` / `core.net.pair.expired`

---

## 10. 实施与验收（P3）

> **0.5.0 实现状态**：`NetworkService`（含发现/监听/配对/会话/重连/流通道）、`TrustStore`、`NetCrypto`、`NetProtocol` 已实现并接入 `LocalServer`、诊断页与“局域网”管理页；默认关闭局域网监听，开启后监听 `0.0.0.0` 动态控制端口与 `45892/UDP`。
>
> **模块能力（经 Bridge `capability.invoke`）**：`network.status` / `network.peers`（`core.net.lan`）、`network.discover`（`core.net.discovery`）、`network.pair.start` / `network.pair.prove`（`core.net.pair`）、`network.rpc`（`core.bridge.session` + `core.net.lan`）、`network.stream.open/send/read/close` / `network.streams`（`core.bridge.stream`）。
>
> **当前本机暴露给已配对 Peer 的远端 RPC**：`device.info`（设备基本信息与能力摘要）、`net.echo`（回显，用于连通性验证）；0.9.0 新增 `module.list`、`module.logs`（需 Peer 授予 `module.inspect`）与 `module.deploy.begin/commit/abort`、`module.remove`（需 Peer 授予 `module.deploy`）；其余方法返回 `PAD-CAP-001`。`display.brightness.get` 预留权限检查（需 Peer 具备 `display.brightness` 授权），业务能力将在对应 bridge 模块中注册后开放。
>
> **信任存储**：`files/framework/trust/peers.json`（不含 token 明文）、`secrets.json`（仅框架进程可读）、`identity.json`（设备 UUID、ECDSA P-256 私钥与自签证书）；`network.json` 保存开关、设备名与兼容模式。审计动作：`net.enable/disable/compat.*`、`net.pair.*`、`net.peer.paired/revoked`、`net.session.open/close/auth_fail`、`net.rpc`、`net.stream.open`。
>
> **验证工具**：本机 `tools/lan-test-peer.py` 可按协议模拟对端执行发现、配对、会话、RPC、流背压与撤销验证（配合 `adb forward`/`adb reverse` 或同一局域网）：
>
> ```sh
> python3 tools/lan-test-peer.py discover                         # UDP 45892 发现设备
> python3 tools/lan-test-peer.py pair <host> <port>               # 对端发起 PIN 配对（在 PadDesk 输入脚本提示/屏幕上的 PIN 并确认）
> python3 tools/lan-test-peer.py test <host> <port>               # 握手/RPC/幂等/流背压/版本与认证错误码自测
> python3 tools/lan-test-peer.py probe <host> <port>              # 撤销后应返回 PAD-NET-009；--proto 99 应返回 PAD-NET-004
> python3 tools/lan-test-peer.py mock-host --port 45893           # 模拟主机，配合 adb reverse tcp:45893 tcp:45893 测试 PadDesk 主动配对/连接
> ```

1. `NetworkService` 抽象回环/局域网/发现/TLS 与端口生命周期；关闭开关后无监听端口。
2. `PeerManager` 实现发现、配对状态机、信任存储、会话握手、心跳与退避重连。
3. 配对界面与权限弹窗展示设备名、指纹、能力与风险；拒绝/撤销可操作。
4. 自动化测试覆盖：配对成功/失败/过期/锁定/撤销、重放拒绝、版本不兼容、流背压、断网重连。
5. 验收：未配对设备无法调用任何 RPC；撤销后立即断开；诊断页可见 Peer 列表、权限与审计摘要；明文兼容模式默认关闭且界面有持续风险提示。
