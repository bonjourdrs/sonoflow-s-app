# 耳机控制（1MORE SonoFlow S / OPPO Enco Air4 Pro / realme Buds Air 5 Pro）

从零实现的独立 Android 蓝牙耳机控制 App，不依赖官方 App、无需联网。
最初为 1MORE SonoFlow S（型号 HC905S）开发，v1.5.0 起在同一个 App 内新增 OPPO Enco Air4 Pro（HeyMelody 协议）支持，v1.5.1 起会自动识别手机当前使用的耳机并切换控制通道，v1.6.0 起新增 realme Buds Air 5 Pro（产品 ID `061C12`，HeyMelody / realme Link 协议）；包名保持 `com.doubao.sonoflow.app`，可直接覆盖升级旧版。
界面沿用「麦当劳薯条」红黄主题，并跟随系统明暗切换。

## 支持范围与下载

- **1MORE SonoFlow S（HC905S）**：已按 1MORE 官方 App 2.4.6 协议实现，并在 Android 16（ColorOS 16）真机验证。
- **OPPO Enco Air4 Pro**：按公开的 HeyMelody / OPPO 耳机协议研究资料实现，**尚未在真机耳机上验证**（详见「已知限制」）。代码同时内置了 Enco X3 / X4 / Free4 / Air3 Pro 的型号名映射与通用 HeyMelody 流程，但同样未经真机验证。
- **realme Buds Air 5 Pro（`061C12`）**：按 realme Link / QuickBuds 公开机型资料与 realme 系列实测协议实现，**尚未在真机耳机上验证**。使用 realme 专属降噪位图（关 0 / 通透 1 / 轻度 2 / 深度 3 / 中度 4 / 智能 5），主「降噪」按钮默认下发深度档；支持三电量、LDAC（功能开关 `18`）、空间音效（旧版开关 `1B`）、游戏模式（`06`）、双设备（`11`）、佩戴检测（`04`）、查找耳机（`0400`）、触控表（`0108` / `0401`）和音效预设读取（`0122` / `010F` / `0406`）。
- 其他品牌或型号未做适配，无法保证可用。
- 最新 APK 见 [GitHub Releases](https://github.com/bonjourdrs/sonoflow-s-app/releases)，每次更新会同步上传最新 APK。

## 功能

### 通用

| 模块 | 说明 |
| --- | --- |
| 设备自动识别 | 自动读取手机当前已连接音频（A2DP/HEADSET）的耳机，并在 1MORE / OPPO / realme 之间自动切换控制通道；监听系统蓝牙音频连接、断开与媒体输出切换广播，切换耳机或耳机重新连上手机后无需手动进设备页点选。首次使用没有历史记录时，若仅有一副受支持的已配对耳机会直接自动连接；设备页按设备名或已保存记录自动匹配协议，并标记「已连接手机」的设备 |
| 自动重连 | 全新打开 App、耳机重新连接手机或手机音频切换到另一副受支持耳机时自动接管；在界面/通知里手动断开后，本次后台服务存活期间保持断开并在主页提示，直到用户再次主动连接，重启 App/服务后恢复自动接管；自动连接刚建立即被断开时冷却约 30 秒再自动试一次，避免反复弹提示 |
| 自动退出 | 连续 5 分钟未连接耳机时自动关闭 App 并停止后台服务；重新连接后计时清零 |
| 连接信息 | 设备名、型号、MAC、固件版本、连接状态、电量、当前降噪/连接模式/音效、调试日志（十六进制收发记录） |
| 桌面小组件 | 2×1 迷你卡片：显示型号、电量与降噪 / 通透 / 关闭三档，桌面直接点按控制 |
| 快捷设置磁贴 | 降噪三态循环、空间音效开关（控制中心编辑后添加）；耳机不支持空间音效时磁贴显示「不支持」 |
| 后台常驻通知 | 前台服务保持 SPP 控制通道，通知栏显示型号、电量与当前模式，带切换降噪 / 空间音效（若支持）/ 停止后台操作 |
| 界面与图标 | 红盒薯条自适应桌面图标（含单色层，支持 Android 13+ 主题图标）、2×1 卡片、磁贴与通知统一风格（粉丝向非官方主题，与麦当劳品牌方无关） |

### 1MORE SonoFlow S

| 模块 | 说明 |
| --- | --- |
| 电量 | 单电量显示（与官方一致按 10 取整）、每 20 秒自动刷新 |
| 降噪模式 | 降噪 / 通透 / 关闭 三档（`005E` / `005F`） |
| 空间音效 | 开关（`0082` / `0083`），与 LDAC 互斥，App 内直接拦截提示 |
| LDAC | 开关（`006B=2` / 关 `0`），读取 `006C` |
| 游戏模式 | 开关（`006B=1` / 关 `0`） |
| 风格音效 | 12 个预设（`0069` 0..11，读取 `006A`）+ 自定义音效（`0C`） |
| 自定义音效 | 10 段均衡器，±3 dB，步进 0.05 dB（`0053` 写 / `0054` 读），频点与 Q 值取自官方 2.4.6 |
| 双设备连接 | 开关（`0076` / `0077`） |
| 按键指引 | 电源键 / 降噪键 / 音量键 / 清除配对说明 |

### OPPO Enco Air4 Pro / realme Buds Air 5 Pro（HeyMelody 协议）

| 模块 | 说明 |
| --- | --- |
| 电量 | 左耳 / 右耳 / 充电盒三格电量（`0106`，推送 `0204` 事件 1） |
| 降噪模式 | 降噪 / 通透 / 关闭 三档 + 降噪子档（`010C` / `0404`）。OPPO Air4 Pro 位图：关闭 0/3、普通降噪 1、通透 2/8、深度 4、中度 5、轻度 6、智能 7；realme Air 5 Pro 位图：关闭 0、通透 1、轻度 2、深度 3、中度 4、智能 5（没有独立普通降噪位，主「降噪」发深度档） |
| 个性化降噪 | 功能开关 `0C`；仅当耳机在 `010D` 中报告支持时显示开关（`0403` 设置）；Air5 Pro 公开机型数据未列出该开关，因此默认隐藏 |
| 佩戴检测 | 功能开关 `04`（自动播放/暂停）；仅当耳机报告支持时显示（`0403` 设置） |
| 空间音效 | 优先现代命令 `012A` 查询、`0422` 设置（关 / 固定 / 头部跟踪），主页进入独立模式选择页；耳机只报告旧版功能 `1B` 时回退 `0403` 开关（realme Air 5 Pro 走旧版开关） |
| 查找耳机 | `0400` 开始/停止让耳机播放提示音（约 50 秒后自动停止；断开连接时复位） |
| 耳机操控 | `0108` 读取触摸表（失败时按公开实现回退 `02 03 01` 重试一次），`0401` 改写单条手势；界面按左/右/双耳分组，点击手势弹出该机型可选功能列表（Air4 Pro 与 realme Air 5 Pro 均按公开机型目录的触摸掩码生成） |
| 高清音频 | 功能开关 `18`（`010D` 读取 / `0403` 设置）；OPPO 显示「Hi-Res 模式」，realme 显示「LDAC」 |
| 游戏 / 低延迟 | 功能开关 `06`（另有型号用 `28` 作为主开关） |
| 音效 | 读取内置 EQ 列表（`0122`）与当前预设（`010F`），切换（`0406`）；OPPO 标题为「Enco Master 调音」，realme 标题为「音效」；两者均无自定义 EQ |
| 双设备连接 | 开关 `11`；读取并显示耳机当前已连接设备列表（`0112` 与推送） |
| 连接信息 | 型号（`0103` 产品 ID 映射，Air4 Pro 为 `067C10`，realme Air 5 Pro 为 `061C12`）、固件版本（`0105`） |

## 架构：通用能力与机型专属功能管理

v1.5.0 重构后，协议差异与界面渲染分离，避免在前端继续堆叠 `if (OPPO)` 分支：

- **`HeadsetSelector.java`（新增）**：纯 Java 的耳机自动识别/选择策略，按「当前音频设备 > 上次连接且仍配对设备 > 唯一受支持配对设备」选择，且按名称排除 OPPO / realme 手表、手机、平板（含 Pad Air）等非耳机设备。
- **`DeviceProfile.java`**：唯一的设备能力配置中心。按 1MORE / HeyMelody 生成统一的 `Features`，包含电量展示样式、降噪子档、空间模式、高清音频类型与名称（OPPO 为 Hi-Res、realme 为 LDAC）、音效风格与标题、双设备与设备列表、耳机操控、查找耳机、个性化降噪、佩戴检测、按键指引以及产品图（OPPO / realme 各自使用官方产品图）。机型私有的触摸操控支持掩码与可选功能列表也集中在此。
- **`HeyMelodyProtocol.java` 的 `AncLayout`**：把同一套语义降噪状态与不同机型差异化的 `0404` 位图编号解耦；OPPO Air4 Pro 与 realme 系列各有一套布局，解析回读、推送与发送时统一走当前机型的布局。
- **状态 JSON 的 `features` 字段**：控制器每次推送状态都附带能力集合（例如 `features.spatial = {supported, modes}`、`features.audioQuality = {supported, type, label, conflictsWithSpatial}`、`features.equalizer = {presets, style, label, custom}`）。小组件、磁贴、通知、WebView 统一读取能力，而不是按协议平台判断。
- **通用控制入口**：`setListenMode`、`setAncLevel`、`setSpatialMode`、`setGameMode`、`setHighQualityAudio`（1MORE / realme 映射为 LDAC，OPPO 映射为 Hi-Res 模式）、`setPreset`、`setDualDevice`、`setFindEarbuds`、`setGesture` 等为跨机型统一接口；协议专属逻辑封装在 `SonoController` 内部，不再暴露给前端。
- **前端 `app.js`**：完全移除 `isHm()` 平台分支，所有页面、行显隐、开关可用性、当前值均根据 `state.features` 渲染；协议差异只保留在后端 `DeviceProfile` 与控制器协议方法中。
- **可测试性**：`DeviceProfile` 不依赖 Android/org.json，可被纯 JVM 的 `DeviceProfileCheck` 直接验证；`HeyMelodyProtocolCheck` 覆盖新增手势、查找、个性化降噪、佩戴检测帧与修复项。

## 协议依据

### 1MORE SonoFlow S

- 1MORE 官方 App 2.4.6（`com.onemore.connect`）反编译：
  - 帧格式 `11 01 | cmd(2) | len(2) | seq(2) | xor(2) | payload`，与 `CmdKt.makeData` 一致。
  - SonoFlow S 的自定义 EQ 配置（`CustomSoundActivity.getEqBandConfig` 的 `1MORE SonoFlow S` 分支）：
    10 段、gainBValue=1200（raw = 1200 + 界面值×5，0 dB = 1500）、非 protocol gain（q 为 legacy 固定表）。
  - 频点 `68/288/682/1600/2000/3560/4800/7192/9300/13236`，Q `60/70/80/90/100/140/150/200/220/200`。
  - 写 EQ 负载 10×7 字节：`01 | gain(2) | hz(2) | q(2)`，共 70 字节（0x46）。
- PairFree `docs/1more/PROTOCOL.md`：SPP UUID `00001101-0000-1000-8000-00805F9B34FB`、连接三次尝试（secure → insecure → 反射 channel 1）、拆帧容错（XOR 正确或 `01 00/01` 头且命令已知，跳过 FE 13 字节帧）。

### OPPO Enco Air4 Pro / HeyMelody

以下资料仅用于核对协议事实，本项目用 Java 独立重写，未复制其源码（多数参考项目为 AGPL/GPL 或其他开源许可）：

- `kunialagra/OtoControl`（`src/drivers/heymelody/`）
- `GreenTeodoro839/OPPOEarPhoneForHyperOS`
- `swift-lee/heymelody-windows`（Air4 Pro 控制文档与测试）
- `ncr/omarchy-headphones`、`noctalia-dev/community-plugins`（`oppo_ctl.py`）、`NobleS205/vivotwscontrollerforwin11`、`hakimifr/realme-buds`

要点：SPP 优先官方服务 UUID `0000079A-D102-11E1-9B23-00025B00A5A5`，失败后依次尝试反射通道 15、标准 SPP（secure / insecure）；帧格式 `AA | varint(bodyLen) | body`，应答命令号为请求 `| 0x8000`；支持 1~2 字节变长长度、分片重组以及按外层长度容错固件错报的 `payLen`。

### realme Buds Air 5 Pro / realme Link

- `hakimifr/realme-buds`：`docs/PROTOCOL.md`（realme Link 5.8.811.2814 反编译与 Air7 Pro 实测记录整理）与内置机型档案 `realme-buds-air-5-pro.json`（产品 ID `061C12`、降噪位图、功能开关、触控选项与 EQ 预设）。
- `spizganed/QuickBuds`：realme Link / HeyMelody 机型数据（经 `realme-buds` 机型档案转引）。
- `noctalia-dev/community-plugins` 的 `oppo_ctl.py`、`Realme-TWS-Mac-Controller`：realme 噪声控制位图 `off=01 / transparency=02 / mild=04 / max=08 / moderate=10 / smart=20` 的交叉印证；Air5 Pro 机型数据以 `061C12` 专属档案为准。
- `kunialagra/OtoControl`：产品 ID 映射与 realme 官方产品图（`https://iot-heythings-in.heytapimg.com/product-pic/960pic20230516092948617933.png`）来源。

要点：realme 与 OPPO 共用 HeyMelody / realme Link 的 `AA` 帧格式、SPP 服务 UUID 与命令号，但降噪位图编号不同（由 `AncLayout` 分支处理）；功能开关按耳机在 `010D` 的实际报告显示，不硬编码假设。以上协议实现同样仅通过纯 JVM 自检，尚未在 realme Buds Air 5 Pro 真机上验证。

## 构建

无需 Gradle / Android Studio，脚本使用 `aapt2 + javac + d8 + zipalign + apksigner`：

```bash
./build.sh
# 输出 HeadsetControl-v1.6.0.apk（若不存在 keystore 会自动生成 sonoflow.keystore）
```

运行前需设置 `JDK17`（或 `JAVA_HOME`）指向 JDK 17，以及 `ANDROID_SDK`（或 `ANDROID_HOME`）指向 Android SDK；可选 `ANDROID_PLATFORM`（默认 android-33）、`BUILD_TOOLS_VERSION`（默认 33.0.2）。

协议自检（纯 JVM，无需 Android）：

```bash
mkdir -p build/test-out
$JDK17/bin/javac -d build/test-out \
  src/com/doubao/sonoflow/app/OneMoreProtocol.java \
  src/com/doubao/sonoflow/app/HeyMelodyProtocol.java \
  src/com/doubao/sonoflow/app/DeviceProfile.java \
  src/com/doubao/sonoflow/app/HeadsetSelector.java \
  test/com/doubao/sonoflow/app/ProtocolCheck.java \
  test/com/doubao/sonoflow/app/FrameParserCheck.java \
  test/com/doubao/sonoflow/app/HeyMelodyProtocolCheck.java \
  test/com/doubao/sonoflow/app/DeviceProfileCheck.java \
  test/com/doubao/sonoflow/app/HeadsetSelectorCheck.java
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.ProtocolCheck
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.FrameParserCheck
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.HeyMelodyProtocolCheck
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.DeviceProfileCheck
$JDK17/bin/java -cp build/test-out com.doubao.sonoflow.app.HeadsetSelectorCheck
```

## 使用说明

1. 安装 APK，授予「附近的设备」权限（Android 11 及以下为位置权限）。
2. 耳机先在系统蓝牙中配对并连接手机，再打开 App：会自动识别手机当前音频耳机并连接控制通道；没有历史记录且只有一副受支持耳机时也会直接自动连接。若有多副耳机同时配对且都未连接手机，才需要在「选择设备」页点选一次，之后切换耳机或重新连接都会自动接管。
3. 连接成功后自动进入主页，界面按耳机型号显示对应控件（三电量 / 降噪子档 / 高清音频 / 音效等只在 HeyMelody 耳机连接时出现，其中 OPPO 显示 Hi-Res 与「Enco Master 调音」，realme 显示 LDAC 与「音效」；佩戴检测、个性化降噪、游戏模式等按耳机实际报告的开关显示）。
4. 权限说明：仅申请蓝牙相关权限、Android 13+ 通知权限、前台服务权限及（Android 11 及以下的）定位权限；**不申请 INTERNET 权限**，无任何网络访问。若误点拒绝蓝牙权限，弹窗可一键跳转到应用设置页重新开启。
5. 后台控制：打开 App 后会自动启动前台服务并保持耳机控制连接，顶部通知显示电量和当前模式。App 退到后台/桌面也能用卡片和磁贴控制；在通知里点「停止后台」会断开连接并退出前台服务。
6. 桌面小组件：桌面长按空白 → 卡片/卡片中心 → 搜索「耳机控制」，添加 2×1 迷你卡片；点具体按钮直接切换降噪 / 通透 / 关闭，点卡片空白处打开 App。
7. 快捷设置磁贴：控制中心编辑 → 添加「降噪模式 / 空间音效」。降噪磁贴按 降噪 → 通透 → 关闭 循环；磁贴不要求 App 已在前台。
8. 连续 5 分钟未连接耳机，App 会自动退出并停止后台服务；重新连接后重新计时。
9. 降噪 / 通透 / 关闭切换点击后在界面立即高亮，再等耳机确认；连续快速切换会合并队列、插队优先下发并跳过排队中的延迟回读，只保留最新一次模式；耳机拒绝、超时或连接断开时回滚到最后一次确认值并回读设备真实状态。其他开关类控制指令仍在耳机确认后才更新界面状态。

## 已知限制

- **OPPO Enco Air4 Pro 支持尚未真机验证**：当前开发环境没有 Android 手机与 OPPO 耳机，协议流程仅依据公开资料实现并通过合成负载的纯 JVM 单元测试与模拟界面检查。以下环节均需真机确认：RFCOMM 建连顺序、ANC 子档、个性化降噪（`0C`）、佩戴检测（`04`）、空间音效（`012A/0422` 或旧版 `1B` 回退，以及部分资料提到的 `041E` DSP 主开关）、Hi-Res 与游戏模式开关、双设备设备列表、查找耳机（`0400`）、耳机操控（`0108/0401` 及 Air4 Pro 触摸掩码）、推送事件格式。若真机异常，请在「连接信息 → 调试日志」查看收发十六进制并反馈。
- **realme Buds Air 5 Pro 支持尚未真机验证**：机型数据来自 realme Link / QuickBuds 公开档案（`061C12`），降噪位图布局在 realme 系列（Air7 Pro / T500 Pro 等）上有实测交叉印证，但 Air5 Pro 本身尚未在真机验证。需真机确认：RFCOMM 建连、realme 降噪位图与回读（关 0 / 通透 1 / 轻度 2 / 深度 3 / 中度 4 / 智能 5）、LDAC（`18`）、空间音效（`1B` 旧版开关）、游戏模式（`06`）、双设备（`11` / `0112`）、佩戴检测（`04`）、查找（`0400`）、触控表（`0108` / `0401`）与音效预设列表（`0122` / `010F` / `0406`）；Air5 Pro 的公开档案未列出个性化降噪（`0C`），若真机在 `010D` 中报告则界面会自动显示对应开关。
- **OPPO / realme 官方 App 部分功能未实现**：为保持完全离线且避免依赖官方云端/账号，贴合度检测、个性化主题、固件升级、实验室功能、AI 翻译、realme 动态低音 / Golden Sound / 自定义 EQ 等未纳入；耳机是否支持某个开关由设备在 `010D` 中实际报告为准，未报告的能力不会在界面显示。
- 1MORE SonoFlow S 已在 Android 16（ColorOS 16）真机验证：连接、电量、降噪/通透切换、空间音效、风格音效、EQ 读取、桌面 2×1 卡片、降噪磁贴与通知动作。
- LDAC 需要在系统蓝牙设置中同时开启 LDAC 编码；App 只负责向耳机发送 `006B=2` 通知耳机切换。切换连接模式时耳机会重启蓝牙链路并短暂断连，属耳机硬件行为，恢复后 App 会自动重连。
- v1.5.1 的自动识别/自动切换使用 Android 公开的 A2DP/HEADSET 已连接设备查询、蓝牙音频/ACL 连接与断开广播，以及系统 A2DP 媒体输出切换广播（非公开 SDK 常量，动态注册监听）；Android 13+ 使用 `RECEIVER_EXPORTED` 注册才能收到蓝牙系统服务发出的高权限广播。已通过纯 JVM 选择策略自检与编译检查，但尚未在真实手机（尤其 ColorOS 双连接切换）上完成实测。若系统限制后台广播或未上报耳机音频连接状态，首次仍可能需要在设备页点选一次，之后打开 App 会按已保存设备自动连接。降噪乐观更新、插队与连续点击合并只改变了本地状态提交和任务排队时机，仍需真机确认与 OPPO / realme 耳机固件应答时序一致。
- ColorOS 的卡片中心预览可能只显示应用图标，实际添加到桌面后为正常卡片；如系统省电策略限制后台，请将本应用电池策略设为「允许后台高耗电」并锁定最近任务。
- 桌面卡片/磁贴/通知依赖前台服务，通知栏会有一条低优先级常驻通知（Android 13+ 需允许通知权限）；停止后台后点击卡片或磁贴会自动重新拉起服务，不需要 App 界面保持运行。
- 按键指引仅适用于 1MORE SonoFlow 系列；OPPO / realme 耳机不显示该页面。
- 以 `0xFE` 开头的 13 字节帧目前按 PairFree 文档固定跳过；若真机抓日志发现长度不同需调整（见「调试日志」）。
- 签名 keystore（`sonoflow.keystore`）与默认口令写在 `build.sh`，仅供个人自用；如需正式分发请改用环境变量 `SONO_KEYSTORE_PASS` 提供独立密钥。
- 非官方 App，仅供个人使用；与 1MORE、OPPO、一加、realme 等相关品牌方均无关联。

## 目录结构

```
AndroidManifest.xml
build.sh
res/                        图标、卡片布局（widget_sono_mini.xml）、卡片配置（xml/）与字符串资源
src/com/doubao/sonoflow/app/
  OneMoreProtocol.java      1MORE 帧编解码、命令码、EQ 频段与负载、拆帧器
  HeyMelodyProtocol.java    OPPO / realme / HeyMelody 帧编解码、命令码、电量/ANC/EQ/设备列表解析、机型降噪布局与型号映射
  SonoController.java       蓝牙 SPP 连接、双协议任务队列、状态机
  SonoService.java          前台服务：持有控制器，维护通知/卡片/磁贴状态并分发快捷动作
  SonoStateCache.java       小组件/磁贴共享的状态快照
  SonoWidgetProvider.java   2×1 迷你桌面卡片渲染基类，SonoWidgetMiniProvider 为注册子类
  ListenTileService.java / SpatialTileService.java  快捷设置磁贴（降噪三态 / 空间音效）
  SonoBridge.java           WebView JS 桥
  MainActivity.java         Activity 宿主、权限流程、服务绑定、返回键
assets/public/
  index.html / style.css / app.js   本地前端界面（按设备型号动态渲染）
  img/headphones.png        1MORE 官方产品图（取自 1more.com 公开资源）
  img/enco_air4_pro.png     OPPO Enco Air4 Pro 官方产品图（取自 hey tap 公开资源）
  img/realme_buds_air5_pro.png  realme Buds Air 5 Pro 官方产品图（取自 realme / heytap 公开资源）
test/com/doubao/sonoflow/app/
  ProtocolCheck.java            1MORE 协议自检
  FrameParserCheck.java         1MORE 拆帧自检
  HeyMelodyProtocolCheck.java   OPPO / HeyMelody 协议自检
  DeviceProfileCheck.java       通用/机型专属能力与操控选项自检
```
