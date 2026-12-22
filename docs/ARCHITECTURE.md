# LiteSend 架构与维护说明

> 面向 Android 4.0–4.3（API 14–18）的原生 LocalSend 兼容客户端。
> 包名 `kitkat.lite.localsend_app`，应用名 `LiteSend`，纯 Java + 纯 Java TLS，无 native 库。
> 本文对应仓库当前源码（`app/src/main/java/io/legacy/localsend/**`）。

---

## 1. 项目定位

- 目标：让 4.0–4.3 老设备能与官方 LocalSend（协议 v2/v2.1）互发文件、互发文本。
- 范围：UDP 组播发现 + 手动 IP、发送文件、接收文件、发送文本；UI 为三栏纯文字界面。
- 非目标：PIN 校验、断点续传、接收方人工确认、剪贴板/相册深度集成。

设计上的三个硬约束：

1. **不能依赖 Flutter**（引擎最低 API 19），必须原生 Java。
2. **不能依赖 Android 平台的 TLS 1.2**（4.0 基本没有，4.1–4.3 cipher 残缺，且 Android 的 JSSE 不接受第三方 Provider），
   所以 TLS 用 BouncyCastle 的**轻量级 API**自己实现。
3. **Dalvik 的 JIT 会算错 BouncyCastle 的部分大数运算**（已实测，见第 6 节），
   所以 EC 和 RSA 签名绕开 BC 的对应实现。

---

## 2. 构建与产物

| 项 | 值 |
|---|---|
| 构建工具 | Gradle 7.6.3（wrapper）+ AGP 7.4.2 + JDK 17 |
| compileSdk / buildTools | 34 / 34.0.0 |
| minSdk / targetSdk | 14 / 19 |
| 语言 | Java 8（无 Kotlin），`MultiDexApplication` |
| 混淆/裁剪 | 关闭（`minifyEnabled false`、`shrinkResources false`），Dalvik 对类合并敏感 |
| 依赖 | 仅 `androidx.multidex:2.0.1` + `app/libs/*.jar`（BC 的 bcprov/bctls 1.67，已剥离 `META-INF/versions`） |
| 签名 |  |
| ABI | 无 native 库 → 同一 APK 适用于 armeabi-v7a / arm64 / x86 / x86_64 |

构建命令（本机已配置离线缓存，`GRADLE_USER_HOME` 指向工作区）：

```powershell
cd C:\neoAI\workspace1\localsend-lite
$env:GRADLE_USER_HOME="C:\neoAI\workspace1\.gradle-home"
$env:JAVA_HOME="C:\PrgFiles\jdk-17"
.\gradlew.bat --no-daemon --offline assembleRelease
# 产物: app\build\outputs\apk\release\app-release.apk
```

`local.properties`（`sdk.dir=...`）已被 gitignore，换机器需自己创建。

---

## 3. 分层结构

```
┌──────────────────────────────────────────────────────────────┐
│ UI 层   MainActivity（接收/发送/日志与设置 三栏）              │
│         FilePickerActivity（内置文件浏览器，API<19 或未开 SAF）│
└───────────────▲──────────────────────────────┬───────────────┘
                │ Core.Listener 回调(主线程)    │ 用户操作
┌───────────────┴──────────────────────────────▼───────────────┐
│ Core（单例）  设置 / 身份 / 设备表 / 收发历史 / 日志 / 通知   │
│               sendAsync / addManualDeviceAsync / 锁 / 状态    │
└───────▲───────────────────┬───────────────────▲──────────────┘
        │                   │                   │
┌───────┴────────┐  ┌───────▼────────┐  ┌───────┴──────────────┐
│ Discovery      │  │ 收：HttpServer │  │ 发：SendClient       │
│ (UDP 组播)     │  │ + ReceiveServer│  │ + Http（HTTP/1.1）   │
└───────┬────────┘  └───────┬────────┘  └───────┬──────────────┘
        │                   │                   │
        └───────────────────┴─────────┬─────────┘
                                      ▼
                        Transport（纯 TCP 或 BC TLS）
                                      ▼
                     java.net.Socket / MulticastSocket / 文件 IO
```

- **net 层不依赖 Android SDK**，只依赖 `core` 的模型与配置接口，因此可以用 JVM/`app_process`
  单独跑同一份代码做协议与 TLS 测试。
- **Core 是唯一持有 Android Context 的地方**（通知、SharedPreferences、WifiLock 等）。
- UI 不直接发网络请求，全部通过 Core 的方法 + 回调。

