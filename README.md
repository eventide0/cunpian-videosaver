# 存片（CunPian）

一个零第三方依赖的 Android 本地解析下载小工具：粘贴抖音 / B站分享链接，解析出可下载项（视频 / 音频 / 图片），保存到 `Downloads/存片/`。解析与下载全在本机完成，不过任何服务器。

## 功能

- 抖音：视频短链、PC 链接、图文作品（图片 + 原声）
- B站：BV 号、b23 短链（单文件 mp4，自动取最高公开档）
- **画质择优**：抖音按真实分辨率择优取档（默认档 vs 1080p 档自动比较，取更高者，不会因为强开 1080p 把低清视频降档），列表标签显示的是**实测分辨率**而不是接口自称的档位
- 每项独立下载，按钮上显示百分比进度，顶部有「已完成 X/Y · 进行中 Z · 失败 F」汇总
- 图片缩略图网格，点开全屏、左右滑动切换
- **应用内检查更新**：发现新版直接提示、一键跳浏览器下载安装，不用自己去 GitHub 找
- 「存文案到便签」：把作品文案通过系统分享交给便签 / 备忘录 App
- 跟随系统深浅色：日间浅色玻璃，夜间暗色
- 纯 Java 实现，APK 约 106KB，只有一个权限（联网）

## 下载

到 [Releases 页面](https://github.com/eventide0/cunpian-videosaver/releases) 下载最新版本的 APK 安装即可。Android 8.0 以上。

当前**已发布**版本：v0.5.6。

| 用途 | 链接 |
|---|---|
| 附件直链（国内实测可通，不经过网页） | https://github.com/eventide0/cunpian-videosaver/releases/download/v0.5.6/cunpian-v0.5.6.apk |
| 仓库内副本 | [apk/cunpian-v0.5.6.apk](apk/cunpian-v0.5.6.apk) |

APK 为 debug 签名，仅供个人使用。**App 内已内置「检查更新」**（设置面板里，或启动时自动检查），发现新版会直接提示、一键跳浏览器下载安装 —— 不用自己去 GitHub 找。

> 国内网络提示：`raw.githubusercontent.com` 直连不通，GitHub 网页版也可能打不开；上表的**附件直链**和 App 内更新走的是 `api.github.com` + `release-assets`，实测都能通（100KB 左右的包 1 秒内下完）。

### 下一版（开发中，尚未发布）

v0.5.7 – v0.5.10 已在仓库里做完，等一次发布：

| 版本 | 内容 |
|---|---|
| v0.5.7 | 抖音画质档位择优（修「下载的比 App 里糊」） |
| v0.5.8 | 去掉「视频 带水印(备用)」项（实测那条更差） |
| v0.5.9 | 应用内更新提示改成底部悬浮胶囊（不遮挡、不打断使用），点开看这次更新了什么 |
| v0.5.10 | 修抖音「图文 + 视频剪辑」作品（分享链接是 `/share/slides/…`）解析不出来；只粘 BV 号也能认；粘到主页链接时提示改得更直白 |

## 构建

需要 JDK、Android SDK platform 34 与 build-tools（aapt2 / zipalign / apksigner），并把 `adb` 加入 PATH。dex 阶段用 SDK 自带的 `r8.jar`（build-tools 34 自带的 `d8.bat` 是 dev 版，dex 时会 NPE）。

```powershell
$env:ANDROID_SDK_ROOT = "你的 Android SDK 路径"
# 必须用 pwsh 7（PowerShell 5.1 在 Stop 模式下会把原生命令的 stderr 当终止错误）
pwsh -File app/build.ps1 -Install
```

`-Install` 表示装到当前连接的设备。签名密钥缺失时，构建脚本会自动用 `keytool` 生成 debug keystore。

改版本号要同时改两处：`app/AndroidManifest.xml` 的 `versionName`/`versionCode`，和 `app/build.ps1` 里的 `$ApkName`（两者不一致时构建脚本会直接报错）。

## 用法

1. 在 App 里粘贴分享链接点「解 析」，或直接把链接分享给本 App
2. 点每项右侧「下载」：视频 / 音频 / 图片写入 `Downloads/存片/`，按钮上显示进度
3. 图片项点缩略图看大图，左右滑动切换
4. 「存文案到便签」把文案发给系统便签 App
5. 「清空」重置输入框、结果与进度计数

## 目录

| 目录 | 内容 |
|---|---|
| `app/` | 应用源码、资源与无 Gradle 构建脚本 |
| `apk/` | 当前发布版本的 APK |
| `docs/解析原理.md` | 抖音 / B站的本地解析原理与画质探测原理 |

## 声明

- 本项目仅用于个人学习与技术研究。使用前请确认你有权访问相关内容，并遵守目标平台的服务条款及所在地法律法规。
- 解析与下载均在本机完成，项目不收集或上传任何用户数据。
- 平台接口可能随时变动，本项目不保证功能长期可用；使用后果由使用者自行承担。
- 本项目与抖音、哔哩哔哩等平台无关联，未包含其任何代码或资源。

## License

MIT，详见 [LICENSE](LICENSE)。
