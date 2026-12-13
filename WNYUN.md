# 妄念云定制版 Telegram — 改动说明

基于 `DrKLO/Telegram` 官方源码（13.4.6 / 7421）定制。

## 一、已落地改动

| # | 目标 | 文件 | 改动 |
|---|---|---|---|
| 1 | 自有 api_id/hash | `TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java` | `APP_ID=31692119`，`APP_HASH=1a6e6902495c0f09aef0cce2bd445bf0`；`SUPPORTS_PASSKEYS/SUPPORTS_FPNV=false`；`CHECK_UPDATES=false` |
| 2 | 改名「妄念云定制版」 | `TMessagesProj/src/main/res/values/strings.xml` | `AppName`/`AppNameBeta` 改为「妄念云定制版」/「妄念云定制版 Beta」 |
| 3 | 包名 | `gradle.properties` | `APP_PACKAGE=com.wnyun.tg` |
| 4 | 规避 google-services 报错 | `TMessagesProj_App/build.gradle`、`TMessagesProj/build.gradle`、`TMessagesProj_AppStandalone/build.gradle`、`TMessagesProj_AppHuawei/build.gradle` | 注释 `apply plugin: 'com.google.gms.google-services'` |
| 5 | 通讯录账户类型对齐包名 | `ContactsController.java`、`res/xml/auth.xml`、`sync_contacts.xml`、`auth_menu.xml` | `org.telegram.messenger` → `com.wnyun.tg` |
| 6 | 品牌图标 | `res/mipmap-*/ic_launcher*.png`、`icon_foreground*.png`、`drawable-*/ic_launcher_dr.webp`、`drawable/icon_background*.xml` | 用品牌 LOGO 重制（白底 + 深色云朵 WNY） |
| 7 | 去广告（频道赞助消息） | `ChatActivity.java` `addSponsoredMessages` | 首行 `if (true) return;` |
| 8 | 去广告（拉取赞助消息） | `MessagesController.java` `getSponsoredMessages` | `if (true) return null;` |
| 9 | 去广告（推荐频道） | `MessagesController.java` `getChannelRecommendations` | `if (true) return null;` |
| 10 | 去广告（搜索赞助频道） | `DialogsSearchAdapter.java` | 条件恒真，不再请求 `contacts.getSponsoredPeers` |
| 11 | 去广告（视频广告） | `video/VideoAds.java` `load()` | 条件恒真，直接返回 |
| 12 | 去广告（新闻流广告） | `NewsAds.java` `getDesign()` | 返回 `DESIGN_OFF` |
| 13 | Tab 精简为 聊天/搜索/设置/个人信息 | `MainTabsActivity.java` | `newsTabShown=false`、`callsTabShown=false`；`checkUi_optionalTabsVisible` 只显示 Contacts(改造为搜索)/Settings/Profile；`checkOptionalTabs` 强制 false |
| 14 | 搜索栏 | `MainTabsActivity.java` + `GlassTabView.java` | 新增 `TabAnimation.SEARCH`（`outline_header_search`），Contacts 槽位改「搜索」，点击回到聊天列表并唤起搜索 |
| 15 | 登录页导入入口 | `LoginActivity.java` + 新增 `WnyunLoginImport.java` | 手机号页新增「导入 tdata / session 登录」按钮，扫描导入目录并解析 |
| 16 | 云端打包 | `.github/workflows/build-apk.yml` | JDK17 + SDK36 + NDK27.2 + cmake，`assembleAfatDebug`，上传 APK |

## 二、tdata / session 登录：可行性评估

### 结论
官方 Android 源码中**不存在**任何 tdata 或 session 解析/导入代码（全仓库无 `tdata` 字样，无 `.session`/`auth_key` 解析）。要真正导入必须做两件事：

1. **解析层（Java 可做）**——已落地只读解析：
   - `*.session`：Telethon / Pyrogram 的 SQLite，`sessions` 表含 `dc_id, auth_key`。
   - `tdata/`：桌面版目录，含 `key_datas` + `D877F783D5D3EF8C/` 等，为**加密格式**，需解密。
2. **注入层（改 native tgnet）**——**已实现并通过 CI 编译**（见下）。

### 注入层：已实现（session 路径）

