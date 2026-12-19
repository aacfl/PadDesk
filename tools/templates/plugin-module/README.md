# {{NAME}}

由 PadDesk 模板创建的原生插件（`{{ID}}`，包名 `{{PACKAGE}}`）。

## 本机构建（不在平板上构建）

```bash
sh build.sh
```

产物：`build/plugin-debug.apk`。脚本只使用本机 JDK 17 / Android SDK 的 `aidl`、`aapt2`、`javac`、`d8`、`zipalign`、`apksigner`，不运行 Gradle，并以 `nice -n 10` 与有限内存运行。

## 约定

- `manifest.json` 符合 `spec/manifest.schema.json`；`type: "plugin"`，`package` 与 `AndroidManifest.xml` 一致。
- APK 内会打包 `assets/paddesk/manifest.json`。
- 插件服务使用签名级权限 `com.paddesk.app.permission.BIND_PLUGIN` 保护。
- 当前 P2 运行时尚未实现前，插件可独立安装，但框架不会启用其能力。
- 完整规范见 `docs/PLUGIN_SDK.md`。
