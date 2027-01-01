# 央视直播（CCTV Live）

兼容 Android 5.0+（minSdk 21）的央视直播应用，同时适配手机（触屏）与 Android TV（遥控器）。
调度策略：**YouTube 官方直播优先 → 公开 M3U / IPv6 源补位 → 直连与 `[加速]` 反代双轨测速择优**。

## 下载安装

每次推送到 `main`，GitHub Actions 会自动编译并发布到 **Releases → `latest-debug`**（Pre-release）。
用手机或电视浏览器打开仓库的 Releases 页面，点击 `app-debug.apk` 即可下载安装。
仓库内固定了调试签名（`keystore/debug.keystore`），新版本可直接覆盖安装。

## 操作方式

| 遥控器 | 作用 |
| --- | --- |
| 上 / 下（或 CH+ / CH-） | 上一个 / 下一个频道 |
| 左 / 右 | 在当前频道的可用数据源之间切换 |
| 确认键 | 呼出左侧频道抽屉；在抽屉内确认即换台并收起 |
| 右键（抽屉打开时） | 收起抽屉 |
| 菜单键 | 打开「网络 / 配置设置」 |
| 返回键 | 收起抽屉；播放界面 2 秒内连按两次退出 |

| 触屏 | 作用 |
| --- | --- |
| 单击画面 | 显示 / 隐藏底部数据源状态栏 |
| 双击画面，或点状态栏「☰ 频道」 | 打开频道抽屉（内含「设置」入口） |
| 上滑 / 下滑 | 下一个 / 上一个频道 |
| 左滑 / 右滑 | 切换数据源 |
| 点击状态栏上的线路标签 | 切换到该线路（失效线路会先重新测速） |

底部状态栏正常播放 6 秒无操作后自动淡出；自动切源、网络异常、点击或按键时重新浮现。

## 语言 / Language

支持简体中文与 English。在「设置」页顶部的 **语言 / Language** 中选择「跟随系统 / 简体中文 / English」，
选择后立即生效并自动记住；切换时界面会重建，但当前频道不会中断。Android 13+ 也可在系统的「应用语言」里切换。

- 界面文案：`res/values/strings.xml`（英文，兜底）与 `res/values-zh/strings.xml`（简体中文）。
- 频道名：英文界面显示 `channels.json` 里的 `name_en`，缺失或为空时回退显示 `name`。

## 国内 / 海外网络判断

中国大陆网络访问不了 YouTube，国内源直连也足够快，所以大陆用户**不生成 YouTube 官方源，也不生成 `[加速]` 线路**
（即使填了反代前缀也不会走，不消耗 Workers 配额）。

「设置 → 网络区域」有三个选项：

| 选项 | 行为 |
| --- | --- |
| 自动判断（默认） | 按下面的规则探测，结果会显示在该选项上方 |
| 中国大陆 | 强制不使用 YouTube 与 `[加速]` |
| 海外 | 强制启用 YouTube 与 `[加速]` |

自动判断同时做两件事（各约 4 秒超时）：读取 `https://www.cloudflare.com/cdn-cgi/trace` 返回的出口 IP 国家代码，
以及测试 `https://www.youtube.com/generate_204` 是否连通。

- 出口不在中国大陆 → 海外
- 出口在中国大陆但 YouTube 能连通（设备已挂代理）→ 按海外处理
- 出口在中国大陆且 YouTube 不通 → 中国大陆
- 两项都失败（多半断网）→ 沿用上次结果；从未判断过则按海外处理

首次启动会等这次探测完成再选源；之后每次启动、点击「重新测速连接」、修改 HTTP 代理或 DoH 时在后台复查。

## 远程配置 `channels.json`

- 启动时先读本地缓存（无缓存则读内置 `assets/channels.json`）立即起播，同时后台拉取远程配置。
- **仅当远程 `version` 大于本地 `version` 时**才更新缓存并热刷新频道与源池——修改后务必把 `version` 调大。
- 默认地址为 `https://cdn.jsdelivr.net/gh/<OWNER>/<REPO>@main/channels.json`。
  通过 GitHub Actions 编译时会自动替换为本仓库的 `<OWNER>/<REPO>`，也可在「设置 → 远程 channels.json 地址」中改写。
- 所以日常维护只需：编辑仓库根目录的 `channels.json` → 调大 `version` → 提交。无需重新装包。
- jsDelivr 对 `@main` 有最长约 12 小时缓存；想立即生效可访问
  `https://purge.jsdelivr.net/gh/<OWNER>/<REPO>@main/channels.json`。

字段说明：