已新增：
- `Datacenter::setPermanentAuthKey(ByteArray*, int64_t)`（`tgnet/Datacenter.h|cpp`）
- `ConnectionsManager::setAuthKey(int32_t dcId, ByteArray*, int64_t)`（`tgnet/ConnectionsManager.h|cpp`），内部 `scheduleTask` → 注入 → `saveConfig()` → `reconnect()`
- JNI 注册 `native_setAuthKey (II[BJ)V`（`TgNetWrapper.cpp`）
- Java 封装 `ConnectionsManager.setAuthKey()` + `native_setAuthKey`
- `WnyunLoginImport`：解析 `.session` 的 `dc_id/auth_key`，计算 `auth_key_id = SHA1(key) 末8字节小端`（与官方 `engineKeyId()` 完全一致），注入并 `resumeNetwork`

### 仍需真机验证的点

编译已通过，但**免验证码登录能否真正进入主界面，必须真机验证**。已知缺口：

1. **缺少 userId**：session 文件只有 `dc_id + auth_key`，没有账号 userId。注入后 tgnet 虽已授权，但 `UserConfig.clientUserId` 仍为 0，界面可能停在登录页。
   完整链路还需：用 `users.getUsers([InputUserSelf])` 取回自身用户 → 写 `UserConfig.clientUserId` → `loadConfig()` → 跳 `MainTabsActivity`。
2. **引擎模式**：`AppGlobalConfig.androidMtprotoEngine` 开启时，permanent key 与 `tgnet_engine.dat` 的临时 key 绑定，注入后建议清理该文件。
3. 建议只使用**自己的** session 文件测试（MTProto 授权 = 完整账号访问权）。

### 关键风险（务必知道）
- **绝不能调用 `cleanup(true)`**：会 `clearAuthKey(HandshakeTypeAll)` 把注入的 key 销毁。
- 引擎模式（`mtprotoEngineAtStart`）下 permanent key 与 `tgnet_engine.dat` 的临时 key 绑定，注入后需清空 `tgnet_engine.dat`。
- `auth.importAuthorization` 的 bytes 是服务端签发的迁移包，**不能**由 tdata/session 构造，此路不通。
- tdata 解密需要实现桌面版本地加密（AES-IGE + 口令派生），是独立的大工程。

> 当前状态：App 内按钮会解析 `.session` 并**实际调用注入**（`native_setAuthKey` + `resumeNetworkMaybe`），
> 但因缺少 userId 回填，能否直接进主界面需真机验证；tdata 仍需解密后才能走同一条注入路径。

## 三、已知限制
1. ViewPager 仍有第 2 页（原联系人页）；Tab 点击已改为唤起搜索，但**手势左滑**仍可能翻到该页，建议后续在 `onPositionChanged` 里强制回跳。
2. `USE_CLOUD_STRINGS` 保持 `true`（否则无中文语言包，因仓库无 `values-zh`）；副作用是通知标题可能取云端语言包里的「Telegram」。
3. 首次构建必须先 `git submodule update --init --recursive --depth=1`（WebRTC/FFmpeg 等 28 个子模块）。

## 四、出包流程
1. 把本仓库推到 GitHub（含子模块初始化）。
2. Actions → `Build WNYUN Telegram APK` → Run workflow。
3. 下载 Artifact `wnyun-telegram-apk` 里的 APK。
4. 把 APK 覆盖到下载站：`/root/wnyun/apk/app.apk`（`systemctl restart wnyun-download` 后 `https://tg.wnyun.me` 即可下载）。

### 已踩过的坑（后续改动务必注意）

1. **`android-actions/setup-android@v3` 在 Node24 runner 上会失败** → 已改用官方 commandline-tools 手动安装。
2. **不要直接 push 含上游历史的浅克隆仓库** → GitHub 会报 `did not receive expected object`；本仓库改为 overlay 方案。
3. `ConnectionsManager` 在 `org.telegram.tgnet` 包，写在其包外**必须 import**。
4. `ConnectionsManager` **没有** `resumeNetwork(boolean)` 公开方法（那是 native 私有通道），公开的是 `resumeNetworkMaybe()`。
5. `Datacenter::clearAuthKey(HandshakeTypePerm)` **不会**删除 `authKeyPerm`（仅 `HandshakeTypeAll` 才删），注入时要自己 delete。
6. `authKeyPermId` 不能填 0，必须 `SHA1(auth_key)` 末 8 字节小端（与官方 `engineKeyId()` 一致）。
7. `tgnet.dat` / 子模块历史不要随手删；删 `.git/modules` 会导致本地 git 对象损坏、push 失败。
