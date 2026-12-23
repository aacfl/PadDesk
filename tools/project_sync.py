#!/usr/bin/env python3
"""project-sync 一致性检查脚本（只读）。

用法:
  python3 tools/project_sync.py [项目根目录]

读取项目根目录下的 tools/project-sync.json（或 .project-sync.json），检查：
1. 版本真源与各文档/页面中的版本声明是否一致；
2. 各登记仓库是否有未提交改动；
3. 各仓库 HEAD 是否已记录到 PROJECT_STATE.md 的仓库表中。

退出码: 0 = 无错误（允许有提醒）；1 = 存在不一致或配置/文件错误。
"""
import json
import os
import re
import subprocess
import sys


def find_root(start):
    cur = os.path.abspath(start)
    while True:
        for rel in (".project-sync.json", os.path.join("tools", "project-sync.json")):
            cfg = os.path.join(cur, rel)
            if os.path.isfile(cfg):
                return cur, cfg
        parent = os.path.dirname(cur)
        if parent == cur:
            return None, None
        cur = parent


def git(repo, *args):
    p = subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True)
    return p.returncode, p.stdout.strip(), p.stderr.strip()


def line_no(text, pos):
    return text.count("\n", 0, pos) + 1


def first_group(m):
    return m.group(1) if m.groups() else m.group(0)


def parse_ledger_commits(path):
    rows = {}
    if not os.path.isfile(path):
        return rows
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            s = line.strip()
            if not s.startswith("|"):
                continue
            cells = [c.strip() for c in s.strip("|").split("|")]
            if len(cells) < 5:
                continue
            name = cells[0].strip("` ")
            if not name or name in ("仓库", "---") or set(name) <= set("-: "):
                continue
            rows[name] = {
                "path": cells[1].strip("` "),
                "version": cells[3].strip("` "),
                "commit": cells[4].strip("` "),
            }
    return rows


