# 收藏夹管理（Android）

登录 PC 端同一个云端账号后，对收藏夹内容进行增删改查的安卓 app。

## 数据流

与 PC 端一致，通过 Cloudflare Worker 的 HTTP 接口读写收藏夹：

```
登录 (账号+密码) ──POST /login──▶ 返回 JWT token
读取         ──POST /load  (带 token)──▶ 返回全部收藏夹和条目
保存         ──POST /save  (带 token)──▶ 全量替换收藏夹
删除单条     ──POST /delete (带 token)──▶ 按条目 id 删除
```

APK 里**不含任何密钥**，token 登录后动态获取，存在 app 私有空间
（SharedPreferences），过期后需重新登录。

## 功能

- **登录**：从两个只读的 Worker 地址选项中选择一个（`clipboard-fav-worker` / `pyime`），填写账号、密码；token 有效时下次打开免登录。
- **查**：下拉切换收藏夹；搜索框按内容/描述过滤当前收藏夹；「刷新」重新拉取。
- **增**：底部「新增条目」向当前收藏夹添加内容与描述；「管理收藏夹 → 新建收藏夹」。
- **改**：点击条目编辑内容和描述；长按条目可复制、移动到其他收藏夹；
  「管理收藏夹」可重命名当前收藏夹。
- **删**：长按条目删除；「管理收藏夹 → 删除当前收藏夹」。
- **登出**：清除本地 token，回到登录页。

所有修改都会先重新拉取云端最新数据再提交，尽量避免覆盖其它设备的改动。

## 配置

- 可选的 Worker 地址在 `MainActivity.kt` 的 `presetUrls`（登录页以下拉框只读选择）。
- 账号使用 PC 端已注册的账号（数据按账号隔离）。

## 构建

用 **Android Studio** 打开本目录（`Android_App`）即可：File → Open → 选择文件夹 →
Gradle Sync → Run。

命令行构建（需本机有 Gradle 8.7+ 与 Android SDK）：

```
./gradlew assembleDebug
```

APK 输出在 `app/build/outputs/apk/debug/app-debug.apk`。

## 技术栈

Kotlin + 传统 View（XML 布局 + RecyclerView + ViewBinding），网络用 JDK 自带
`HttpURLConnection` + `org.json`，无第三方网络/JSON 依赖。