| 字段 | 说明 |
| --- | --- |
| `global_config.default_user_agent` / `default_referer` | 全局默认请求头 |
| `global_config.m3u_subscriptions[]` | 外部 M3U 订阅，`weight` 会被其下所有线路继承 |
| `channels[].name_en` | 可选，英文界面显示的频道名；`m3u_subscriptions[].name_en` 同理 |
| `channels[].aliases` | M3U 频道名匹配用别名（去空格、去短横线、转大写后比较） |
| `channels[].youtube_url` | YouTube 直播页地址；为 `null` 时跳过 YouTube 解析 |
| `channels[].custom_streams[]` | 自定义线路，支持 `name`、`url`、`weight`、`referer`、`user_agent` |

## 反代加速网关（Cloudflare Workers）

1. 在 Cloudflare 新建一个 Worker，把 [`workers/proxy.js`](workers/proxy.js) 的内容粘贴进去并部署。
   建议把脚本顶部的 `ACCESS_TOKEN` 改成你自己的口令。
2. 在应用「设置 → 反代加速网关前缀」中填入：

   ```
   https://你的Worker域名/?token=cctv2026&url=
   ```

3. 保存后立即生效：每条非 YouTube 线路都会多出一条名称带 ` [加速]` 的副本参与测速。

为节省 Workers 每日 10 万次免费额度，只要直连线路实测 **≥ 300 KB/s 且首字节延迟 < 1500 ms** 就优先用直连，
除非 `[加速]` 线路速率达到直连的 2 倍以上。YouTube 官方流不会生成 `[加速]` 副本。清空前缀即关闭反代。

前缀中含 `?` 或 `=` 时，原始地址会先做 URL 编码再拼到末尾；否则按路径直接拼接。

## 设置项一览

反代加速网关前缀、远程 `channels.json` 地址、自定义 M3U 订阅（每行一个）、DNS over HTTPS（Cloudflare / 阿里）、
HTTP 代理、全局 User-Agent、全局 Referer。全部保存即生效，无需重启。

## 自动切源规则

- 播放中连续 5 秒下载速率低于 150 KB/s，或连续缓冲超过 4 秒 → 自动切到下一条可用线路（两次切换至少间隔 15 秒）。
- YouTube 链接约 6 小时过期，播放遇到 HTTP 403 时自动重新解析并续播。
- YouTube 频道当前没有直播时，状态栏该线路显示「未开播」，自动改用其他线路；首次解析较慢时先用其他线路起播，解析成功后自动升级到 YouTube。
- YouTube 解析依赖 NewPipeExtractor（当前 v0.26.5）。YouTube 改版后旧版本会失效（v0.24.5 已无法解析），届时需升级 `app/build.gradle.kts` 中的版本号。
- 手机锁定横屏；平板不锁定方向，竖屏时画面按 16:9 居中显示。
- 排查线路问题：`adb logcat -s CCTV` 可看到每条线路的测速结果与失败原因。
- 所有线路都不可用时，画面中央显示提示卡片，提供「重新测速连接 / 切换其他频道 / 网络/配置设置」。

## 工程结构

```
app/src/main/java/com/cctvlive/app/
├── App.kt                    Conscrypt 注册 → OkHttp → NewPipe 初始化
├── data/
│   ├── model/Models.kt       channels.json 数据模型与运行期线路模型
│   ├── ConfigRepository.kt   三级加载 + version 校验 + M3U 并发拉取
│   ├── M3uParser.kt          M3U/TXT 解析、频道名归一化与归并
│   └── SettingsStore.kt      用户设置
├── net/Http.kt               OkHttp：DoH、HTTP 代理、旧系统根证书补丁
├── youtube/                  NewPipeExtractor 适配与 hlsManifestUrl 解析
├── engine/
│   ├── SourceBuilder.kt      生成直连 / [加速] 双轨候选线路
│   ├── SpeedProbe.kt         m3u8 + 首个分片测速（KB/s、TTFB）
│   └── SourceSelector.kt     择优算法
├── player/PlayerController.kt  Media3 ExoPlayer 封装，硬解优先、自动降级软解
└── ui/                       主界面、频道抽屉、状态栏、设置页
```

## 本地编译（可选）

需要 JDK 17 与 Android SDK（compileSdk 35）：

```
./gradlew assembleDebug
```

## 说明

本应用只是播放器，不提供任何节目内容。YouTube 直播来自各频道官方账号，其余线路来自
`channels.json` 中配置的第三方公开订阅，可用性由订阅提供方决定，请自行确认使用是否符合当地法律与版权要求。

## 中国大陆直连说明

