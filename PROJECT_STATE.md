# 项目状态

> 本文件是项目进度的唯一真源，随主仓库提交到 GitHub。任何会话开工先读本文件，收工前更新本文件。

## 当前主线

- 主仓库：`PadDesk-showcase`
- 当前版本：`0.15.0`
- 需求提示词：`REQUIREMENTS.md`（版本 `v1.1`）
- 规范版本：`v1.11`
- 本地导航页：`http://192.168.1.148:8770/`（本机 `http://127.0.0.1:8770/`，脚本 `tools/portal/server.py`，已配置开机自启动）
- 最后更新：`2026-12-24`

## 仓库清单

| 仓库 | 路径 | 类型 | 版本 | 最后同步提交 |
|---|---|---|---|---|
| PadDesk-showcase | /home/cfl/pad/PadDesk-showcase | 主线 | 0.15.0 | — |
| ds-mihome | /home/cfl/pad/ds-mihome | 模块 | 0.1.3 | a48585b |
| ds-xiaoai | /home/cfl/pad/ds-xiaoai | 模块 | 0.5.1 | d5a70e6 |

## 当前阶段

- 已完成：P0 规范、P1 核心加固、P2 插件基础、P3 局域网运行时与无线模块部署、P4 部分运行时（传感器/亮度/媒体/录屏/显示设置）、0.15.0 模块能力自描述与手动联动确认
- 进行中：项目状态/需求/文档一致性管理
- 下一步：自动化测试、补全 P2/P4 规划能力、2GB 内存资源控制优化、配置备份与恢复

## 待处理

- 无（旧 `PadDesk` 仓库已归档到 `/home/cfl/pad/archive/`，不再作为主线）
- 后续可考虑为模块仓库也建立 GitHub 远程与统一进度记录（AI 补全建议 S-001，待确认）

## 变更记录（最新在上）

### 2026-12-24

- 修改内容：新增本地项目导航页（`tools/portal/`，端口 8770，开机自启动）；需求提示词升至 v1.1（新增 R-020）
- 涉及仓库：PadDesk-showcase
- 验证结果：`http://127.0.0.1:8770/`、`/file/...` 返回 200，路径穿越被拒绝；`python3 tools/project_sync.py` 通过

### 2026-12-24

- 修改内容：初始化 `REQUIREMENTS.md`、`PROJECT_STATE.md`、`AGENTS.md` 与 `tools/project_sync.py`；修复展示页/规范/README/`app/build.gradle` 中的过时版本；补提交 `ds-mihome` 0.1.3；两个模块仓库添加 `AGENTS.md` 协作约定
- 涉及仓库：PadDesk-showcase、ds-mihome、ds-xiaoai
- 验证结果：`python3 tools/project_sync.py` 通过（0 错误）；`ds-mihome`、`ds-xiaoai` 已推送 GitHub
