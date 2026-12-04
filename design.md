# samādhi 设计文档

> samādhi —— 在指定时间内锁住任意 Android 应用 / 目录 / 网络。
> 到期之前，指纹和密码都无法解锁。

本文档是实现依据。代码结构、模块职责、数据格式以本文为准；实现过程中如有偏离，同步更新本文。

---

## 1. 目标与范围

### 1.1 目标

| # | 需求 | 对应设计 |
|---|------|----------|
| 1 | 指纹 + 密码双重加密 | 双因子密钥分享（§5），解锁门 Gate（§5.5） |
| 2 | 锁定常规 App（如知乎、Chrome），可指定时长 | PackageManager 挂起，经 Shizuku 以 shell 身份执行（§7） |
| 3 | 锁定指定目录，加密目录下所有文件，可指定时长 | 就地 AES-256-GCM 加密，经 SAF 访问（§6） |
| 4 | 自定义解锁有效日期（7/15/30/90/150/365 天），期内指纹密码均不可解锁 | 时间锁 + 可信时间 + 防篡改存储（§9） |
| 5 | GitHub CI 自动发布 | `.github/workflows/android.yml`（§13） |
| 6 | 模拟器自动化测试，通过后自动 commit/push | §12 测试策略 |
| 7 | 指定时间断网（Wi-Fi、蜂窝数据） | `svc wifi/data` + 看门狗（§8） |
| — | 不要求 root | 所有特权操作走 Shizuku（adb shell 或 root 身份均可） |

### 1.2 非目标（本期不做）

- 不做覆盖层（overlay）式的"软锁"。挂起已验证为系统级且跨重启保留，软锁无必要。
- 不隐藏子目录名，只加密文件内容并随机化文件名（§6.4）。
- 不防护拥有 adb / root 的攻击者（见威胁模型）。有 adb 的人本来就能直接 `pm unsuspend`。
- 不做多用户 / 分身（`--user` 固定为当前用户）。
- 不防卸载。卸载 samādhi 后：App 挂起状态由系统保留但无法通过本应用恢复（重装后可恢复）；目录密钥丢失（§16）。

---

## 2. 关键可行性结论（2026-12-04 在 API 36 模拟器实测）

| 探针 | 结果 |
|------|------|
| `adb shell pm suspend com.android.chrome` | ✅ `new suspended state: true`；点击图标系统弹出 `SuspendedAppActivity`（App isn't available… managed by Shell），应用无法启动 |
| `pm suspend com.android.settings` | 返回 `new suspended state: false`，退出码仍为 0 → **必须解析输出 / 校验状态**，不能只看退出码 |
| 挂起状态重启后 | ✅ 仍为 `suspended=true`（`suspendingPackage=com.android.shell`）。老版本 Android 未验证，设计上仍保留"开机后重新校准" |
| `svc wifi disable/enable`、`svc data disable/enable` | ✅ `settings get global wifi_on / mobile_data` 随之翻转 |
| Shizuku 启动 | ✅ `adb shell <nativeLibraryDir>/libshizuku.so --apk=<base.apk>`，`shizuku_server` 以 uid 2000 运行 |
| `Shizuku.newProcess` | ❌ 在 API 13.1.5 中已私有化（计划在 v14 移除）→ 使用官方推荐的 **UserService** |
| Shizuku 最新版本 | 管理器 v13.6.0；API `dev.rikka.shizuku:api:13.1.5`、`provider:13.1.5` |

结论：三项锁定能力均可实现，全部纳入本期。

---

## 3. 威胁模型

**要防的人**：未来的自己（一时冲动想偷看 / 偷玩），以及拿到已解锁手机的旁人（家人、同事）。

**要防的手段**：
- 到期前用指纹或密码解锁 → 时间锁硬性拒绝（§9）。
- 改系统时间快进 → 可信时间，忽略运行期内的时钟跳变（§9.2）。
- 篡改锁定记录（需要能改应用私有文件，实际很难）→ HMAC 签名，校验失败即视为被篡改、fail-closed（§9.4）。
- 锁定期内手动重新打开 Wi-Fi / 数据 → 看门狗立即再次关闭（§8）。
- 反复试密码 → PBKDF2 + 递增退避（§5.5）。