---

## 4. 文件清单与职责

### 4.1 入口与全局

| 文件 | 职责 | 关键关系 |
|---|---|---|
| `App.java` | `MultiDexApplication`，进程启动即 `startService` | → `LocalSendService` |
| `Core.java`（733 行） | 全局单例：加载身份、起服务/发现、设备表、收发历史、内存日志、通知、锁、`sendAsync`、`addManualDeviceAsync`、`getStatusText` | 依赖 `core.*`、`net.*`；被 UI/Service 调用；实现 `Discovery.Listener`、`ReceiveServer.Listener` |
| `service/LocalSendService.java` | 前台服务：`startForeground(1, …)`、触发 `Core.initAsync()`、更新常驻通知 | → `Core` |

### 4.2 core（模型 / 配置 / 密码学）

| 文件 | 职责 |
|---|---|
| `Protocol.java` | 协议常量：版本 2.0、端口 53317、组播组 224.0.0.167、v1/v2 全部端点、扩展名→MIME、legacy fileType 映射 |
| `Device.java` | 对端模型（ip/port/version/https/fingerprint/alias/model/type），`fromJson`、`toInfoJson`、显示名 |
| `FileItem.java` | 待发文件或文本消息（id/fileName/mime/size/file/preview），`open()` 提供流 |
| `PeerConfig.java` | 抽象出 alias/deviceModel/port/https，让 net 层脱离 Android `Settings` |
| `Settings.java` | SharedPreferences 封装：`alias`、`port`、`https`、`systemFilePicker`、`lightText` |
| `Paths.java` | 接收目录的可配置单例（Android 由 Core 设成 `Download/LiteSend`；JVM 默认 `./LocalSend`） |
| `Identity.java` | 首次启动生成 RSA 2048 自签证书与私钥，持久化为 `filesDir/identity/tls-cert.der` + `tls-key.der`；算 SHA-256 指纹；构建 BC TLS 的 `Certificate` 与私钥参数；`crypto` 为 `BigIntTlsCrypto` |
| `P256.java` | 纯 BigInteger 的 P-256 曲线运算（点加/倍点/标量乘/编解码/校验），供 ECDH 使用 |
| `BigIntTlsCrypto.java` | `BcTlsCrypto` 子类，重写 `createECDomain` 返回基于 `P256` 的 `TlsAgreement`（只支持 secp256r1） |
| `JceTlsSigner.java` | `TlsCredentialedSigner` 实现：用平台 `SHA256withRSA` 通过 `TlsStreamSigner` 对 ServerKeyExchange 签名（绕开 BC 的 RSA 盲化） |
| `Util.java` | UUID、hex、SHA-256、流拷贝、本地 IPv4、文件名清洗/去重、大小格式化、URL 编解码、`isoNow` |

### 4.3 net（传输 / HTTP / 协议）

| 文件 | 职责 |
|---|---|
| `Transport.java` | 字节传输抽象（`in/out/close`）+ 纯 TCP 实现 |
| `Tls.java` | BC TLS 1.2 客户端/服务端握手；自签证书“信任一切”；仅 TLS 1.2；cipher 列表；调试开关 `RSA_KEY_EXCHANGE_ONLY`、`CBC_ONLY` |
| `Http.java` | 极简 HTTP/1.1 客户端：拼接请求头、流式 body、读状态行/头、Content-Length 与 chunked 解码、写失败仍尝试读错误响应 |
| `HttpServerLite.java` | 线程化 HTTP/1.1 服务端：每连接一个 daemon 线程、TLS 可选、`Expect: 100-continue`、限长 body 流、统一 JSON 错误 |
| `ReceiveServer.java` | 接收端协议实现（`/info`、`/register`、`/prepare-upload`、`/upload`、`/cancel`、`/show`），单会话、token 校验、流式落盘、文本消息识别 |
| `SendClient.java` | 发送端协议：`prepare-upload` → 逐个 `upload`，流式读文件、进度节流、取消、错误码翻译 |
| `PeerResolver.java` | 手动 IP 解析：先 HTTPS 再 HTTP 请求 `/api/localsend/v1/info?fingerprint=`，返回 `Device` |
| `Discovery.java` | UDP 组播：绑定 53317、join 组播组、收发 announcement JSON、忽略自己、回调 onDevice/onAnnounce |

### 4.4 UI

