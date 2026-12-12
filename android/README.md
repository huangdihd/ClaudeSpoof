<p align="center">
  <img src="../art/logo.png" width="160" alt="ClaudeSpoof logo" />
</p>

# ClaudeSpoof — Claude 安卓端时区 / 语言伪装模块

基于 Claude **1.261104.19**（versionCode 26110419）逆向分析编写的 LSPosed 模块，
让 Claude 进程内所有"读系统时区 / 语言"的调用返回你设定的值。
**v1.1 起带设置界面，时区 / 语言 / 开关在模块 App 里直接改，保存后约 5 秒生效。**
**v1.4 起设置界面改用 Material 3（Material You，Android 12+ 动态取色）。**

## 使用

1. 编译安装本模块（构建方法见下文），桌面会出现 **ClaudeSpoof** 图标。
2. 在 LSPosed 中启用模块，**作用域只勾选 Claude**（manifest 已声明 scope）。
3. 对 Claude **强行停止**后重新打开（首次加载模块必须重启进程）。
4. 打开 ClaudeSpoof，设置：
   - **时区**：IANA 时区 ID，如 `America/New_York`（建议与代理出口一致）
   - **语言**：BCP-47 标签，如 `en-US`
   - **运营商**：预设一键填充（Verizon / T-Mobile / AT&T / DoCoMo / SoftBank），
     国家码、运营商名、MCC/MNC 均可自定义（v1.5 起）
   - **启用伪装**：总开关，关闭后 Claude 读到真实系统值
5. 保存后约 5 秒内自动生效，一般无需重启 Claude；未生效就强杀重开。

## 验证

- LSPosed 日志出现：`ClaudeSpoof: active in process ... tz=... lang=...`
- 抓包对比发消息请求体：`sender_timezone` 应变成设定的时区。
- 模块只对 Claude 进程生效，不影响系统和其他 App。

## Claude 更新后还能用吗？

**大概率能，无需跟进版本。** 模块 hook 的全部是 Android **系统 API**
（`java.util.TimeZone`、`java.time.ZoneId`、`Locale`、`LocaleList`、
`Configuration`、`android.icu`、`SystemProperties`），**不依赖 Claude 的
混淆类名、内部类结构或网络字段名**。只要 Claude 还通过标准 API 读时区/语言，
换版本、换混淆名、改 `sender_timezone` 字段名都不影响本模块。

可能失效的情形（届时需要升级模块思路）：

- 官方改为 **native 层**直接读取（C/C++ 调 ICU/libc，Java hook 够不到）；
- 官方改为**服务器侧**根据 IP 等推断时区，不再信任本地上报；
- 官方加入 Xposed/hook 检测并拒绝运行。

验证方法不变：更新后看 LSPosed 日志是否有 `active` 行，抓包看 `sender_timezone`。

## 逆向结论（v1.0 分析依据）

| 用途 | 代码位置（混淆名） | 实际调用 |
| --- | --- | --- |
| 时区 ID（getCurrentTimezoneId） | `defpackage.ts0.g()` | `java.util.TimeZone.getDefault().getID()` |
| 时区偏移（分钟） | `defpackage.ts0.c()` | `TimeZone.getDefault().getOffset(now)` |
| kotlinx 时区对象 | `defpackage.neg` 接口默认方法 | `java.time.ZoneId.systemDefault()` |
| 语言 | `ClaudeApplication`、各 Service 等 | `Locale.getDefault()` / `LocaleList.getDefault()` |

上报字段：

- 聊天发送请求 `com.anthropic.claude.sessions.types.SendChannelMessageRequest` → **`sender_timezone`**
- 语音会话 `com.anthropic.voice.internal.conversation.fb` → `timezone`
- Segment 分析埋点（`defpackage.gs0`）→ `time_zone`、`device_locale`
- HTTP 请求头 `Accept-Language`（由 Locale 派生）

大量 `ZoneId.systemDefault()` 调用点是 kotlinx-datetime 的
`TimeZone.currentSystemDefault()` 被 R8 内联的结果，不存在统一业务入口，
所以模块选择 hook 系统 API——一次覆盖全部路径，也天然抗版本更新。

## 配置传递实现

设置界面写 `SharedPreferences("config")`，Claude 进程内通过
`XSharedPreferences` 读取（LSPosed 支持跨进程读取）。每次被 hook 调用前
检查缓存，超过 3 秒才 `reload()`，开销可忽略；读取失败沿用上一次值，
从未保存过则用 `SpoofConfig` 里的兜底默认值。