**不防的人**：拥有 adb 或 root 的攻击者。他们可以直接 `pm unsuspend`、`svc wifi enable`，或读取应用私有文件。这是无 root 方案的固有限制。

---

## 4. 总体架构

```
┌───────────────────────────────────────────────────────────────┐
│ UI 层 (Compose, 单 Activity)                                   │
│  Setup 向导 · Home(应用/目录/网络) · 添加锁 · 解锁门 · 设置     │
└───────────────┬───────────────────────────────────────────────┘
                │ LockManager (状态机)        UnlockGate (会话)
┌───────────────▼───────────────┐  ┌──────────────────────────────┐
│ 领域层                         │  │ 密钥层                        │
│  LockStore (签名 JSON)         │  │  Vault (双因子分享)           │
│  TrustedTime (单调钟 + 网络时间)│  │  Keystore 指纹密钥 · PBKDF2   │
│  DurationPresets               │  │  FileCrypto (信封加密)        │
└───────────────┬───────────────┘  └──────────────┬───────────────┘
                │                                 │
┌───────────────▼─────────────────────────────────▼───────────────┐
│ GuardService (前台服务)                                          │
│  开机重校准 · Shizuku 重连 · 改时间监听 · 断网看门狗 · 加解密作业    │
└───────────────┬───────────────────────────────┬─────────────────┘
                │ SAF (ContentResolver)          │ Shizuku UserService (AIDL)
┌───────────────▼───────────────┐  ┌──────────────▼───────────────┐
│ 目录锁引擎                     │  │ PrivilegedService (uid 2000)  │
│  扫描 · 加密 · 解密 · 校验 · 复扫│  │  cmd package suspend/unsuspend│
│                               │  │  svc wifi/data enable|disable │
└───────────────────────────────┘  └───────────────────────────────┘
```

**单模块** `android/app`，按包分层：`crypto` `vault` `time` `locks` `gate` `folder` `shizuku` `service` `ui`。
手工依赖注入（`AppContainer`），不引入 DI 框架。

---

## 5. 密钥体系

### 5.1 原则

- 数据只由**主密钥 MK** 加密。MK 是随机 32 字节，永不落盘明文。
- 想拿到 MK，必须**同时**具备指纹份额和密码份额。缺任何一半，在计算上无法恢复 MK。
- 指纹因子由 Android Keystore 硬件密钥保护（每次使用都要一次 BiometricPrompt）。密码因子由 PBKDF2 派生密钥保护。
- MK 与份额**解耦**（MK 不是从份额派生的，而是被"两份额的派生密钥"包裹）。这样任一因子失效（如重录指纹）时，可以用恢复密钥重新绑定，而**不需要重新加密任何文件**。

### 5.2 构造

```
KA  = 随机 32B   密码份额
KB  = 随机 32B   指纹份额
MK  = 随机 32B   主密钥（数据加密密钥 DEK 的包裹密钥）

KPB      = PBKDF2-HMAC-SHA256(password, pwSalt, 210000)            32B
Kboth    = HKDF-SHA256(KA ‖ KB, salt = vaultSalt, info = "mk-wrap")  32B

pwBlob   = AES-256-GCM(KPB,  KA)        // 密码解开 KA
fpBlob   = AES-256-GCM(Kfp,  KB)        // 指纹解开 KB；Kfp = Keystore 硬件密钥
mkBlob   = AES-256-GCM(Kboth, MK)
check    = AES-256-GCM(MK, "samadhi-check-v1")   // 校验 MK 正确性

恢复：
RK       = 随机 32B 恢复密钥，设置时展示一次（Base32，分 8 组）
KRK      = HKDF-SHA256(RK ‖ KPB, salt = vaultSalt, info = "recovery")
recBlob  = AES-256-GCM(KRK, MK)         // 恢复需要 恢复密钥 + 密码，缺一不可
```

解锁：`password → KPB → KA`；`BiometricPrompt(CryptoObject) → Kfp 可用 → KB`；`Kboth → MK`；用 `check` 校验。

### 5.3 Keystore 指纹密钥 `Kfp`

