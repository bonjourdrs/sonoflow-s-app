# SonoFlow S 独立控制 App（路线 B）

从零实现的 1MORE SonoFlow S（型号 HC905S）Android 控制 App，不依赖 1MORE 官方 App、无需联网。
界面参考官方 1MORE App 设备主页，功能对齐官方 App 与 PairFree（路线 A）的 SonoFlow S 能力。

## 支持范围与下载

- **目前仅支持 1MORE SonoFlow S（型号 HC905S）这一款耳机。** 其他耳机型号的蓝牙控制协议和指令不同，本项目未做适配，无法保证可用；如有需要，请自行借助 AI 进行二次开发与适配（本项目源码和协议实现仅供参考）。
- 最新 APK 见 [GitHub Releases](https://github.com/bonjourdrs/sonoflow-s-app/releases)，每次更新会同步上传最新 APK。

## 功能

| 模块 | 说明 |
| --- | --- |
| 电量 | 显示当前电量（与官方一致按 10 取整）、每 20 秒自动刷新 |
| 降噪模式 | 降噪 / 通透 / 关闭 三档分段切换（命令 `005E` / `005F`） |
| 空间音效 | 开关（`0082` / `0083`），与 LDAC 互斥，App 内直接拦截提示 |
| LDAC | 开关（`006B=2` / 关 `0`），读取 `006C` |
| 游戏模式 | 开关（`006B=1` / 关 `0`） |
| 风格音效 | 12 个预设（`0069` 0..11，读取 `006A`）+ 自定义音效（`0C`） |
| 自定义音效 | 10 段均衡器，±3 dB，步进 0.05 dB（`0053` 写 / `0054` 读），频点与 Q 值取自官方 2.4.6 |
| 双设备连接 | 开关（`0076` / `0077`） |
| 按键指引 | 电源键 / 降噪键 / 音量键 / 清除配对说明 |
| 连接信息 | 设备名、MAC、固件版本、连接状态、各项当前值、调试日志 |
| 桌面小组件 | 2×1 迷你卡片：只显示电量与降噪 / 通透 / 关闭三档，桌面直接点按控制 |
| 快捷设置磁贴 | 降噪三态循环（图标+标签显示当前状态）、空间音效开关两个磁贴（控制中心编辑后添加） |
| 后台常驻通知 | 前台服务保持 SPP 控制通道，通知栏显示电量与当前模式，带切换降噪/空间音效/停止后台操作 |
| 自动退出 | 连续 5 分钟未连接耳机时自动关闭 App 并停止后台服务；重新连接后计时清零 |
| 界面与图标 | 「麦当劳薯条」主题：红盒薯条自适应桌面图标（含单色层，支持 Android 13+ 主题图标），红 / 金黄配色并跟随系统明暗，App、2×1 迷你卡片、磁贴与通知统一风格（粉丝向非官方主题，与麦当劳品牌方无关） |

## 协议依据

- 1MORE 官方 App 2.4.6（`com.onemore.connect`）反编译：
  - 帧格式 `11 01 | cmd(2) | len(2) | seq(2) | xor(2) | payload`，与 `CmdKt.makeData` 一致。
  - SonoFlow S 的自定义 EQ 配置（`CustomSoundActivity.getEqBandConfig` 的 `1MORE SonoFlow S` 分支）：
    10 段、gainBValue=1200（raw = 1200 + 界面值×5，0 dB = 1500）、非 protocol gain（q 为 legacy 固定表）。
  - 频点 `68/288/682/1600/2000/3560/4800/7192/9300/13236`，Q `60/70/80/90/100/140/150/200/220/200`。
  - 写 EQ 负载 10×7 字节：`01 | gain(2) | hz(2) | q(2)`，共 70 字节（0x46）。
- PairFree `docs/1more/PROTOCOL.md`：SPP UUID `00001101-0000-1000-8000-00805F9B34FB`、连接三次尝试（secure → insecure → 反射 channel 1）、拆帧容错（XOR 正确或 `01 00/01` 头且命令已知，跳过 FE 13 字节帧）。

## 构建

无需 Gradle / Android Studio，脚本使用 `aapt2 + javac + d8 + zipalign + apksigner`：

```bash
./build.sh
# 输出 SonoFlowS-v1.4.0.apk（若不存在 keystore 会自动生成 sonoflow.keystore）
```

运行前需设置 `JDK17`（或 `JAVA_HOME`）指向 JDK 17，以及 `ANDROID_SDK`（或 `ANDROID_HOME`）指向 Android SDK；可选 `ANDROID_PLATFORM`（默认 android-33）、`BUILD_TOOLS_VERSION`（默认 33.0.2）。

协议自检（纯 JVM，无需 Android）：

```bash
mkdir -p build/test-out
$JDK17/bin/javac -d build/test-out src/com/doubao/sonoflow/app/OneMoreProtocol.java test/com/doubao/sonoflow/app/ProtocolCheck.java
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.ProtocolCheck
```

## 使用说明

1. 安装 APK，授予「附近的设备」权限（Android 11 及以下为位置权限）。
2. 首次使用：在「选择设备」页搜索并点选 `1MORE SonoFlow S`，未配对时会在系统弹窗里确认配对，配对成功后自动连接；也可先到系统蓝牙里配对再回来点选。
3. 连接成功会自动进入主页，可控制降噪、空间音效、LDAC、游戏模式、风格音效、双设备连接。
4. 权限说明：仅申请蓝牙相关权限、Android 13+ 通知权限、前台服务权限及（Android 11 及以下的）定位权限；**不申请 INTERNET 权限**，无任何网络访问。若误点拒绝蓝牙权限，弹窗可一键跳转到应用设置页重新开启；通知权限被拒时后台卡片仍可用，但通知栏不显示状态与控制。
5. 后台控制：打开 App 后会自动启动前台服务并保持耳机控制连接，顶部通知显示电量和当前模式。App 退到后台/桌面也能用卡片和磁贴控制；在通知里点「停止后台」会断开连接并退出前台服务（之后点桌面卡片会重新拉起并连接）。
6. 桌面小组件：桌面长按空白 → 卡片/卡片中心 → 搜索「SonoFlow S」，添加 2×1 迷你卡片到桌面；卡片只显示电量与降噪 / 通透 / 关闭三档，点具体按钮直接切换，点卡片空白处打开 App。未连接时点任意按钮会先尝试连接已保存的耳机，连接完成并回读状态后自动执行刚才的操作。
7. 快捷设置磁贴：控制中心编辑 → 添加「SonoFlow 降噪 / 空间音效」。降噪磁贴每次点击按 降噪 → 通透 → 关闭 → 降噪 循环，图标和标签同步显示当前状态；磁贴不要求 App 已在前台或服务已运行，点击会拉起前台服务（不会弹出 App 界面）并在需要时自动重连耳机后执行。空间音效与 LDAC 互斥的拦截同样生效（LDAC 开启时点空间音效会提示先关 LDAC）。
8. 链路意外断开（超距/关机/蓝牙抖动）时 App 会提示并在 1.5 秒后自动重连一次；若连接后 3 秒内被立即断开则视为通道被占用，不自动重连；手动断开不会自动重连。耳机因切换 LDAC/游戏模式重启蓝牙后，ACL 链路恢复时也会自动重建控制通道。
9. 所有控制指令均在耳机确认（ack=1）后才更新界面状态；耳机拒绝或无响应时界面保持原值并自动回读设备真实状态。

## 已知限制

- 已在 Android 16（ColorOS 16）+ 1MORE SonoFlow S 真机验证：连接、电量、降噪/通透切换、空间音效、风格音效、EQ 读取、桌面 2×1 卡片、降噪磁贴与通知动作；其余功能如遇异常可在「连接信息 → 调试日志」查看收发的十六进制帧反馈。
- LDAC 需要在系统蓝牙设置中同时开启 LDAC 编码；App 只负责向耳机发送 `006B=2` 通知耳机切换。切换连接模式时耳机会重启蓝牙链路并短暂断连，属耳机硬件行为，恢复后 App 会自动重连。
- ColorOS 的卡片中心预览可能只显示应用图标，实际添加到桌面后为正常卡片；如系统省电策略限制后台，请将本应用电池策略设为「允许后台高耗电」并锁定最近任务。
- 桌面卡片/磁贴/通知依赖前台服务，通知栏会有一条低优先级常驻通知（Android 13+ 需允许通知权限）；停止后台后点击卡片或磁贴会自动重新拉起服务，不需要 App 界面保持运行。
- 按键指引参考 SonoFlow 系列用户指南，具体以随机说明书为准。
- 以 `0xFE` 开头的 13 字节帧目前按 PairFree 文档固定跳过；若真机抓日志发现长度不同需调整（见「调试日志」）。
- 签名 keystore（`sonoflow.keystore`）与默认口令写在 `build.sh`，仅供个人自用；如需正式分发请改用环境变量 `SONO_KEYSTORE_PASS` 提供独立密钥。
- 非官方 App，仅供个人使用；1MORE 是万魔声学旗下品牌，本工程与其无关联。

## 目录结构

```
AndroidManifest.xml
build.sh
res/                        图标、卡片布局（widget_sono_mini.xml）、卡片配置（xml/）与字符串资源
src/com/doubao/sonoflow/app/
  OneMoreProtocol.java      帧编解码、命令码、EQ 频段与负载、拆帧器
  SonoController.java       蓝牙 SPP 连接、任务队列、状态机
  SonoService.java          前台服务：持有控制器，维护通知/卡片/磁贴状态并分发快捷动作
  SonoStateCache.java       小组件/磁贴共享的状态快照
  SonoWidgetProvider.java   2×1 迷你桌面卡片渲染基类，SonoWidgetMiniProvider 为注册子类
  ListenTileService.java / SpatialTileService.java  快捷设置磁贴（降噪三态 / 空间音效）
  SonoBridge.java           WebView JS 桥
  MainActivity.java         Activity 宿主、权限流程、服务绑定、返回键
assets/public/
  index.html / style.css / app.js   本地前端界面
  img/headphones.png        官方产品图（取自 1more.com 公开资源）
test/com/doubao/sonoflow/app/ProtocolCheck.java   协议自检
test/com/doubao/sonoflow/app/FrameParserCheck.java 拆帧自检
```