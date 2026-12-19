# PadDesk Plugin SDK（本机）

本目录只放**在电脑上开发和打包**插件所需的契约与模板，不部署到平板。

## 文件

- `aidl/com/paddesk/plugin/IPadDeskPlugin.aidl`：插件主 Binder 接口
- `aidl/com/paddesk/plugin/IPadDeskPluginCallback.aidl`：插件事件回调接口

## 契约要点

- 所有复杂参数使用 JSON 字符串（UTF-8），返回统一为 `{"ok":true,"result":...}` 或 `{"ok":false,"error":{...}}`。
- `openSession(capabilityId, paramsJson)` 创建摄像头/麦克风/传感器等会话，返回 `sessionId`/`streamId`。
- `closeSession(sessionId)` 必须释放硬件资源；`shutdown()` 释放全部资源。
- 插件 APK 必须内置 `assets/paddesk/manifest.json`（符合 `spec/manifest.schema.json`，`type: "plugin"`）。
- 插件服务使用签名级权限 `com.paddesk.app.permission.BIND_PLUGIN` 保护，仅框架可绑定。
- `interfaceVersion` 遵循 SemVer；MAJOR 变化需新接口名。

完整规范见 `docs/PLUGIN_SDK.md`。