```
算法 AES-256-GCM，alias "samadhi.fp.v1"
setUserAuthenticationRequired(true)
setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)   // 每次操作都要认证
setInvalidatedByBiometricEnrollment(false)                 // 新增指纹不作废
```

- 仅用于加解密 32 字节的 `KB`，一次会话只弹一次 BiometricPrompt，之后用内存中的 KB。
- 若密钥被永久作废（`KeyPermanentlyInvalidatedException`，例如删除全部指纹后重录）→ 走"恢复访问"流程：恢复密钥 + 密码 → MK → 生成新 `KB`、新 `Kfp`、重新包裹 `fpBlob` 与 `mkBlob`。文件无需重加密。

### 5.4 保险库文件 `files/vault.json`

明文 JSON（内容全部是被包裹的密文，可以安全导出备份）：
`{ version, vaultId, mode: BIOMETRIC | SOFTWARE_TEST, kdf:{salt,iterations}, pw:{nonce,blob}, fp:{nonce,blob}, mk:{nonce,blob}, check:{nonce,blob}, recovery:{enabled,nonce,blob}, createdAt }`

### 5.5 解锁门 Gate

1. **先密码**：输入密码 → 派生 KPB → 解 `pwBlob`。失败则计数并退避（第 5 次起每次失败等待 `30s × 连续失败次数`，计数持久化）。
2. **后指纹**：`BiometricPrompt(BIOMETRIC_STRONG)` + `CryptoObject(cipher)` → 成功后解 `fpBlob`。
3. 组合得到 MK，校验 `check`，建立**会话**。

**会话**：内存中持有 `KA/KB/MK`，**应用退到后台或屏幕锁定即清除**，不设"可信期"。加解密作业运行期间，`GuardService` 持有 MK 的副本直到作业结束并立即清零。

**哪些操作需要什么**：

| 操作 | 需要的因素 |
|------|-----------|
| 查看锁定列表、倒计时 | 无 |
| 新建锁、延长锁 | 仅密码（防止旁人恶作剧式加锁） |
| 到期后解锁、解密目录 | 完整会话（密码 + 指纹） |
| 修改密码、查看恢复密钥 | 完整会话 |
| 恢复访问（指纹密钥作废） | 恢复密钥 + 密码 |
| 重置保险库（忘记密码） | 仅恢复密钥；清空保险库与锁记录，尽力解除挂起与断网；已加密文件无法再解密 |

### 5.6 仅密码测试模式（debug 包专用）

自动化测试不方便使用真实指纹。debug 包提供测试模式：`mode = SOFTWARE_TEST`，把 `Kfp` 换成固定软件密钥 `SHA-256("samadhi-test-biometric-key")`，跳过 BiometricPrompt。除"指纹一步被自动满足"外，KDF、份额、MK、文件加密全部走同一套代码。

- 开启：`adb shell am broadcast -a io.github.dongyuwei.samadhi.debug.TEST_MODE --es mode password_only`（仅 debug 包声明该 receiver）。
- release 包不包含相关代码；若读到 `SOFTWARE_TEST` 的保险库视为损坏，拒绝工作。

---

## 6. 目录锁

### 6.1 选择目录

`ACTION_OPEN_DOCUMENT_TREE`，用户授权后 `takePersistableUriPermission`。SAF 无需特殊权限、全版本可用、授权可持久。目录通过 `DocumentsContract` 枚举，与具体存储实现解耦。

### 6.2 加密流程（对目录递归，逐文件）

```
对每个普通文件 F：
  1. 读 F，写入同目录临时文件 T = <随机16hex>.samadhi.tmp：
     头部 + AES-256-GCM(MK 包裹的随机 DEK) 加密流
  2. 回读 T 完整解密一遍校验（GCM tag + 长度）
  3. 校验通过 → 删除 F
  4. 重命名 T → <随机16hex>.samadhi
任何一步失败：F 原样保留，清理 T
```

**先验证再删原件**，保证不会因断电 / 崩溃 / 空间不足丢失明文。

### 6.3 解密流程

对称：`.samadhi` → 解出原名 → 写 `<原名>.samadhi.tmp` → 校验 → 删除密文 → 重命名为原名（重名则加 ` (1)`）。

