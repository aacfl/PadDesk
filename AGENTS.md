# 项目协作约定

本项目使用 `project-sync` 规范，进度唯一真源是根目录的 `PROJECT_STATE.md`，需求唯一真源是 `REQUIREMENTS.md`。

## 每次会话开工

1. 先读 `PROJECT_STATE.md` 和 `REQUIREMENTS.md`。
2. 运行 `python3 tools/project_sync.py`，查看版本、文档、仓库、远程凭证是否有问题。
3. 查看各仓库 `git status` 和 `git log -3`，确认是否有其他会话的改动。
4. 如果有不一致或未提交改动，先处理或向用户报告，再开始新任务。

## 收工前

1. 根据本次会话用户输入更新 `REQUIREMENTS.md`（只增不减、只按用户输入、AI 建议标 `[AI 补全]`、推翻旧条目要标「已推翻」并追加新版本）。
2. 更新 `PROJECT_STATE.md`：版本、仓库表里的最后同步提交、变更记录、下一步、待处理。
3. 运行 `python3 tools/project_sync.py`，确保没有错误。
4. 提交并推送主仓库；模块仓库有改动也要提交。
5. 如果推送失败或存在未决问题，写入 `PROJECT_STATE.md` 的「待处理」并主动告诉用户。

## 硬规则

- 版本号只以 `ModuleStore.java` 的 `FRAMEWORK_VERSION` 为真源，其他文件由检查脚本核对。
- 改版本或功能时，同步所有出现位置（README、展示页、规范、构建脚本、账本），不要只改一处。
- 不在主仓库之外另建项目副本；旧目录归档或删除。
- 一个事实只在一个地方定义，其他地方引用它。