v1.2 起读取改为**双通道**：`XSharedPreferences` 与 `ContentProvider`
（`content://com.arin.claudespoof.config/config`）互备，任一通道成功即采用。

## 运营商 / SIM 伪装（v1.5 起）

依据对 Claude **1.261109.19** 的静态分析（第三方 AI 逆向结论，SHA-256
`e4003806…d63510b`），Claude 会读取并上传以下运营商元数据，本模块对应 hook
`TelephonyManager` 的读取接口：

| Claude 内用途 | 接口 | 模块伪装值 |
| --- | --- | --- |
| Sift 风控 `mobile_iso_country_code` | `getSimCountryIso()` | 国家码（如 US） |
| Sift 风控 `mobile_carrier_name` | `getNetworkOperatorName()`、`getSimOperatorName()` | 运营商名 |
| Google CCT 日志 `mcc_mnc` | `getSimOperator()` | MCC/MNC |
| Plaid 组件 `mcc`/`mnc` | `getNetworkOperator()` | MCC/MNC |
| 网络监测对象 | `getSimCarrierId()`、`getSimCarrierIdName()`（API 29+） | carrierId / 运营商名 |
| 新账户 `network_country` | `getNetworkCountryIso()` | 国家码 |

预设的 carrierId 取自 AOSP `carrier_list`（Verizon=1839、T-Mobile=1、
AT&T=1187）；「自定义」预设返回 `-1`（unknown），与未收录运营商的真实行为一致。

该 APK 未申请 `READ_PHONE_STATE` / `READ_PHONE_NUMBERS` / `READ_SMS`，
也无 `getSubscriberId`（IMSI）、`getSimSerialNumber`（ICCID）、`getLine1Number`
（手机号）、`getImei` 等调用，因此本模块同样不触碰这些高敏感标识——
双方信息对等，才是完整的伪装。

## 新版设备风控信号（v1.7 起）

依据用户提供的 `1.261209.19` / `1.261210.19` 静态审计报告，新增了
`RiskSignalsHook`。仍然只 hook Android 标准 API，不依赖 Claude 混淆类名、
加密 VM 的分发槽位或服务端接口。

设置页“新版风控信号”提供：

- **SIM 卡存在**：同步覆盖 `hasIccCard`、`getSimState`（按单卡槽位区分）、
  `getActiveModemCount`（有卡时为 `1`，无卡时保留真机基带计数）、
  `SubscriptionManager` 活跃订阅列表、`Configuration.mcc/mnc`、
  `ServiceState` 与蜂窝 `NetworkRegistrationInfo` 状态。
- **LTE / 5G NR**：同步覆盖蜂窝数据、语音与蜂窝（WWAN）`NetworkRegistrationInfo`
  的网络类型；关闭“SIM 卡存在”时自动置灰并统一返回 `NETWORK_TYPE_UNKNOWN`。
- **隐藏常见 VPN 接口**（默认关闭）：覆盖
  `NetworkCapabilities.hasTransport(TRANSPORT_VPN)`、`getTransportTypes()`、
  `NOT_VPN`、`getCapabilities()`、`LinkProperties.getInterfaceName()`，
  并过滤常见 `tun` / `ppp` / `wg` / `ipsec` 接口名。不影响系统路由或 HTTP 代理。
- **隐藏默认 HTTP 代理**（默认关闭，谨慎开启）：覆盖
  `ConnectivityManager.getDefaultProxy`、`LinkProperties.getHttpProxy` 与
  `ProxyInfo`。该项会屏蔽 Claude 进程内对系统 HTTP 代理的读取，**仅适用于 TUN
  / 透明代理环境；若依赖系统 HTTP 代理联网请勿开启，否则可能导致 Claude 无法联网**。

另外，`getSimSpecificCarrierId`、`SubscriptionInfo.getSpecificCarrierId(Name)`、
`ServiceState` 的运营商名称/MCCMNC/双工模式/手动选网及漫游，以及蜂窝
`NetworkRegistrationInfo` 的注册 PLMN 与漫游，会跟随已有运营商配置。
VPN 接口隐藏不改变真实路由、DNS、出口 IP 或 Wi-Fi 状态；运营商配置也不会改变
真实 SIM。需要与实际使用环境一致，否则不同信号之间仍可能矛盾。

### 本次没有伪造的项目

以下能力仍可能采集真实值，不能把它们算作已覆盖：