| 文件 | 职责 |
|---|---|
| `ui/MainActivity.java`（1048 行） | 三栏 UI：**接收**（状态/进度/收发记录/接收目录/消息记录）、**发送**（状态、设备列表、发送文件/文本/刷新/手动IP/复制IP）、**日志与设置**（别名/端口/HTTPS/系统选择器/浅色文字 + 保存、运行信息、日志、清空、`settings_footer` 说明）；颜色由 `applyPalette()` 按 `lightText` 设置生成；SAF 导入 `content://` 到缓存；文本消息弹框带“复制” |
| `ui/FilePickerActivity.java` | 内置文件浏览器：目录/文件列表、上级、点文件返回路径；`browse` 模式（点文件用系统应用打开）目前 UI 未使用，保留 |

### 4.5 资源

| 文件 | 用途 |
|---|---|
| `res/values/strings.xml` | `app_name=LiteSend`、`pick_file`、`settings_footer`（设置页底部说明，用户可改） |
| `res/mipmap-*/ic_launcher.png` | 原版 LocalSend 图标五档 |

---

## 5. 运行流程

### 5.1 启动

```
App.onCreate
  └─ startService(LocalSendService)
       ├─ 构造常驻通知，startForeground(1, …)   // 必须在 5s 内
       └─ Core.getOrCreate(this).initAsync()     // 后台线程
            ├─ Identity.loadOrCreate(filesDir/identity)   // 首次生成 RSA 2048，可能要几十秒
            ├─ Paths.setDownloadDir(sdcard/Download/LiteSend)
            ├─ startNetwork():
            │    ├─ ReceiveServer + HttpServerLite(port, https)
            │    ├─ MulticastLock / WifiLock / PARTIAL_WAKE_LOCK
            │    └─ Discovery.start() + announceAsync(100/500/2000ms)
            └─ ready = true → 通知 UI + 更新常驻通知
```

- 第一次安装启动慢是正常的（生成证书 + dex 解压 + 厂商扫描）；之后冷启动约 0.5–1.3 s。
- 端口被占用（例如旧 LocalSend 在跑）时 `HttpServerLite.start` 抛异常 → `Core.error` 记录，UI 显示异常。

### 5.2 组播发现

- 发送：`{alias, version:"2.0", deviceModel, deviceType:"mobile", fingerprint, port, protocol:"https"|"http", download:false, announce, announcement}`。
- 接收：解析后跳过 `fingerprint == 自己` 的包；`onDevice` → 设备表（按 IP 去重，新增时记日志）。
- 对方 `announce=true` → Core 主动 TCP `POST /register` 回去（失败则 UDP 回一个 `announce=false`），同时把响应里的 Info 更新到设备表。
- 设备表只存内存，进程重启清空；手动 IP 走 `PeerResolver` 直接补进来。

### 5.3 接收（PC → 手机）

```
HttpServerLite.accept → Tls.accept → 解析 HTTP
  → ReceiveServer.handle:
     GET  /v1|/v2/info          → InfoDto（同指纹 412）
     POST /register             → 记录设备，返回 InfoDto
     POST /prepare-upload       → 忙则 409；空文件 400
          单个 text 文件且带 preview → 视为文本消息：204 + 通知/弹框
          否则建会话、给每个文件发 token → 200 {sessionId, files:{id:token}}（v1 直接返回 map）
     POST /upload?sessionId&fileId&token → 校验来源 IP/会话/token
          流式写入 Download/LiteSend（重名加 " (n)"），每 300ms 回进度
          单文件完成 → 200 {}，全部完成 → 清会话 + 完成通知
     POST /cancel               → 清会话
     POST /show                 → 403（无 Web 界面）
```

- 接收是**自动接受**的（无人工确认弹框），与“已开启快速保存”的官方行为一致。
- 文本消息不落盘：返回 204，内容进“接收”页记录 + 消息通知 + 前台时弹框（可复制）。

### 5.4 发送（手机 → PC）

```
MainActivity: 选设备 → 选文件（SAF 或内置浏览器）→ Core.sendAsync
  └─ 线程: SendClient.send
       ├─ POST /v2/prepare-upload  (JSON: info + files{id,fileName,size,fileType,preview?,metadata})
       │    超时: 连接 10s / 读 600s（对端可能弹窗等用户点接受）
       ├─ 200 → 解析 sessionId + token 表；204 → 视为已读（文本消息）；403/409/401/429 → 中文错误
       └─ 逐个 POST /v2/upload?sessionId&fileId&token （Content-Type=mime, Content-Length=size）
            流式 64KB 读文件 → 进度回调（节流 150ms）
```

