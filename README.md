# DouTV - 抖音电视版

面向 Android TV / 电视盒子的第三方抖音客户端。卡片墙、播放器、菜单全部原生实现（Kotlin View + Media3/ExoPlayer），隐藏 WebView 只在后台负责登录与取数据，不渲染页面，因此低配电视也能流畅播放。

## 功能

- **原生卡片墙**：推荐、放映厅、短剧、关注、我的、搜索、设置，3:4 竖版封面，遥控器焦点导航
- **原生播放器**：ExoPlayer 硬解，支持 0.75x～2.0x 倍速、画质切换、默认最高画质、画面比例（适应 / 填充 / 裁剪）
- **两种播放模式**：视频流（全屏沉浸）与传统模式（底部工具栏，含进度、选集、倍速、清晰度、比例、循环）
- **记忆续播**：从上次进度继续播放，可在播放设置中关闭
- **循环连播**：合集、短剧播完自动下一集
- **扫码登录**：电视直接显示二维码，手机扫码登录 / 切换账号；也可在手机上粘贴 Cookie 导入
- **登录状态**：Cookie 持久化，重启免登录；设置里显示剩余有效期
- **手机投递**：同一局域网内手机扫码打开投放页，输入关键词或粘贴抖音分享链接，电视端显示「接收中」卡片并自动解析播放
- **播放历史**：保留最近 60 条，可直接续播
- **应用内更新**：菜单 → 关于 → 检查更新，从 GitHub Releases 下载安装；内置国内镜像加速与自动回退，并校验 SHA-256
- **数据与诊断**：清理缓存、重新连接抖音、诊断日志开关

## 遥控器操作

| 按键 | 首页 / 列表 | 播放中 |
|------|-------------|--------|
| 上 / 下 | 移动焦点、切换视频 | 上一条 / 下一条 |
| 左 / 右 | 移动焦点 | 快退 / 快进 10 秒 |
| OK | 打开卡片 | 暂停 / 继续，呼出控制栏 |
| 长按 OK | 进入作者主页 | — |
| 返回 | 返回上一级 / 首页 | 退出播放 |
| 菜单键 | 打开设置菜单 | 打开设置菜单 |

设置菜单分四组：主菜单、播放设置、账号与登录、数据与诊断。

## 关于与更新

菜单 → 关于 可查看应用版本与作者（Wang），并检查更新。

检查更新和下载 APK 时会优先使用内置镜像（ghproxy、gh-proxy、ghfast 等），失败后自动切换下一个源，GitHub 官方地址作为最后兜底，因此国内网络也能完成更新。下载完成会校验 Release 提供的 SHA-256，然后交给系统安装器；首次使用需允许本应用「安装未知来源应用」。

## 手机投递与搜索

电视与手机连同一个 Wi-Fi 后：

1. 电视端打开搜索框或投递入口，会显示二维码和地址 `http://<电视IP>:8765/`
2. 手机扫码（或手动输入地址）打开页面
3. 输入关键词即可让电视搜索，粘贴分享链接则直接解析播放

这是纯局域网 HTTP 服务，不经过任何云端。8765 被占用时自动顺延到 8774。登录页的「手机导入 Cookie」使用 8078 端口，规则相同。

## 安装

1. 从 [Releases](https://github.com/WangMCweijia/DouTV/releases) 下载最新 APK
2. 复制到 U 盘，插入电视，用文件管理器安装
3. 允许「安装未知来源应用」

APK 为通用包（不含原生 .so），不区分 32/64 位。Fire TV 等设备提示 `Failed to parse` 时，先确认下载完整（比对 Release 页的 SHA-256），再确认设备允许安装第三方应用。

## 编译

环境要求：

- JDK 17
- Android SDK Platform 34、Build-Tools 34.0.0
- Gradle 使用仓库自带的 Wrapper，无需单独安装

Windows 可直接双击 `build.bat`，或手动执行：

```powershell
.\gradlew.bat :app:assembleRelease
```

产物：

```
app\build\outputs\apk\release\app-release.apk
```

Debug 包：

```powershell
.\gradlew.bat :app:assembleDebug
```

## 签名

仓库不包含 release 签名密钥。本地签名需要：

1. 把 keystore 放到 `keystore/douyin-tv-release.keystore`
2. 在 `local.properties` 中配置（该文件已被 gitignore）：

```properties
RELEASE_STORE_PASSWORD=你的store密码
RELEASE_KEY_PASSWORD=你的key密码
```

`app/build.gradle` 会优先读 `local.properties`，其次读同名环境变量。密钥缺失时自动回退 debug 签名，保证克隆下来即可编译。

## 自动构建与发布

工作流 [`.github/workflows/gradle-publish.yml`](.github/workflows/gradle-publish.yml) 使用 `workflow_dispatch` 手动触发，流程为：

1. 从 Secrets 还原 keystore
2. 版本号 patch +1、versionCode +1
3. 编译 release APK，校验签名并输出 SHA-256
4. 提交版本号变更、打 tag、创建 GitHub Release

需要在仓库 Secrets 中配置：

| Secret | 说明 |
|--------|------|
| `ANDROID_KEYSTORE_BASE64` | keystore 文件的 Base64 编码 |
| `RELEASE_STORE_PASSWORD` | keystore 密码 |
| `RELEASE_KEY_PASSWORD` | key 密码 |

未配置 keystore 时工作流会给出警告并回退 debug 签名。

## 项目结构

```
app/src/main/java/com/douyin/tv/
├── NativeFeedActivity.kt   主界面：卡片墙、播放器、菜单、投递接收
├── LoginActivity.kt        扫码登录、Cookie 导入
├── SplashActivity.kt       启动页
├── LanSearchServer.kt      手机搜索 / 投递页（8765）
├── LanCookieServer.kt      手机导入 Cookie 页（8078）
├── ShareResolver.kt        抖音分享链接解析
├── pump/                   隐藏 WebView 数据源与条目模型
├── ui/                     自绘组件（加载动画、图标）
└── utils/                  Cookie、封面加载
```

## 技术栈

- Kotlin 1.9
- 原生 Android View，纯代码构建，无 XML 布局
- AndroidX Media3 / ExoPlayer 1.2.1
- ZXing（二维码生成）
- Kotlin Coroutines
- minSdk 21（Android 5.0），targetSdk 34（Android 14）

## 常见问题

| 现象 | 处理 |
|------|------|
| 提示未登录 / 登录已失效 | 菜单键 → 账号与登录 → 扫码登录或导入 Cookie |
| 手机投递页打不开 | 确认手机与电视在同一 Wi-Fi、地址中的 IP 正确、路由器未开启 AP 隔离；端口 8765 被占用时会自动顺延 |
| 合集 / 短剧不连播 | 确认分享链接包含合集；菜单键 → 播放设置 → 打开「循环连播」 |
| 低配电视卡顿 | 使用「视频流」播放模式，关闭「默认最高画质」或手动降低画质 |
| 安装提示 Failed to parse | 重新下载并比对 SHA-256；确认设备允许安装第三方应用 |
| 检查更新提示网络异常 | 应用会依次尝试多个镜像；仍失败时确认电视可联网，或到 Releases 手动下载 |

## 许可

本项目仅供学习交流，不得用于商业用途。抖音及相关商标归北京字节跳动科技有限公司所有，本项目与抖音官方无关。