| 信号 | 未直接伪造的原因 |
| --- | --- |
| `AppSetId`、Block Store `sync_3`、`ANDROID_ID` | 保留真实持久身份；没有自动随机化或重置真实系统值 |
| KeyStore `sync_1` / `sync_2`、StrongBox 与 `KeyInfo.getSecurityLevel` | 私钥和证明由 TEE/安全芯片生成，替换 Java 证书或签名无法生成有效证明 |
| GPU 离屏渲染、振动马达、摄像头、麦克风、传感器和编解码器 | 都是真实硬件配套特征，单独硬编码会与其他硬件字段冲突 |
| `getTypeAllocationCode`、`getMmsUserAgent`、`Build.getRadioVersion` | 设备型号、基带与硬件证明必须一致，暂不套用另一机型资料 |
| 安装来源与 APK 签名 | 不修改官方 APK，也不冒充 Google 的 APK 签名 |
| `/proc/cpuinfo`、Root/QEMU 文件、调试器/测试环境探针 | 暂未针对采集脚本执行路径做动态拦截，不能声称已绕过动态 VM |
| 设备密码复杂度、企业设备管理状态 | 保留真实状态，未模拟企业策略对象 |

**这项更新不是报告全项伪装，更不是服务端风控绕过保证。**
设备指纹、IP、账号和支付信息仍可独立参与判定。

## 构建

1. Android Studio **Open** 打开仓库中的 `android` 目录，同步后 **Build → Build APK(s)**。
2. 或在 `android` 目录执行命令行构建（Gradle 8.x + Android SDK 34）：
   ```bash
   gradle :app:assembleRelease
   ```
   产物在 `android/app/build/outputs/apk/release/app-release.apk`。
3. 若 `de.robv.android.xposed:api:82` 拉取失败（api.xposed.info 国内不稳定），
   手动下载 XposedBridgeApi.jar 放入 `android/app/libs/`，把 `android/app/build.gradle`
   里的依赖改为 `compileOnly files('libs/XposedBridgeApi.jar')`。

## 版本历史

- **v1.7.0**：补齐新版采集使用的 SIM、漫游、网络注册和运营商 API；新增可选 VPN/代理接口隐藏。硬件指纹、持久 ID 和证明链边界见上节。

- **v1.6.0**：无锁不可变 `ConfigSnapshot` + 后台单线程异步刷新（消除 UI 线程阻塞与锁竞争）；修复 `XSharedPreferences` 无权限假成功导致 `ContentProvider` 回退失效；`ConfigProvider` 增加 `Binder.getCallingUid()` 白名单校验；新增 `Os.setenv("TZ", ...)` 覆盖 Native / WebView 时区；补全 `TimeZone.getDefaultRef()`、`ULocale.getDefault(Category)`、`System.getProperty`、双卡 `TelephonyManager` 重载、`SubscriptionInfo` 与 `Configuration.mcc`/`mnc`；国家码改为标准小写；不再原地篡改共享 `Configuration`；修复 `MainActivity` 时区校验、手动编辑重置 `carrierId` 与同步 `commit()` 落盘。
- **v1.5.1**：新增 EE / Vodafone / O2 / Three 英国运营商预设。
- **v1.5.0**：运营商 / SIM 元数据伪装（TelephonyManager 八个接口），运营商预设下拉（Verizon / T-Mobile / AT&T / DoCoMo / SoftBank），依据 1.261109.19 静态分析覆盖 Sift / Plaid / CCT / ReportDeviceFacts 数据源。
- **v1.4.1**：新 LOGO——戴上假鼻子胡子墨镜的橙色太阳花（自适应图标，Android 12+ 随主题取色）。
- **v1.4**：设置界面 Material 3 重设计（AppBar + 卡片 + 描边输入框 + MaterialSwitch，Android 12+ 动态取色）。
- **v1.3**：配置读取双通道、per-app 语言 API 补全。
- **v1.1**：加入设置界面。
- **v1.0**：首版，hook 系统时区 / 语言 API。

## 限制与提醒

- 针对 1.261104.19 分析；兼容性判断见上文"Claude 更新后还能用吗"。
- **时区/语言只是风控信号之一**：出口 IP、账号注册资料、手机号归属地、
  支付信息等都可能参与判定，本模块不等于"隐身"。
- `LANGUAGE_TAG` 会影响 Claude 界面语言与 Accept-Language。
- 绕过应用的区域限制可能违反 Anthropic 用户协议，账号风险自担。

## 许可证

GPL-3.0-or-later，见仓库根目录的 [LICENSE](../LICENSE)。