def main():
    start = sys.argv[1] if len(sys.argv) > 1 else os.getcwd()
    root, cfg_path = find_root(start)
    if not root:
        print("[错误] 未找到 tools/project-sync.json 或 .project-sync.json")
        return 1

    with open(cfg_path, encoding="utf-8") as f:
        cfg = json.load(f)

    errors = 0
    warnings = 0

    def err(msg):
        nonlocal errors
        errors += 1
        print(f"[错误] {msg}")

    def warn(msg):
        nonlocal warnings
        warnings += 1
        print(f"[提醒] {msg}")

    def ok(msg):
        print(f"[通过] {msg}")

    # 1. 版本真源
    version = None
    src = cfg.get("version_source")
    if src:
        p = os.path.join(root, src["file"])
        if not os.path.isfile(p):
            err(f"版本真源文件不存在: {src['file']}")
        else:
            with open(p, encoding="utf-8", errors="replace") as f:
                text = f.read()
            m = re.search(src["regex"], text)
            if not m:
                err(f"版本真源未匹配到版本号: {src['file']}")
            else:
                version = first_group(m)
                ok(f"版本真源 {src['file']}: {version}")

    # 2. 文档/页面中的版本声明
    if version is not None:
        for chk in cfg.get("version_checks", []):
            p = os.path.join(root, chk["file"])
            if not os.path.isfile(p):
                warn(f"待检查文件不存在: {chk['file']}")
                continue
            with open(p, encoding="utf-8", errors="replace") as f:
                text = f.read()
            matches = list(re.finditer(chk["regex"], text))
            if not matches:
                warn(f"{chk['file']} 未匹配到版本声明（格式可能已变）")
                continue
            for m in matches:
                found = first_group(m)
                if found != version:
                    err(f"{chk['file']}:{line_no(text, m.start())} 写的是 {found}，应为 {version}")
        if not errors:
            ok("版本声明全部一致")

    # 3. 账本
    ledger_path = os.path.join(root, cfg.get("ledger", "PROJECT_STATE.md"))
    ledger = parse_ledger_commits(ledger_path)
    if not os.path.isfile(ledger_path):
        warn(f"账本不存在: {cfg.get('ledger', 'PROJECT_STATE.md')}")
    else:
        ok(f"账本: {cfg.get('ledger', 'PROJECT_STATE.md')}")

    # 3b. 需求提示词
    req_rel = cfg.get("requirements")
    if req_rel:
        req_path = os.path.join(root, req_rel)
        if not os.path.isfile(req_path):
            warn(f"需求提示词文件不存在: {req_rel}")
        else:
            ok(f"需求提示词: {req_rel}")

    # 4. 仓库检查
    main_repo = None
    for repo in cfg.get("repos", []):
        name = repo["name"]
        path = repo["path"]
        if not os.path.isabs(path):
            path = os.path.join(root, path)
        if main_repo is None:
            main_repo = (name, path)
        if not os.path.isdir(path):
            err(f"仓库目录不存在: {name} -> {path}")
            continue
        rc, out, _ = git(path, "rev-parse", "--short", "HEAD")
        if rc != 0:
            err(f"{name} 不是 git 仓库或无法读取 HEAD")
            continue
        head = out
        rc, status, _ = git(path, "status", "--porcelain")
        if status:
            lines = status.splitlines()
            preview = "; ".join(lines[:4]) + (" ..." if len(lines) > 4 else "")
            warn(f"{name} 有 {len(lines)} 个未提交改动: {preview}")
        row = ledger.get(name)
        if not row:
            warn(f"{name} 未登记在账本仓库表中")
        else:
            is_main = bool(repo.get("main")) or (main_repo is not None and main_repo[0] == name)
            if is_main:
                if version is not None and row["version"] and row["version"] != version:
                    err(f"账本 {name} 版本写的是 {row['version']}，应为 {version}")
                else:
                    ok(f"{name}（主仓库）账本版本一致")
            elif recorded := row["commit"]:
                if not (head.startswith(recorded) or recorded.startswith(head)):
                    rc, log, _ = git(path, "log", "--oneline", f"{recorded}..HEAD")
                    if rc == 0 and log:
                        cnt = len(log.splitlines())
                        warn(f"{name} 自账本记录 {recorded} 后有 {cnt} 个新提交（先看 git log）")
                    else:
                        warn(f"{name} HEAD={head} 与账本记录 {recorded} 不一致")
                else:
                    ok(f"{name} HEAD={head} 与账本一致")
            else:
                ok(f"{name} HEAD={head}（账本未记录提交）")

    # 5. 远程推送凭证检查（可选，不修改远程）
    if cfg.get("remote_auth_check") and main_repo:
        name, path = main_repo
        rc, url, _ = git(path, "remote", "get-url", "origin")
        if rc != 0:
            warn(f"{name} 未配置 origin 远程，无法检查 GitHub 推送凭证")
        else:
            rc, branch, _ = git(path, "rev-parse", "--abbrev-ref", "HEAD")
            refspec = f"HEAD:refs/heads/{branch}" if rc == 0 and branch and branch != "HEAD" else "HEAD"
            env = os.environ.copy()
            env["GIT_TERMINAL_PROMPT"] = "0"
            try:
                p = subprocess.run(
                    ["git", "-C", path, "push", "--dry-run", "origin", refspec],
                    capture_output=True, text=True, env=env, timeout=20,
                )
                msg = (p.stderr or p.stdout).strip()
                low = msg.lower()
                auth_fail = any(k in low for k in (
                    "could not read username", "authentication failed",
                    "permission denied", "invalid username or password",
                    "remote: invalid", "http basic: access denied",
                    "support for password authentication was removed",
                ))
                if p.returncode == 0:
                    ok("远程推送凭证可用")
                elif auth_fail:
                    err(f"远程推送凭证不可用（缺失/过期/权限不足），请更新凭证: {msg.splitlines()[-1] if msg else '未知错误'}")
                else:
                    warn(f"远程推送预检未通过（可能是分支状态问题，需人工确认）: {msg.splitlines()[-1] if msg else '未知错误'}")
            except subprocess.TimeoutExpired:
                warn("远程推送凭证检查超时（网络或认证可能有问题）")

    print(f"\n汇总: {errors} 个错误, {warnings} 个提醒")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