- 目标 `version == "1.0"` 时自动改用 v1 路径与 legacy fileType。
- 文本消息：`FileItem.fromText` 生成单个 `text/plain` 文件，内容放 `preview`，正文仍会尝试上传（官方对消息返回 204）。
- 取消：`SendClient.cancel()` 置标志，写流时抛异常中止，并尽量 `POST /cancel`。

---

## 6. TLS 实现（最关键、最容易踩坑的部分）

### 6.1 为什么不用平台 TLS

- Android 4.0 基本无 TLS 1.2；4.1–4.3 需手动开且 cipher 残缺；
- Android 的 `SSLContext` 不支持第三方 JSSE Provider（BCJSSE 在 Android 上不可用）。

因此用 **BouncyCastle 轻量级 TLS API**（`org.bouncycastle.tls.*`）+ 自建 HTTP。

### 6.2 Dalvik JIT 的坑（务必保留现有绕法）

在 4.4.4 / Dalvik 上实测：

- BC 的 X25519 结果错误（RFC 7748 测试向量仅在 `-Xint` 解释器下正确）；
- BC 的 `SecP256R1Field` 标量乘会抛 `Inverse does not exist`；
- BC 的 RSA 盲化 `RSABlindedEngine` 求模逆失败（`BigInteger not invertible`）。

但 **BigInteger 运算、AES-GCM、SHA-256、RSA 加密/验签都正常**。于是：

1. ECDH 用 `P256.java` + `BigIntTlsCrypto.java` 自己实现（只支持 secp256r1，
   所以 ClientHello 的 `supported_groups` 被限制为 P-256）；
2. 服务端 ServerKeyExchange 的 RSA 签名用 `JceTlsSigner.java`（平台 `SHA256withRSA`，走 `TlsStreamSigner`）；
3. 证书仍是 RSA 2048 自签，客户端“信任一切”，靠 IP+TCP 识别对端（官方也不校验证书）。

> 如果以后换 BC 版本或换设备，**先在 Dalvik 上跑一遍 P-256/签名自检**（`-Xint` 与 JIT 对比），
> 不要直接假设 BC 的 EC 可用。

### 6.3 握手参数

- 仅 TLS 1.2；套件顺序：ECDHE_RSA_AES128_GCM_SHA256 → AES256_GCM_SHA384 → AES128_CBC_SHA → AES256_CBC_SHA。
- 服务端证书 `CN=LocalSend User`，10 年有效期，密钥存应用私有目录，指纹即 DER 的 SHA-256 hex。
- 调试开关（`Tls` 里 `public static volatile`）：
  - `RSA_KEY_EXCHANGE_ONLY=true` → 只用 RSA 密钥交换（无前向保密，Dalvik 也稳）；
  - `CBC_ONLY=true` → 只留 ECDHE_RSA_AES128_CBC_SHA（排查 GCM 性能/兼容问题用）。
  默认都是 `false`，即 ECDHE + GCM。

---

## 7. 线程模型

| 线程 | 用途 |
|---|---|
| 主线程 | Activity/View、Core.Listener 回调（`mainHandler.post`）、通知更新 |
| `localsend-core-init` | 身份生成、起服务、起发现 |
| `localsend-http-accept` + 每连接 `localsend-http-worker` | 接收端连接（TLS 握手也在 worker 里，socket 超时 60s） |
| `localsend-discovery` | 组播收包 |
| `localsend-announce` | 启动时的 3 次广播 |
| `localsend-send` | 一次发送（prepare + 逐文件 upload） |
| `localsend-import` | SAF `content://` 复制到缓存 |
| `localsend-manual-device`、`localsend-answer-announce` | 手动 IP、回注册 |

共享状态：`devices`（synchronized）、`activities/logLines/recentMessages`（线程安全集合）、
`receiving/receiveBytes/…`（volatile）。UI 只读 `Core` 的快照方法。

---

## 8. 存储与状态