### 6.4 文件格式

```
偏移   长度      字段
0      8         魔数 "SAMADHI\x1a"
8      1         版本 = 1
9      1         标志位（预留）
10     2         头部长度 hdrLen (BE)
12     hdrLen    头部 JSON（UTF-8，AAD）
12+h   60        包裹的 DEK = nonce(12) ‖ ct(32) ‖ tag(16)，AAD = 头部
72+h   12        数据 nonce
84+h   size      密文（与明文等长）
84+h+s 16        GCM tag
```

头部 JSON：`{"n": 加密后的原文件名, "s": 原大小, "l": lockId, "t": lockedUntil, "v": vaultId, "m": 原MIME}`

- 原文件名用 DEK 加密后放在头部 → 加密后目录里只见随机文件名，**文件名也保密**。
- `t`（到期时间）写入每个文件头并受 GCM 认证 → 即使锁定记录被删除或改短，文件自身仍带着原始到期时间，**解密时以 `max(记录到期, 文件头到期)` 为准**。
- `v` 绑定保险库：重装后新建的保险库无法解密旧文件，给出明确提示。

### 6.5 锁定期内新增文件

目录锁生效期间，新放进来的文件是明文。

复扫需要主密钥，而主密钥只有在用户通过 Gate 之后才存在于内存中（§5.5），因此后台无法自动加密新文件。考虑到电池预算（§8.4）也不应有周期任务，所以：

- 用户打开 samādhi 且该目录锁仍在生效时，界面显示「发现 N 个未加密的新文件」，点击后通过 Gate → 立即加密；
- 到期解锁时，解密之前先把新增的明文文件一并处理（先加密再解密没有意义，所以直接跳过它们，只解密已有密文）。

每个文件独立地"要么明文要么已加密"，作业可随时中断、重入。

### 6.6 到期语义

到期只代表"允许解锁"。文件仍然是密文，必须由用户打开 samādhi、通过 Gate 后执行解密。未解锁前文件持续保密。

---

## 7. 应用锁

### 7.1 机制：PackageManager 挂起

`cmd package suspend --user <id> <pkg>`。挂起后：
- 启动器图标变灰，任何入口（点击图标、通知、分享、深链）启动都被系统拦截并弹系统对话框；
- **跨重启保留**；
- 由系统进程强制执行，不依赖 samādhi 存活。

### 7.2 Shizuku UserService

`Shizuku.newProcess` 已私有化，采用官方推荐的 UserService：

```
IPrivileged.aidl
  void   destroy() = 16777114;                 // Shizuku 约定的销毁方法
  Bundle shell(String cmd)             = 1;    // /system/bin/sh -c，返回 {exit,out,err}
  Bundle suspend(String pkg, int userId, String title, String text) = 2;
  Bundle unsuspend(String pkg, int userId)     = 3;
  Bundle isSuspended(String pkg, int userId)   = 4;
  Bundle setWifi(boolean enable)               = 5;
  Bundle setMobileData(boolean enable)         = 6;
```

`PrivilegedService` 跑在 Shizuku 拉起的独立进程里（uid 2000 或 0），`Runtime.exec` 执行系统命令。系统命令接口（`cmd` / `svc`）由 OS 自己适配版本差异，比反射 hidden binder 接口稳定得多。

`suspend` 内部两级：
1. 优先走 binder：`IPackageManager.setPackagesSuspended(..., SuspendDialogInfo)`，可自定义系统弹窗文案（"已被 samādhi 锁定至 …"）。UserService 进程不受 hidden API 限制，可反射调用。
2. 反射失败（签名随版本变化）→ 回退 `cmd package suspend`，使用系统默认文案。

### 7.3 校验

- 执行后解析 `cmd package` 输出 `Package X new suspended state: true/false`；
- 定期（以及每次解锁前）用 `dumpsys package <pkg>` 的 `User <id>: … suspended=true/false` 校准。
- 状态不一致（例如老系统重启后丢失挂起）→ 重新执行挂起。

### 7.4 禁止锁定的包

