# {{NAME}}

由 PadDesk 模板创建的网页模块（`{{ID}}`）。

- 部署：将本目录复制到平板 `/sdcard/PadDesk/modules/{{ID}}/`，回到 PadDesk 点“刷新”。
- 打包：本机执行 `tools/paddesk-tool pack <本目录>` 生成 `.pdpkg`。
- 权限：当前仅声明 `core.ui.window`；如需调用能力，在 `manifest.json` 的 `permissions`/`requires` 中声明并参考 `docs/DEVICE_SERVICES.md`。