| 数据 | 位置 | 说明 |
|---|---|---|
| 设置 | SharedPreferences `localsend-lite` | `alias`、`port`、`https`、`systemFilePicker`、`lightText` |
| 证书/私钥 | `filesDir/identity/tls-cert.der`、`tls-key.der` | 首次生成，删掉会换指纹 |
| 接收目录 | `Environment.getExternalStorageDirectory()/Download/LiteSend` | 由 `Paths` 提供；改路径只改 Core 一行 |
| SAF 导入缓存 | `cacheDir/send/` | 每次导入前清空 |
| 收发历史/日志 | 仅内存 | 进程死亡即清空；日志最多 200 行，历史最多 100 条 |
| 通知 | id 1=常驻、20=接收、21=发送、22=消息 | 无 NotificationChannel（targetSdk 19） |
| 锁 | MulticastLock / WifiLock / PARTIAL_WAKE_LOCK | Core 初始化时获取，`stopNetwork` 时释放 |

---

## 9. UI 结构

- 顶部三个自绘 Tab：`接收 / 发送 / 日志与设置`，靠 `setVisibility` 切换（非 Fragment/TabHost）。
- **发送页**：`Core.getStatusText()`（别名/IP/端口/状态/指纹）、设备列表（右侧“发送 ›”，整行可点）、
  `发送文件`（有设备直接选，多设备弹选择框）、`发送文本`、`刷新`、`手动IP`、`复制我的IP`、
  发送进度文字（`onSendProgress` 更新）。
- **接收页**：空闲/接收中状态 + 进度条、收发记录列表（`[收]/[发] 标题 + 时间 · 详情`）、
  `接收目录`（优先系统文件管理器：依次尝试 `resource/folder`、`vnd.android.document/directory`、
  `inode/directory`；都不行则弹窗显示路径）、`消息记录`（最近文本，最多 30 条）。
- **日志与设置**：别名/端口/HTTPS/系统文件管理器/浅色文字 + `保存并重启服务`；
  运行信息（版本、指纹、接收目录、状态）；日志（`Core.getLogs()`）；`清空日志`；
  最底部 `settings_footer`（说明文字，改 `strings.xml` 即可）。
- **颜色策略**：`applyPalette()` 按 `lightText` 生成 `colorPrimary/Secondary/Accent/Body/Log/Tab*`；
  所有 `setTextColor` 都用这些字段，**不要在布局里写死颜色**。切换“浅色文字”后 `recreate()` 立即生效。
- 无 `android:theme`，使用平台默认主题（4.x 深色、Android 9 为 Material 深灰），靠文字颜色适配。

---

## 10. 协议速查

| 方法 | v2 路径（v1 对应） | 说明 |
|---|---|---|
| GET | `/api/localsend/v2/info`（v1 同） | 查询信息；`?fingerprint=` 相同返回 412 |
| POST | `/api/localsend/v2/register`（v1 同） | 注册设备，返回 InfoDto |
| POST | `/api/localsend/v2/prepare-upload`（`v1/send-request`） | 发起上传，返回 sessionId+tokens；消息场景 204 |
| POST | `/api/localsend/v2/upload?sessionId=&fileId=&token=`（`v1/send`） | 原始字节流上传 |
| POST | `/api/localsend/v2/cancel?sessionId=` | 取消会话 |
| POST | `/api/localsend/v2/show?token=` | 本实现返回 403 |

- `InfoDto`：`alias`、`version`、`deviceModel`、`deviceType`、`fingerprint`、`download`
- `FileDto`：`id`、`fileName`、`size`、`fileType`（v2 用 MIME；v1 用 image/video/pdf/text/apk/other）、`hash`、`preview`、`metadata{modified,accessed}`
- 错误体统一 `{"message": "..."}`；上传成功返回 `{}`；会话忙 409；越权 403。

---

## 11. 已知限制与遗留问题

1. **无接收确认**：一律自动接收；官方会弹窗询问。若要做，需要把 `prepare-upload` 挂起并等 UI 决策。
2. **无 PIN 支持**：对端设 PIN 时只会提示“暂不支持”。
3. **单文件选择**：UI 一次只发一个文件；`SendClient` 本身支持多文件。
4. **无断点续传/接收中途取消**：接收开始后只能等它结束或对端 cancel。
5. **吞吐约 0.4–1 MB/s**：BC 的纯 Java AES-GCM 上限；想提速需要自定义 `TlsCipher` 改用平台 JCE（工作量大）。
6. **4.0–4.3 未实机验证**：只在 4.4.4 Dalvik 上跑通；JIT 绕法是针对该 VM 的。
7. `HttpServerLite` 握手失败会把栈打到 stderr（logcat），属于诊断输出，可接受。
8. `FilePickerActivity` 的 `browse` 模式已无入口，保留未删。
9. 历史/日志不持久化，重启即清空。
10. `app/libs/` 里两个 BC jar（约 4.6MB）为了离线构建而入库；若改 Gradle 依赖可删除。