samādhi 自身、Shizuku 管理器、当前桌面、输入法、电话。系统层面不可挂起的包（Settings 等）返回 false，UI 提示"该应用无法锁定"。

### 7.5 到期语义

**到期不会自动解除。** 挂起由系统一直保持，直到用户打开 samādhi、通过 Gate（密码 + 指纹）手动解锁；解锁时需要 Shizuku 在线。到期前 Gate 直接拒绝（§9.3），到期后卡片出现「解锁」按钮。

---

## 8. 断网锁

### 8.1 机制

- 关闭：`svc wifi disable` + `svc data disable`（关闭默认数据订阅，覆盖单卡设备；多卡逐订阅关闭作为后续增强）。
- 加锁前记录原状态 `{wifiWasOn, dataWasOn}`，解锁时恢复原状。
- 恢复：`svc wifi enable` / `svc data enable`。

### 8.2 看门狗（事件驱动，不做周期轮询）

系统级 user restriction（`no_config_wifi` / `no_config_mobile_networks`）可以让系统自己禁止用户改开关，但实测 shell 身份**没有** `MANAGE_USERS` 权限（2026-12-04，API 36），只有 root 可以。因此在非 root 的 Shizuku 模式下只能由本应用看门。

电池是硬约束（§8.4），所以看门狗完全由事件驱动：

- 只要存在网络锁记录（生效中，或已到期但尚未手动解锁），`GuardService` 就以前台服务运行；
- 注册一个 `ContentObserver` 监听 `Settings.Global` 的 `wifi_on` 与 `mobile_data`。系统只在**开关真的变化时**才回调，静止时 CPU 唤醒次数为零；
- 回调时若 Shizuku 在线，立即再次执行关闭；不做定时轮询；
- Shizuku 重连、开机、应用更新时做一次校准（幂等重发关闭命令）。

用户手动重开到被再次关闭之间有约 1 秒窗口，属已知限制。

看门狗在锁记录被**手动解锁**之前一直运行，到期后也不停止：否则用户可以在到期后直接从快捷设置打开 Wi‑Fi，绕过 Gate。

### 8.3 到期语义

同应用锁：到期不自动恢复。网络保持断开，直到用户通过 Gate 手动解锁，然后恢复到加锁前记录的状态。

### 8.4 电池与性能预算

目标：**稳态下零 CPU、零唤醒**；只有在系统事件到来或用户操作时才有短暂活动。

| 状态 | 本应用的活动 |
|------|-------------|
| 只有应用锁 | **无进程、无服务**。挂起由 system_server 强制执行，`GuardService` 不运行 |
| 只有目录锁（无进行中的作业） | **无进程、无服务**。密文自己保护自己 |
| 加解密作业进行中 | 前台服务，仅在作业期间；结束即 `stopSelf` |
| 存在网络锁 | 前台服务 + 一个 `ContentObserver`；无定时器、无 `WakeLock`、无轮询、无网络请求 |
| 本应用在前台 | 界面每秒刷新一次倒计时；退到后台即停止 |

实现约束：

- 不使用 `AlarmManager`、`WorkManager`、`JobScheduler` 的周期任务，不持有任何 `WakeLock`；
- `TrustedTime` 的持久化最多每 5 分钟一次，且只在本进程已被唤醒时顺带发生；
- 网络时间校验只在 App 进入前台、且存在生效中的锁时做一次（一次 `HEAD` 请求，几个并发，超时 5 秒）；后台从不联网；
- 到期不需要闹钟：没有任何事情会在到期那一刻自动发生（§7.5、§8.3），界面只是根据当前时间显示"已到期"；
- 前台服务通知使用低优先级渠道，不发声、不震动。

---

## 9. 时间锁与防绕过

### 9.1 锁定记录

```kotlin
LockRecord(id, type: APP | FOLDER | NETWORK,
           target: pkg | treeUri | "",
           createdAt, lockedUntil,
           extras: label, icon?, wifiWasOn/dataWasOn, fileCount…,
           state: ACTIVE | EXPIRED)      // state 由 时间 推导，不落盘
```

`lockedUntil` 只能**延长**不能缩短，没有"取消"入口。

### 9.2 可信时间 `TrustedTime`

`System.currentTimeMillis()` 可被用户修改，不能直接信任。

