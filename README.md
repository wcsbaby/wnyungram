# 妄念云定制版 Telegram — 构建仓库

本仓库**只存放定制改动**（`overlay/`）与 GitHub Actions 工作流。
构建时工作流会自动克隆官方源码 `DrKLO/Telegram`，套用 `overlay/` 覆盖文件后编译出 APK。

## 用法
1. Actions → `Build WNYUN Telegram APK` → **Run workflow**
2. 完成后在 Artifact 下载 `wnyun-telegram-apk`

## 改动清单
见 `WNYUN.md`