---

## 12. 常见维护操作

| 想改什么 | 改哪里 |
|---|---|
| 接收目录 | `Core.initAsync()` 里 `Paths.setDownloadDir(...)`（唯一入口） |
| 默认端口 / 组播组 / 协议版本 | `core/Protocol.java` |
| 应用名 | `res/values/strings.xml` 的 `app_name`（勿改 manifest 的 `package`） |
| 包名 | `app/build.gradle` 的 `applicationId`（manifest `package` 是命名空间，保持 `io.legacy.localsend`） |
| 设置页说明文字 | `strings.xml` 的 `settings_footer`（用 `\n` 换行；注释里不要出现 `--`） |
| 新增设置项 | `Settings.java` 加 key + `buildSettingsPage()` 加控件 + `fillSettings()/saveSettings()` 读写 |
| 新增协议端点 | `Protocol.java` 加常量 + `ReceiveServer.handle()` 里分发 |
| 新增颜色/控件 | 用 `applyPalette()` 的字段，不要写死颜色；否则“浅色文字”开关会失效 |
| 换 BC 版本 | 替换 `app/libs/*.jar`（需剥离 `META-INF/versions`、`.SF/.DSA`），并重新验证 Dalvik 上的 P-256/签名 |
| 调试 RSA-only / CBC-only | `Tls.RSA_KEY_EXCHANGE_ONLY`、`Tls.CBC_ONLY` |
| 调日志噪声 | `Core.addLog(...)` 的调用点；`HttpServerLite` 的 stderr 打印 |

---

## 13. 测试与验证方法（工具已移出仓库）

原始测试工具曾放在 `tools/`（已从仓库历史移除），主要构成与复现思路：

1. **Python 参考对端**（`peer.py`）：用 `ssl` 起 HTTPS 服务，实现 `/info`、`/register`、
   `prepare-upload`（自动接受）、`upload`（落盘）、文本消息 204，用于与手机/本机互发 5MB/20MB/100MB 文件。
2. **JVM 测试壳**（`Harness.java` 等）：把 `core`+`net`（不含 Android 类）编译成普通 Java 程序，
   用同一份协议代码对官方 LocalSend 收发，用于在 PC 上验证协议与 TLS。
3. **免安装真机验证**：把 `core`+`net` 用 `d8 --min-api 14` 打成 dex，推到手机
   `/data/local/tmp`，用 `app_process -Djava.class.path=... Harness ...` 直接跑，
   可在不装 APK 的情况下验证 Dalvik 上的 TLS/协议（本轮 Dalvik JIT 问题就是这样做出来的）。

复现要点：`javac -source 8 -target 8 -bootclasspath android.jar` → `d8 --min-api 14 --lib android.jar`，
`app_process` 运行时设 `ANDROID_DATA=/data/local/tmp/<dir>`。

### 已完成的验证（历史记录）

- PC 官方 LocalSend v1.17.0（协议 2.1）↔ 本实现：`/info`、prepare、上传 5MB/20MB 中文名文件成功；
- Python/OpenSSL 对端 ↔ 本实现：双向 5MB/100MB，SHA-256 一致；文本消息 204 流程通；HTTP 明文模式通；
- 真机（4.4.4 Dalvik，免安装 dex）：与官方 LocalSend 双向 5MB/20MB 成功；接收 5MB 拉回校验一致；
- 真机 APK：25 个关键类（Activity/Service/MultiDex/TLS 栈）Dalvik 类加载通过；冷启动 0.55–1.3s；PSS 22.8MB；后台接收/文本通知正常。

---

## 14. 数据流一览（便于定位问题）

```
发现不到设备 → Discovery(组播绑定/join) → Core.upsertDevice → UI 列表
发不出去     → SendClient.prepare-upload 错误码 → 中文提示（401 PIN / 403 拒绝 / 409 忙 / 429 过多）
收不到       → HttpServerLite 是否监听 53317 → TLS 握手日志(stderr) → ReceiveServer 分发
文件没落地   → Paths.downloadDir() 是否存在/可写 → ReceiveServer.handleUpload 的 200/500
界面颜色不对 → applyPalette() + 各 setTextColor 是否用了字段
```