```
持久化 { bootCount, anchorRealtime, anchorElapsed, lastEffective }

同一轮开机内：   effective = anchorRealtime + (elapsedRealtime − anchorElapsed)
                完全跟随单调时钟，运行期内的任何系统时间修改（向前或向后）一律忽略。
检测到新开机：   anchorRealtime = max(系统时间, lastEffective, 网络时间下界)
                elapsedRealtime 重置，必须重新锚定；max 保证时间永不倒退。
```

监听 `ACTION_TIME_CHANGED` 仅用于立即重算并记录"检测到改时间"事件（不改变结果）。

**网络时间**（尽力而为）：通过 HTTPS `Date` 头取 3 个站点的中位数作为参考；仅在"网络时间明显早于设备时间（> 5 分钟）"时把有效时间**拉回**（只会让锁更严格，不会提前解锁）。响应走 TLS，默认不信任用户安装的 CA。

### 9.3 到期判定

`now ≥ lockedUntil` 才允许解锁，`now` 一律取 `TrustedTime.now()`。UI 倒计时也用它。

### 9.4 存储完整性

`locks.json` 与 `time.json` 用 Keystore HMAC-SHA256 密钥（`samadhi.integrity.v1`，非生物识别绑定）签名。

- 校验失败 → 视为被篡改：抛出 `TamperedException`，UI 显式提示；锁定列表不加载（fail-closed）。
- 目录锁的兜底：每个密文文件头自带 `lockedUntil` 且受 GCM 认证。

### 9.5 时长选项

- **应用锁 / 断网**：1 小时、3 小时、6 小时、12 小时、1 天、3 天、7 天、15 天、30 天、90 天、150 天、365 天
- **目录锁**：1 天、3 天、7 天、15 天、30 天、90 天、150 天、365 天
- 所有类型均支持**自定义日期时间**。

确认前明确提示：到期前指纹与密码均无法解锁。

---

## 10. 守护服务 `GuardService`

前台服务（`foregroundServiceType="specialUse"`，`START_STICKY`）。**仅在有两种需求时运行**：存在网络锁记录，或有一个加解密作业正在执行；两者都没有时必须停止（§8.4）。

| 职责 | 触发 |
|------|------|
| 断网看门狗 | 存在网络锁（生效中或到期未解锁）且 Shizuku 在线时（§8.2） |
| 加解密作业 | 用户通过 Gate 之后启动；串行执行，进度通过通知与 `StateFlow` 暴露 |
| Shizuku 重连 | `OnBinderReceivedListener` → 校准网络锁（挂起由系统保持，不需要重发） |

不需要常驻进程的事件由 `BroadcastReceiver` 处理（系统按需拉起进程，处理完即退出）：

| 事件 | 处理 |
|------|------|
| `BOOT_COMPLETED`、`MY_PACKAGE_REPLACED` | 若存在网络锁 → 启动 `GuardService`（看门狗需重新注册） |
| `ACTION_TIME_CHANGED`、`ACTION_DATE_CHANGED` | 记录一次改时间事件（不影响有效时间） |

进程被杀 → 若服务本该运行，系统重启服务（sticky）→ 从 `locks.json` 恢复状态；作业中断可重入。

---
## 11. UI / UX

Compose + Material 3，中英文资源（默认英文，`values-zh-rCN` 中文），跟随系统深色模式与动态取色。

```
Setup（首次启动）
  欢迎 → 设置密码(≥6位) → 绑定指纹 → 保存恢复密钥 → 完成

Home（三个分区：应用 / 目录 / 网络）
  锁卡片：图标或名称 · 到期时间 · 倒计时 · 状态徽标（守护中 / 已到期 / Shizuku 离线）
  所有类型：到期前无解锁按钮，仅显示倒计时与"延长"
  所有类型：到期后出现「解锁」按钮 → Gate（密码 + 指纹）→ 执行解除；没有自动解除
  FAB「+」→ 选择类型

添加锁
  应用：应用列表(搜索、多选) → 时长 → 警告确认 → 输入密码 → Shizuku 执行 → 校验
  目录：SAF 选择 → 扫描统计 → 时长 → 警告确认 → 密码 → 后台加密(进度)
  网络：时长 → 警告确认 → 密码 → 关闭 Wi-Fi/数据 → 事件驱动看门狗

Gate（底部弹层）
  密码输入 → 指纹 → 成功

设置
  Shizuku 状态与引导 · 修改密码 · 显示恢复密钥 · 恢复访问 · 重置保险库 · 关于(版本/构建戳)
```