- 公开订阅里的线路大多是境外中转服务器，大陆直连时多数连不上，能通的码率也较低（约 100–400 KB/s）。实测结果随时间和网络变化。
- `global_config.blocked_url_keywords`：订阅线路的 URL 含其中任一关键字即被丢弃，用来剔除“能连通但内容不对”的线路（测试卡、录像回放、串台）。
- 每个订阅对每个频道最多保留 6 条线路；测速超时 12 秒。
- 低速切换只在缓冲持续缩水时触发，低码率线路不会被误判。

## 线路自动检测（CCTV-13）

- `.github/workflows/check-streams.yml` 每天北京时间 05:17 运行一次，也可在 Actions 页面手动触发并填写要检测的频道 id（空格分隔）。
- `tools/check_streams.py` 从各订阅里找出该频道的全部线路，逐条测速（速率 ≥150 KB/s、首包 <4 秒），并隔 12 秒复查播放列表是否在前进（确认是直播）。
- 通过的线路最多固定 3 条，写入该频道的 `custom_streams`，带 `"auto": true` 标记；上次固定且仍可用的线路优先保留。手写的线路（不带 `auto`）不会被改动。
- 只有固定的线路发生变化时才提交，并自动调大 `version`，应用下次启动时通过远程配置生效，不需要重新装包。jsDelivr 有缓存，生效可能延迟数小时。
- 局限：检测在 GitHub 的海外机房进行，结果代表海外网络；它只能判断“能连通、够快、在直播”，判断不了画面内容是否正确，内容不对的线路仍需加入 `blocked_url_keywords`。
- 本机试跑：`python tools/check_streams.py cctv13 --dry-run`

## 应用自动更新

- 启动约 20 秒后检查一次，之后每 6 小时检查一次；发现版本号更大的云端编译时，在后台下载安装包，校验大小与 SHA-256 通过后弹出“发现新版本”对话框。
- 点“安装”后由系统安装器完成，**系统会再让你确认一次**：Android 不允许普通应用静默安装。Android 8 及以上首次使用时，还需要在系统弹出的页面里允许本应用“安装未知应用”。点“稍后”则本次运行不再提示，下次启动再问。
- 版本号就是云端编译的运行编号（`1.0.<编号>`）。每次云端编译会发布 `version.json`（版本号、大小、SHA-256）。
- 下载路线依次为：GitHub Releases → jsDelivr 镜像的 4 个入口（仓库的 `dist` 分支，中国大陆可直连）→ 设置里的反代加速网关（如已填写）。某条路线 15 秒后平均速度仍低于 150 KB/s 就自动换下一条。jsDelivr 有缓存，新版本可能延迟数小时才能从镜像取到。
- 本地自行编译的包没有仓库信息，不会检查更新。
- 「设置 → 应用更新」显示当前版本，可手动「检查更新」（会显示下载进度，完成后同样弹出安装对话框），也可以把自动更新关掉；开关切换后立即生效，关闭后仍可手动检查。

## 线路配置自动刷新

应用启动时以及运行中每 30 分钟检查一次远程 `channels.json`，版本号更大时自动更新线路并重新拉取订阅，不打断正在正常播放的线路。配合上面的“线路自动检测”，固定线路每天更新后无需重新装包。


## 家庭 IPTV 转发（自用）

把国内家里的运营商 IPTV 转成 HTTP 地址，填进「自定义 M3U 订阅」即可在应用里观看。自己填的订阅是首选线路，测速通过就优先于内置公开线路。搭建步骤见 [docs/home-iptv-relay.md](docs/home-iptv-relay.md)。

## 央视官网线路

- 频道配置里的 `official_page`（央视网官方直播页地址）会生成一条「央视官网」线路：应用内原样加载官方直播页，由官方播放器播放，应用只把画面铺满屏幕。
- 全程自动播放，不需要触摸或鼠标，遥控器按键不变。
- 优先级：先比清晰度，4K → 2K → 1080p → 720p（测速时从视频分片里读出画面高度，并要求速率带得动该清晰度）；同一档内 YouTube 官方源 → 自己填的订阅 → 公开订阅。央视官网线路（最高 720p）作为兜底，排在它后面的只有清晰度不足 720p 或没测出清晰度的线路。
- 官方播放器提示当前地区不可播放（海外看体育、电影等频道时常见），或迟迟出不了画面时，自动切到其他线路。
- 需要较新的系统网页组件（Android System WebView 80 以上）；过旧的设备不启用这条线路。
- 这条线路不显示下载速率，起播比普通线路慢（实测约 10–15 秒）。
