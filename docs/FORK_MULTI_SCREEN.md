# 多屏分支使用说明（u-9v fork）

本分支基于 [`lejw0925/android-virtual-screen`](https://github.com/lejw0925/android-virtual-screen)，保留原项目的虚拟屏、Shizuku/Root 后端和 MCP 协议，并增加多虚拟屏、屏幕管理界面、自动构建安装和 MCP 热更新。

## 1. 与原版共存

| 项 | 原版 | 本分支 |
|---|---|---|
| applicationId | `io.github.lejw0925.virtualscreen` | `io.github.u9v.virtualscreen` |
| 应用名 | 虚拟屏 | 虚拟屏 多屏版 |
| 调试签名 | 每次 CI 随机 debug key | 固定 CI debug key（GitHub Secrets） |
| 版本 | 0.2.1 | 0.3.0-multi-debug |

两个包名不同，可以同时安装。CI debug 构建使用固定密钥，后续 `adb install -r` 可以覆盖升级而不丢失应用数据。

## 2. 多虚拟屏

- 每块虚拟屏对应一个独立的特权后端进程（Root `app_process` 或 Shizuku UserService），互不共享 `displayId`、Surface 和输入通道。
- MCP 创建接口 `create_screen` 可以重复调用，默认上限 4 块，硬上限 8 块；热更新可通过 `avs.setPolicy("max_screens", N)` 调整。
- 手机端首页显示全部虚拟屏的实时缩略图、displayId、分辨率、当前包名和错误状态；可逐块「接管」或「关闭」，也可「全部关闭」。
- 关闭一块屏时，特权引擎会记录该屏启动过的包，并在释放 `VirtualDisplay` 前对只在该屏运行、主屏和其他虚拟屏都没有同名任务的包执行 `am force-stop`。预装但使用普通应用 UID（uid≥10000）的计算器/相机等也会停止；uid<10000 的核心系统进程不碰。
- 关闭动作由该屏自己的后端完成：Shizuku 解除对应 UserService 绑定，Root 关闭对应 `app_process` 的 stdin，进程和显示一起退出。

## 3. MCP 多屏参数

所有屏幕级工具新增可选参数 `screen_id`；省略时使用手机端当前活动屏。`get_status` 同时返回 `screens` 数组和 `active_screen_id`。

新增工具：

| 工具 | 作用 |
|---|---|
| `list_screens` | 列出全部屏及其 displayId、尺寸、包名、状态、错误 |
| `select_screen` | 选择后续工具的默认屏，需 `screen_id` |
| `close_all_screens` | 关闭全部屏，保留 MCP 服务和控制租约 |

`create_screen` 额外接受可选 `label`。`close_screen` / `configure_screen` / `launch_app` / `observe` / 输入类工具都接受 `screen_id`。

典型流程：

```text
acquire_control
create_screen  -> screen_id=A
launch_app     screen_id=A
create_screen  -> screen_id=B
launch_app     screen_id=B
observe        screen_id=B
...
close_screen   screen_id=A
close_all_screens
release_control
```

## 4. 热更新（无需重新编译/安装）

MCP 增加以下工具：

| 工具 | 作用 |
|---|---|
| `get_runtime_diagnostics` | 应用版本、后端、全部屏、热更新状态、最近日志 |
| `read_logs` | 读取应用私有运行日志（不是系统 logcat） |
| `apply_hotfix` | 原子应用一段 JavaScript 修复脚本，立即在当前进程生效 |
| `rollback_hotfix` | 回滚到上一段脚本；无上一段时停用 |
| `get_hotfix_status` | 查看脚本哈希、注册的工具、hook 和错误 |

热更新脚本运行在 Rhino 沙箱中，有 300 万条指令上限，只能访问以下宿主 API：

```js
avs.log(message)
avs.version()
avs.screens()                    // JSON 字符串，来自 sessions.summaries()
avs.setPolicy(key, value)        // max_screens / preview_interval_ms / close_app_wait_ms
avs.registerTool(name, description, schemaJson, handler)
avs.hook("before_tool" | "after_tool", handler)
avs.storageGet(key) / avs.storageSet(key, value)
```

自定义工具 handler 接收 `argsJson` 字符串，返回 JSON 字符串：

```js
// 示例：修复脚本
avs.log("screen repair loaded");
avs.setPolicy("max_screens", 6);

avs.registerTool(
  "screen_health",
  "Return compact screen health and errors",
  JSON.stringify({
    type: "object",
    properties: { purpose: { type: "string", maxLength: 300 } },
    required: ["purpose"],
    additionalProperties: false
  }),
  function (argsJson) {
    var screens = JSON.parse(avs.screens());
    var bad = screens.filter(function (s) { return s.error_code; });
    return JSON.stringify({
      ok: true,
      values: { screen_count: screens.length, unhealthy: bad }
    });
  }
);

// 可选：替换某个内置工具的返回；返回 handled:false 表示放行
avs.hook("before_tool", function (name, argsJson) {
  if (name === "list_screens") {
    return JSON.stringify({ handled: true, ok: true, values: { screens: [] } });
  }
  return JSON.stringify({ handled: false });
});
```

调用：

```json
{
  "name": "apply_hotfix",
  "arguments": {
    "script": "avs.log('loaded'); avs.setPolicy('max_screens', 6);",
    "name": "repair-1",
    "dry_run": true,
    "purpose": "Validate a hotfix before applying it"
  }
}
```

`dry_run=true` 只解析和加载脚本，不写盘、不替换当前脚本。正式应用后脚本保存在应用私有目录 `files/hotfix/current.js`，进程重启自动加载。连续两次启动失败会隔离当前脚本，避免热更新导致启动循环。

**边界**：热更新能修 MCP 工具层、策略、工具编排和新增工具；Kotlin/Java 原生代码、布局和清单权限的缺陷仍需要 GitHub Actions 重新构建。`apply_hotfix` 不开放任意 shell、Root 或系统设置能力。

## 5. GitHub Actions 自动构建与 ADB 自动安装

- `.github/workflows/build.yml` 在 `main` / `multi-screen-hotfix` push 和手动触发时运行单元测试、Lint、Debug/Release 构建。
- `main` 构建成功后，会把 `virtual-screen-multi-debug.apk`、`SHA256SUMS`、`build-info.json` 发布到滚动预发布 `ci-latest`。
- 宿主机（能访问手机 adb 的机器）运行：

```sh
chmod +x scripts/adb-auto-install.sh
ANDROID_SERIAL=<serial> ./scripts/adb-auto-install.sh
```

脚本每 60 秒读取 `ci-latest/build-info.json`，commit 变化时下载 APK，优先执行无界面的 `adb shell cmd package install -r -d -g`（锁屏也能装）；若该路径失败且手机已解锁，再回退到 `adb install -r -d -g`。安装成功后写入 `~/.local/state/avs-auto-install/last-installed-commit`。单次检查用 `--once`。

如果 ROM 仍弹出安装器确认框，脚本会失败等待下一次；此时可像本会话一样用截图定位 `android:id/button1`（「继续安装」）并只点该按钮，再重跑。

作为用户级 systemd 服务常驻：

```sh
mkdir -p ~/.config/systemd/user
cp scripts/avs-auto-install.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now avs-auto-install.service
```

> GitHub 托管 runner 无法直接访问手机；自动安装必须由持有 adb 连接的宿主机完成。不要把 adb 端口暴露到公网。

## 6. 上游同步

`.github/workflows/sync-upstream.yml` 每天 03:17 UTC 执行：

1. `git fetch upstream main`
2. `git merge upstream/main`（合并，不 reset、不 force-push）
3. 无冲突：推送 `main` 并显式触发构建
4. 有冲突：`git merge --abort`，保留 fork 现状，创建/更新 `Upstream sync conflict` issue，附冲突文件清单

这样上游功能会持续进入 fork，但本地多屏/热更新提交不会被覆盖；冲突需要人工按 issue 解决。

## 7. 验证清单

- [ ] 原版与多屏版可同时安装，包名不同
- [ ] `create_screen` 连续创建至少 2 块屏，`get_status.screens` 数量正确
- [ ] 手机首页显示全部屏缩略图，可切换接管
- [ ] `close_screen` 只关闭目标屏，其他屏仍可 `observe`
- [ ] 关闭目标屏后，只在该屏运行的应用进程消失；主屏同名应用仍在
- [ ] `close_all_screens` 后 `screens=[]`，MCP 仍可 `create_screen`
- [ ] `apply_hotfix` 注册的新工具出现在 `tools/list`，调用返回预期
- [ ] `rollback_hotfix` 后新工具消失
- [ ] `ci-latest` 构建能被 `adb-auto-install.sh --once` 安装
- [ ] Shizuku+ 设备可执行 `adb shell pm grant io.github.u9v.virtualscreen af.shizuku.plus.permission.API_V23` 后无界面授权