Shizuku 未就绪时：展示分步引导（安装 Shizuku → 通过无线调试或 adb 启动 → 返回重试），应用锁与断网不可创建；目录锁不受影响。

---

## 12. 测试策略

| 层级 | 内容 | 运行方式 |
|------|------|----------|
| JVM 单元测试 | KDF、份额与 MK 包裹、文件格式往返（多分块）、篡改/错密钥失败、头部到期时间、`TrustedTime`（注入假时钟：前跳/回拨/重启）、`LockStore` 签名与篡改、命令拼接 | `./gradlew :app:testDebugUnitTest` |
| Instrumented | Keystore 非指纹密钥、`CipherOutputStream` 在真实 Android 上的流式 GCM、`FolderEngine` 基于 `java.io` 的实现往返 | `./gradlew :app:connectedDebugAndroidTest` |
| 模拟器 E2E（仅密码测试模式） | 安装 → 开启测试模式 → 设置 → 目录锁(含 SAF 授权)：验证文件已加密改名、到期前无法解锁、到期后解密还原 → 启动 Shizuku → 应用锁：`dumpsys` 验证挂起、到期后经 Gate 解除 → 断网：`settings` 验证关闭、`svc wifi enable` 后看门狗再次关闭、到期后经 Gate 解除并恢复原状态 | `scripts/e2e.sh` |
| 真实指纹 | 模拟器登记指纹后做一次手工冒烟 | 手动 |

**流程纪律**：每个步骤单测/构建通过后再 commit；E2E 通过后再 push。

---

## 13. CI / CD

`.github/workflows/android.yml`，参照 brook / dsvpn：

- push 到 `master`：单测 → 构建 release APK → 上传 artifact → 滚动 `pre-release` tag 并发布预发布版；
- push `v*` tag：创建正式 GitHub Release 并附 APK 与 `SHA256SUMS`；
- PR：仅构建。

签名：有 `SAMADHI_KEYSTORE_BASE64 / PASSWORD / ALIAS / KEY_PASSWORD` secret 时正式签名，否则使用 debug key（APK 始终可安装）。
版本：tag 构建用 tag 名；master 用 `0.0.0-dev.<run_number>`。应用内显示 `tag-version-hash-date` 构建戳。

---

## 14. 目录结构

```
samadhi/
├── design.md
├── README.md
├── .github/workflows/android.yml
├── scripts/
│   ├── emulator.sh        # 启停专用测试 AVD (samadhi_test)
│   └── e2e.sh             # 端到端自动化
└── android/
    ├── app/
    │   ├── src/main/kotlin/io/github/dongyuwei/samadhi/
    │   │   ├── SamadhiApp.kt · MainActivity.kt · AppContainer.kt
    │   │   ├── crypto/    Crypto · Kdf · FileFormat · FileCrypto · KeystoreKeys
    │   │   ├── vault/     Vault · VaultManager · RecoveryKey
    │   │   ├── time/      TrustedTime · NetworkTime
    │   │   ├── locks/     Models · LockStore · LockManager · Presets
    │   │   ├── gate/      UnlockGate · PasswordThrottle
    │   │   ├── folder/    DocumentStore · SafDocumentStore · FolderEngine
    │   │   ├── shizuku/   IPrivileged.aidl · PrivilegedService · PrivilegedClient
    │   │   ├── service/   GuardService · BootReceiver
    │   │   └── ui/        theme · home · setup · addlock · gate · settings
    │   ├── src/debug/     测试模式 receiver 与调试查询接口
    │   ├── src/test/      JVM 单元测试
    │   └── src/androidTest/
    ├── build.gradle.kts · settings.gradle.kts · gradle.properties
    └── gradle/libs.versions.toml
```

**技术选型**：Kotlin 2.3.20、AGP 9.0.1、Gradle 9.1.0、Compose BOM 2026.03.01（与 brook/dsvpn 一致，本机已验证可构建）、`androidx.biometric:biometric:1.1.0`、`kotlinx-serialization`、`dev.rikka.shizuku:api/provider:13.1.5`。`minSdk 30`、`target/compileSdk 36`。`applicationId = io.github.dongyuwei.samadhi`。

---

## 15. 里程碑

| M | 内容 | 验收 |
|---|------|------|
| M0 | design.md | 本文档 |
| M1 | 项目脚手架，空壳可构建安装 | `assembleDebug` 通过 |
| M2 | 密钥体系 + 文件格式 + 可信时间 + 锁定存储 | 单测全绿 |
| M3 | Gate、Setup、Home、设置（仅密码测试模式可用） | 模拟器可走完设置与解锁 |
| M4 | 目录锁全流程 | E2E：加密/到期前拒绝/到期解密还原 |
| M5 | Shizuku UserService、应用锁、断网锁、守护服务 | E2E：挂起/看门狗/到期后手动解锁 |
| M6 | CI、README、清理 | push 后 CI 产出预发布 APK |

---

## 16. 已知限制与后续工作

1. **关网 + 改系统时间 + 重启** 可绕过时间锁（无服务器的情况下无法彻底防御）。
2. **Shizuku 重启后不在线**：应用锁仍生效（API 36 已验证跨重启），但无法手动解锁；断网看门狗也无法再执行关闭命令（用户可手动打开网络），直到用户重新启动 Shizuku。
8. **网络锁的电池开销**：一个常驻前台服务 + 一个 `ContentObserver`。开销很低但不为零（约与一个常驻通知相当），这是非 root 下无法用系统级限制的代价。
3. **多卡设备**：只关闭默认数据订阅。后续可通过 UserService 内的 binder 调用逐订阅关闭。
4. **卸载 / 清除数据**：目录密钥随之丢失，未解密的文件无法恢复，除非事先导出 `vault.json` 并保存了恢复密钥。后续可提供离线解密工具。
5. **目录锁期间的新文件**：不会自动加密，需要用户打开 samādhi 手动触发（这是为了不在后台持有主密钥、也不做周期任务）。
6. **子目录名** 不加密。
7. **老版本 Android** 未验证挂起是否跨重启；守护服务在 Shizuku 重连时会重新校准。

后续候选：Device Owner 模式（免 Shizuku、可防卸载）、VPN 式断网兜底（无需 Shizuku）、离线解密 CLI、目录锁的应用内预览。

---

## 17. 决策记录

| 决策 | 理由 |
|------|------|
| 用 PackageManager 挂起而非覆盖层 | 系统级、跨重启、不依赖本应用存活；实测可行 |
| 用 UserService 而非 `newProcess` / 反射 binder | `newProcess` 已私有化；系统命令接口跨版本最稳定 |
| 用 SAF 而非 `MANAGE_EXTERNAL_STORAGE` | 无需特殊权限，各厂商 ROM 均可用，授权可持久 |
| MK 与份额解耦（包裹而非派生） | 因子失效后可重新绑定而不重加密数据 |
| 运行期内完全忽略系统时间 | 最强、最简单；NTP 小修正带来的偏差仅秒级且只影响显示 |
| 所有锁到期后都需手动解锁（密码 + 指纹），不自动解除 | 用户要求；解锁始终是一次有意的双因子操作，断网锁的看门狗也保持到手动解锁为止 |
| 加锁仅需密码，解锁需要密码 + 指纹 | 防旁人恶作剧，同时不增加日常摩擦 |
| debug 仅密码测试模式 | 用户要求；release 包不含该代码路径 |
| 看门狗事件驱动而非轮询；无常驻闹钟 | 电池是硬约束；`ContentObserver` 静止时零唤醒 |
| 目录锁新文件仅在前台手动加密 | 后台无法持有主密钥，也不应有周期任务 |
| 到期不做任何自动动作 | 用户要求手动解锁，同时省掉到期闹钟 |
| 单模块手工注入 | 项目规模小，避免框架与构建复杂度 |
