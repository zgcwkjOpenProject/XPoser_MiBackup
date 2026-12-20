# AGENTS.md — 给接手的 AI

本文件给后续 AI 助手接手开发时阅读。项目介绍、编译方式、依赖见 `README.md`，这里只写**读代码读不出来、但改坏会直接让用户备份失败**的内容。

- 回答用中文，先给结论再说细节；不确定就核实，不要猜。
- 仓库根是本目录，Gradle 工程在 `src/`，所有 `gradlew` 命令在 `src/` 下执行。
- 改动前先读"核心原则"，改完必须按"验证流程"在真机上验证。

---

## 1. 核心原则（最重要）

**不 hook、不猜测、不反射小米备份 App（`com.miui.backup`）内部任何混淆字段 / 方法 / 参数。**

模块只允许在这几个公开边界上工作：

| 边界 | 位置 | 说明 |
|---|---|---|
| DFS AIDL 接口 | `IDistFileClientKit`、`IConnectionListener`、`IDeviceStateListener`、`IFileOperationProgressListener`（`com.xiaomi.dist.file.client.common`） | 模块用动态代理伪造整个 Binder，按方法**参数签名**分发；签名相同的方法再按接口方法名区分。接口方法名是 SDK 自带的混淆名，随 SDK 发布、不受备份 App 编译影响，**允许直接写在代码里** |
| Android framework 公开 API | `View.setOnClickListener`、`NotificationManager.notify`、`PackageManager.getPackageInfo`、`Activity/Fragment.onCreate(Bundle)` 等 | 名字永不混淆 |
| 备份 App 自己的 AIDL 接口方法名 | `abortNASTask`、`stopNasTransferTask`、`onItemTaskStart`、`registerObserver` 等 | 来自 `.aidl`，未被混淆 |
| 资源 ID 名 | `button_finish`、`button_exit` 等 | `getResourceEntryName` |
| 完整类名 | `com.miui.backup.nas.NASTransferService$NASTransferServiceStub` 等 | 类名在本 App 中未被混淆 |

**禁止的做法**（之前尝试过并造成过"连接异常"故障，已全部回退）：

- 把猜出来的混淆名写进代码（如 `c`/`e`/`f`、`O1`、`n1`、`b`/`j`），备份 App 内部方法一律只认可读名。
- 按类型扫描字段后"写第一个为 null 的 String 字段"之类的兜底。
- 直接读写 `DistFileClientService` 的 `connected` / `tempPath` / `mDistFileClient` 等内部字段。唯一例外是 `connectType`，见第 5 节。

**允许的做法**：

- 备份 App 的方法用 `ReflectHelp.find / hookAll / call` 定位：可读名优先，签名兜底，签名歧义时拒绝选择并记日志。当前只剩 `NotificationUtils` 的 3 个通知 builder 在用。
- SDK AIDL 接口回调直接 `Class.getMethod` 按接口方法名取（见上表），不经 `ReflectHelp`。
- 按类型定位字段时**必须是唯一的**，出现多个候选就放弃并记日志（见 `BackupHook.findTaskList`）。
- 找不到方法时：记一条日志、功能静默失效，**不要**为了"让它生效"去猜名字。

### 为什么可以这样

小米备份 App 自己会在连接回调里维护全部内部状态。模块只要把 AIDL 边界上的 `connect` / `getDeviceList` / `getSharePathInfo` 答对，原生就会自己走完：

```
NASHomeActivity.onCreate(bundle)
  → DistFileClientService.I(deviceId)            设备 ID
  → r()  initDistFileClientService               起 thread
      → m()  filterNotSameWLAN                   调 AIDL getDeviceList
      → o(1)                                     调 AIDL getSharePathInfo
      → i.b(deviceId, j)                         调 AIDL connect
          → 模块 sendMockConnectResult → listener.D1(deviceId)
          → SDK DeviceConnector 置 CONNECTED → 回调原生 j.b()
              → f1768c=true, f1773h=client, f1771f=…/AllBackupTemp/<deviceId>
```

以上链路在真机日志中逐行验证过（2026-12-19，`com.miui.backup` 7.2.1.3-OS4）。任何"替原生置位"的反射都是多余的。

---

## 2. 代码与注释规范

通用注释偏好与 `D:\Users\zgcwkj\Source\Repos\ScrcpyNasGo\AGENTS.md` 的「注释规范」一致，与 Java 相关的条目已摘录如下，不必再去读它。其中**「函数注释按 GoDoc 习惯以函数名开头」是 Go 专属要求，Java 不适用**。

### 注释内容

- 注释全部用**中文**，用一句简短陈述句说明**做什么或为什么**，用自然中文叙述，不以方法名开头，也不复述方法名能看出来的信息。现有例子："恢复列表会同步检查本地临时目录，这里直接补齐它要解析的临时目录路径"、"原回调会投递UI更新，这里再投递一次滚动，避免刷新和滚动顺序相反"。
- 注释只描述功能，不写具体数值（尺寸、超时、线程数、默认值等由代码决定），改取值时不必连带改注释。
- 不为显而易见的赋值、分支或语法添加注释；行内 `//` 只解释"为什么"，并发、协议、资源释放和兼容逻辑要说明不变量或原因。现有例子："写成功后同步刷新缓存，避免按mtime/size无法感知同长度内容的覆盖写"、"OkHttpClient内部持有连接池/线程池，必须全局复用，否则每次new都会额外创建资源泄漏"。
- 涉及原生行为时写明依据，例如"原生在发 end 之前自己通过 DFS 上传 descript.xml"。
- 注释必须与实现一致；修改行为、默认值或生命周期时同步更新受影响的注释。
- 注释末尾不加句号、叹号等中英文标点，中间可以正常使用标点。
- 代码和注释只记录实际行为、必要约束和维护信息，不写推测、测试过程或未完成计划。

### 注释位置与形式

- **每个方法都必须有 Javadoc，包括内部类和匿名类里重写的方法**，一句话即可。现有代码就是这样做的（全仓库 485 处 Javadoc，连匿名 `XC_MethodHook` 的 `beforeHookedMethod` 也有）。例如：

  ```java
  XposedHelpers.findAndHookMethod(View.class, "setOnClickListener", View.OnClickListener.class, new XC_MethodHook() {
      /**
       * 关闭按钮绑定监听时替换为代理监听，避免依赖混淆方法名
       */
      @Override
      protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
          ...
      }
  });
  ```

- Javadoc 只写一句简短陈述句，不展开成多段，不用 `@param` / `@return` / `@throws`（全仓库仅 4 处，新代码不新增）；具体逻辑不写进 Javadoc，写到方法体内对应代码行的 `//` 注释。`/** xxx */` 单行形式和分三行的形式都有，跟随所在文件。
- 常量和重要字段按需加中文注释，写在声明上一行；**不用行尾注释**（全仓库只有 1 处 `// 1MB`）。
- 大段分段用 `// ========== 名称 ==========`，`comm/` 下各协议实现文件都按"连接构造 / 通用操作 / 上传 / 下载 / 辅助方法"分节。
- 改动覆盖到的文件，顺手补齐其中原本缺失的注释。

### 代码风格

- 使用 `var` 声明局部变量（Java 10+），现有代码几乎全部如此。
- 异常统一走各文件底部的私有 `logError(String message, Throwable e)`，消息用英文短句加方括号上下文，例如 `"mock list failed"`、`"listAndDownloadXml descript failed [dir=" + dirName + "]"`。
- 备份 App 的反射调用统一通过 `ReflectHelp`，不在业务代码里直接 `getDeclaredMethod` / `getDeclaredField`；SDK AIDL 接口回调按第 1 节直接 `Class.getMethod`。
- Hook 失败只记日志、不抛出，保证不影响原生流程：`try { ... } catch (Throwable e) { logError("... failed", e); }`。
- 日志标签统一 `TAG = "XpMiBackup"`。
- 字符串、资源名、`Toast` 文案的新增要同时补 `values/strings.xml` 和 `values-en/strings.xml`。
- 缩进 4 空格，行尾跟随所在文件（正式库是 LF，`git diff` 的 "CRLF will be replaced by LF" 提示可忽略）。

### 修改现有代码时

- 最小改动，不顺手重排无关代码、不改无关注释的措辞。
- 删除一段逻辑时，连同只服务于它的私有辅助方法、常量、import 一起删；拿不准是否有其他调用方就全局搜一遍。

---

## 3. 仓库地图

```
XPMiBackup/
├── AGENTS.md            ← 本文件
├── README.md            项目介绍 / 编译 / 依赖
├── imgs/                截图
├── plugins/             自定义 HTTP（protocol=custom）的 JS 脚本示例与说明
└── src/                 Gradle 工程
    ├── build_install.bat   一键构建+签名+安装（未经完整验证，建议手动执行各步）
    └── app/src/main/java/com/zgcwkj/
        ├── comm/
        │   ├── ReflectHelp.java       反射工具：可读名优先、签名兜底，只剩 findAll / find / hookAll / call
        │   ├── ConfigHelp.java        配置：/sdcard/MIUI/backup/config.ini，每行 key=value
        │   ├── CloudFileHelp.java     协议门面：切片、合并、清理旧备份
        │   ├── SmbFileHelp.java / WebdavFileHelp.java / CustomHttpFileHelp.java
        │   ├── LocalBackupFileHelp.java  /sdcard/MIUI/backup/AllBackupTemp/ 的读写
        │   ├── LogHelp.java           logcat 标签 XpMiBackup；log_enabled=true 时写 /sdcard/MIUI/backup/logs/<日期>.log
        │   └── ProgressCallbackHelp.java  按 AIDL 接口名 Y0 / D0 / l0 向原生回调上传进度
        └── xpmibackup/
            ├── XposedEntry.java       入口：settings → SettingsHook；backup → BackupHook+AutoBackupHook+AIDLHook
            ├── hook/
            │   ├── AIDLHook.java      DFS AIDL 伪造（核心，约 1100 行）
            │   ├── BackupHook.java    完成按钮、通知、取消清理、进度列表滚动
            │   ├── AutoBackupHook.java 自动备份设置页注入与调度
            │   └── SettingsHook.java  设置页入口 + 智能存储放行
            └── ui/                    模块自己的配置界面（普通 Android Fragment）
```

Xposed 作用域只有两个包：`com.android.settings`、`com.miui.backup`。

### AIDLHook 分发规则（`handleAidlMethod`）

按参数签名匹配，顺序敏感，改之前先对照：

- `(String, IConnectionListener)` → `connect`
- `(DeviceFilter, IDeviceStateListener)` / `(IDeviceStateListener)` → 注册设备状态监听
- `(DeviceFilter, ResultReceiver)` → `getDeviceList`
- `(String, ResultReceiver)` → `getSharePathInfo`
- 签名相同时再按 SDK 接口方法名区分（`Method.getName()`）：`(String, String, ResultReceiver)` 名为 `i0` 按 list、`f0` 按 exists 处理，其余返回成功；7 参数的 `(String, String, PFD, String, long, IFileOperationProgressListener, int)` 名为 `G0` 时下载，**否则一律按上传处理**
- `(String, String, String, String, IFileOperationProgressListener)` → 远端到远端，直接回成功
- `hookBinderProxyTransact` 对 `BinderProxy.transact` 的 one-way 事务按 code `1/6/7/9/16/22` 短路

路径转换：原生传给 AIDL 的路径形如 `.AllBackup/<备份目录>/xxx`，`normalizeRemotePath` 去掉 `.AllBackup/` 前缀再拼上用户的 `backup_path`。原生 `q()` 会把 `PathInfo.d()`（模块置为空串）拼在前面，所以到达 AIDL 时已经带 `.AllBackup/`，不需要再猜。

---

## 4. 验证流程（改完必须做）

设备：Xiaomi 2211133C / Android 17 / KernelSU，`adb -s 192.168.68.129:5555`，已装 LSPosed，模块已启用。

```powershell
# 在 src/ 下
.\gradlew.bat compileDebugJavaWithJavac assembleRelease --console=plain -q

# 签名（密钥和口令都不在仓库里，口令向用户索取）
& 'D:\Application\Android\AndroidSDK\build-tools\36.0.0\apksigner.bat' sign `
  --ks 'D:\Application\Android\zgcwkj.jks' --ks-pass pass:<口令> --key-pass pass:<口令> `
  app\build\outputs\apk\release\app-release-unsigned.apk

adb -s 192.168.68.129:5555 install -r app\build\outputs\apk\release\app-release-unsigned.apk
adb -s 192.168.68.129:5555 shell "am force-stop com.miui.backup; am force-stop com.android.settings"
```

**真机备份需要用户手动点**：设备有安全锁屏，`NASHomeActivity` 会拉起系统密码确认页，adb 无法代替输入。让用户：设置 → 云备份助手 → 立即备份，**只勾"短信、联系人、通话记录"那一组**（不做全量）。

### 取日志

```powershell
# 临时开文件日志（验证完务必还原，见下）
adb shell "cp /sdcard/MIUI/backup/config.ini /sdcard/MIUI/backup/config.ini.prelog && sed -i 's/^log_enabled=.*/log_enabled=true/' /sdcard/MIUI/backup/config.ini"
adb logcat -c

# 模块日志
adb logcat -d -v time -s XpMiBackup:V
# 原生 DFS 日志（标签带前缀 "Backup:"，按短标签过滤会漏掉）
adb logcat -d -v time | Select-String 'DistFileClientService|DeviceConnector|DistFileClientImpl.*onFinish|NASBackupActivity'

# 还原
adb shell "cp /sdcard/MIUI/backup/config.ini.prelog /sdcard/MIUI/backup/config.ini && rm /sdcard/MIUI/backup/config.ini.prelog; rm -f /sdcard/MIUI/backup/logs/*.log"
```

**备份成功的标志**：原生日志出现 `connect successdeviceId: <id>`，随后每个文件 `DistFileClientImpl: onFinish: id = …, code = 0`，最后是 `descript.xml` 和 `end` 两个文件也 `code = 0`。模块侧 `E/W` 级别日志应为 0 条。

点"完成"后原生日志会打两条 `cancel upload … taskItem为空`，属正常清理，不是错误。

**恢复成功的标志**：`BRService: prepareNASRestore` → `DistFileClientImpl: download, localPath: …/<备份目录>/<应用>.bak` → `onFinish: … code = 0` → `NASTransferService: restore file finished, verify md5` → `BRService: Restore One, result success`。模块侧只应有一条 `chunk manifest not found, fallback to single file` 的下载提示。

NAS 端备份落盘在电脑 `E:\miback\MIUI\backup\<yyyyMMdd_HHmmss>\`，每个目录里应有应用的 `.bak`、`descript.xml` 和 0 字节的 `end`，可以直接在电脑上核对。模块按配置 `backup_max`（默认 5）只保留最新的若干个目录，旧目录会在下一次备份后被删掉。

NAS 自动备份不必等定时：先打开一次"更多设置"页让模块注册 Job，再执行 `adb shell cmd jobscheduler run -f com.miui.backup 103`。HyperOS 上强制运行可能延迟一两分钟才真正执行，不要立刻判定失败。

---

## 5. 已核实的事实（不要重复踩坑）

- **`descript.xml` 由原生自己上传**（`NASTransferService.J1()`），在 `end` 之前。模块不要再补传，否则会出现 `file not found`。
- **`button_finish` / `button_exit` 都被 `BackupHook.CloseClickListener` 整体替换**，目的是不跳回 `NASHomeActivity`（有密码页）。原生 `button_finish` 会调 `NASBackupDataBase.g()`（重建 NAS 任务表）+ `stopService`，替换后这两步被跳过，但进程 250ms 后被杀，实测不影响备份。**不要改成"先跑原生监听再关任务栈"**——那会触发 `startActivity(NASHomeActivity)` → 密码页，无法保证被压住。已试过并撤回。
- **`button_exit` 的 `n1()` 只是 `unbindService` + `unregisterFakeListener`，不是中止任务。** 真正的中止是 `button_cancel → i1() → Y0() → abortNASTask`，`BackupHook.hookNasAbort` 挂在那里。
- **`connectType`（`f1770e`）原生只置位不复位**：`AutoBackupService` 自动备份时置 1（自动），备份结束后进程内不再复位；而 `NASHomeActivity.u1()` 只要看到它是 1 就整段跳过，连 `g1()` 里的锁屏密码确认（`MiuiConfirmCommonPassword`）都不拉起，表现为「跑过一次自动备份后，手动进备份页不再问密码」。模块在 `NASHomeActivity.onCreate` 前置 hook 里，当 `NASTransferService` 没在跑且本轮自动备份不在校验窗口内时把它复位成 0，走回原生密码流程。定位方式不写混淆名：静态无参且返回自身的方法取单例，该类唯一的 `int` 实例字段即连接类型，候选不唯一就放弃并记一次 W 日志。
- **`DistFileClientService.r()` 由原生自己调用**（`NASHomeActivity.onCreate` / `BackupProvider.S` / `AutoBackupService`），模块调它是重复初始化。
- **恢复列表**（`BackupLoader.NasBackupsLoader`）读 `tempPath/<备份目录>/descript.xml`，`tempPath` 由原生在连接成功时置为 `/sdcard/MIUI/backup/AllBackupTemp/<deviceId>`。模块的 `prepareDfsRestore()` 在连接成功后把云端 `descript.xml` 预下载到该目录——这是模块**唯一**需要主动做的连接后动作。
- `XposedEntry.cleanupTempDirs()` 在 `com.miui.backup` 每次启动时清空 `AllBackupTemp/` 下所有内容。这是有意的（清上次残留），但若上一个备份进程未完全退出，可能删到正在用的文件。
- `WebdavFileHelp` 信任所有 TLS 证书、hostnameVerifier 恒 true，是刻意为内网自签名服务设计的，注释里有说明。
- `proguard-rules.pro` 只有 `XposedEntry` 的 keep 规则；`minifyEnabled false`，当前不生效。
- **自动备份的 `com.xiaomi.station` 安装检查**：`AutoBackupService.f()` 在 `onStartJob` 第一步用 `PackageManager.getPackageInfo` 判断，未安装直接返回。模块用 `hookAllMethods` 挂在实现类 `ApplicationPackageManager` 上只对该包名放行——**挂在抽象类 `PackageManager` 上拦不住子类重写的方法**，已踩过。副作用是原生 `NotificationUtils` 取该包图标时 `getApplicationInfo` 仍抛 `NameNotFoundException`，原生已 try/catch，无害。
- **自动备份的低电量门禁保持官方逻辑，不要绕过**：7.2.1.3 原生 `NASBackupUtils` 按"未充电且电量偏低"跳过 NAS 自动备份，用户已确认这是期望行为。模块曾有一个绕过它的 hook，所指方法在新版已不存在，已删除；不要再加回来。
- **NAS 恢复页原生没有删除功能**：删除入口（`BatchDeleteBackupTask`、`delete_backup_title`）只在本地备份的 `LocalRestoreListFragment` / `LocalBackupManagerFragment` 里，`NASRestoreFragment` 没有任何长按或多选逻辑。用户已确认不打算给模块加这个功能；NAS 端备份数量由 `backup_max` 轮替控制。
- **设置"备份与恢复"页的"智能存储"组**：是否显示取决于 `BackupNasDeviceProvider` 返回的设备列表是否非空（空则整组隐藏），`isSupported` 放行只是前提。该 provider 运行在 `com.miui.backup` 进程，hook 必须放在 `BackupHook` 里挂 `query` 的两个重写，返回配置里的 `device_id` / `device_name`。**在设置进程里 `findClassIfExists` 这个类永远找不到**，已踩过。
- **NAS 自动备份的日期、时间、项目三行在开关关闭时必须禁用**，和原生本地自动备份保持一致。用户明确要求保持这个行为，不要为了"首次开启时没有项目可选"去放开项目行。
- **`force-stop com.miui.backup` 会清掉它的全部 JobScheduler 任务**（含 NAS 自动备份 Job）。打开一次"更多设置"页，模块会重新排。
- 用 `cmd jobscheduler run -f com.miui.backup 103` 可以不等定时直接触发 NAS 自动备份，不需要用户操作。
- 进入 NAS 主页时，原生会自己通过 AIDL 下载最新两个备份目录的 `descript.xml`（恢复任务提示用），模块 `mockDownload` 从 NAS 取回应答。模块日志里因此会在 `prepareDfsRestore` 的预下载行之外再多出成对的 `chunk manifest not found, fallback to single file`，并各跟一条 AIDL `onFinish code = 0`，属正常。

### 关于 jadx 产物

`src/app/build/test/jadx_all/sources/` 下有 `com.miui.backup` 7.2.1.3-OS4 的反编译源码（被 `.gitignore` 忽略，不入库）。核对原生行为时用它，但注意：

- jadx 显示的 `f1768c` / `f1770e` / `f1771f` **不是真实字段名**，真实名是单字母 `c` / `e` / `f`（文件头有 `renamed from: c` 注释）。这正是"猜混淆名"不可靠的原因。
- `BackupLoader.NasBackupsLoader.g()` 反编译失败，只能看 smali。

---

## 6. 工作区状态（2026-12-20）

- 本轮改动见下表。用户要求：**提交必须经其明确确认**，不要擅自 `git commit`。
- 设备上安装的是当前工作区构建（versionName 1.7 / versionCode 261220）。**已真机验证**：用 `cmd jobscheduler run -f` 触发的两次 NAS 自动备份、用户手动执行的备份（短信、联系人、彩信、通话记录）、以及从 NAS 恢复通话记录，均走通（备份各文件 `onFinish code = 0` 后 `entering FinishState`；恢复 `Restore One, result success`），NAS 端目录内容完整；模块日志 E/W 为 0。自动备份设置页三行的右箭头、设置"备份与恢复"页的"智能存储"组均已确认显示。
- 2026-12-20 复查后的修订（`SettingsHook` 摘要 key 前缀、若干 try-catch、`AutoBackupHook` 触发窗口收敛、`CustomHttpFileHelp` 响应关闭、`ProgressCallbackHelp` 日志分级）已装到设备，待用户复验设置页描述与自动备份设置页。
- 2026-12-20 「手动进备份页不再问密码」已修复并真机验证：根因是 `connectType` 残留（见第 5 节），模块在进入 NAS 页时按类型定位复位，日志出现 `NAS connect type reset to manual before NAS home`，随后原生正常拉起 `MiuiConfirmCommonPassword`。验证时注意**装完模块必须 `force-stop com.miui.backup`**，否则备份进程里还是旧代码。
- 设备上的 `/sdcard/MIUI/backup/methods.json` 及其备份文件已删除，模块不再读取任何方法名清单。
- 模块对备份 App 内部混淆名**零依赖**；代码里仅剩 SDK AIDL 接口名（见第 1 节）。

本轮提交的改动摘要：

| 文件 | 改动 |
|---|---|
| `AIDLHook.java` | 删除全部 `DistFileClientService` 内部字段反射，新增 `prepareDfsRestore()`，删除重复上传 `descript.xml`；同签名 AIDL 方法改为按 SDK 接口名直接分发，修复了连接失败回调走错方法的问题 |
| `ProgressCallbackHelp.java` | 进度回调改为按接口 `getMethod` 直取，不再经过清单 |
| `ReflectHelp.java` | 删除整个候选名清单机制（`methods.json` 读写、合并、内置清单），只保留 `findAll / find / hookAll / call` 通用反射工具 |
| `AutoBackupHook.java` | `hookNasHomeWorkingCheck` 改挂 `onCreate(Bundle)` 并在进入 NAS 页时复位残留的 `connectType`；运行标记改为直接写 `SharedPreferences`；station 安装检查改为 hook `ApplicationPackageManager.getPackageInfo`；设置页右箭头改为 androidx `setIntent`；删除旧版 Intent 补 extras、项目缓存、`lowBattery` 等已失效的逻辑 |
| `BackupHook.java` | `findTaskList` 按类型唯一定位；删除已失效的 `itemStart` hook 与 `notifyNasItemTaskStart` 整条链；新增 `hookNasDeviceProvider` 在备份进程提供智能存储设备列表；NAS 进度通知标题替换改为按签名定位；`findStaticBuilder` 按类型唯一定位 |
| `CloudFileHelp.java` | 删除无调用方的 `downloadFromCloud`、`readBackupXmls`、`remotePathFromRestoreLocal`、`upload` |
| `SettingsHook.java` | `deviceId == null` 保护；删无用 import；删除设置进程里永远找不到类的死 hook `hookBackupNasDeviceProvider`；`hookSmartStorageSummary` 修正 Preference key 前缀并补 try-catch |
| `proguard-rules.pro` | 替换为 `XposedEntry` 的 keep 规则，原内容是其他项目的 |
| `ConfigHelp.java` | `save()` 改返回 boolean |
| `CustomHttpFileHelp.java` | 脚本缓存成对更新；异常时关闭响应；默认脚本读取失败不污染缓存；`httpRequest` 读完即关闭响应 |
| `SmbFileHelp.java` | `SmbSession` 持有 client，失败/关闭时释放 |
| `DeviceConfigFragment.java` / `ServiceConfigFragment.java` | 保存失败提示；SMB 端口校验；连接测试前在主线程取 Activity |
| `values/strings.xml` / `values-en/strings.xml` | 新增 `toast_config_save_failed`、`toast_invalid_smb_port` |
| `build.gradle` | 版本号 `1.7` / `261220` |

---

## 7. 已知但未处理的问题

按优先级排列，处理前先确认用户是否要求：

1. `BackupHook` 替换 `button_finish` 跳过了原生 `g()`（重置 NAS 任务表）。要修需 hook `ProgressPageFragment.X0` 内的 `startActivity`，但 `X0` 是混淆方法名，与核心原则冲突，暂不处理。
2. `BackupHook.hookNasTransferListener` 依赖匿名内部类名 `ProgressPageFragmentBase$1`，该名字随编译顺序变化，脆弱。可改为按 `onItemTaskStart(String, int)` 签名在 `ProgressPageFragmentBase` 的内部类里定位。
3. `LogHelp.isFileLogEnabled()` 每写一条日志都重新读盘解析 `config.ini`，热路径（上传进度高频）开销大。应改读 `ConfigHelp.getString("log_enabled")` 走缓存。
4. `ConfigHelp` 缓存按 `mtime + length` 失效，同秒内等长修改会读到旧值；模块配置界面与备份进程是两个进程，界面保存后备份进程的缓存不一定立刻失效。
5. `SmbFileHelp` 用默认连接超时，慢速 NAS 可能偏短，可考虑显式 `withTimeout`。
6. `build_install.bat` 没有用脚本本身完整跑通过，目前都是手动执行 apksigner + adb。
7. SDK AIDL 同签名方法只能按接口名区分，这些名字散落在 `AIDLHook`（`G0` / `i0` / `f0` / `D1` / `o1` / `K`）和 `ProgressCallbackHelp`（`Y0` / `D0` / `l0`）两处。若 SDK 重新混淆需改代码重编译，可考虑集中成一组常量。
8. `AutoBackupHook.getDeclaredServiceMethod` 直接用 `getDeclaredMethod`，没有走 `ReflectHelp`——这里必须限定"只取目标类自己声明的方法"，否则会挂到 Service 基类影响其它服务。若要用 `ReflectHelp` 需给它加一个只查自身声明的入口。
9. `AutoBackupHook` 里 Preference 用的中英文文案走 `localizedText(zh, en)` 硬编码，没有进 `values*/strings.xml`，因为 Preference 用的是备份 App 的 context，取不到模块资源。
10. `BackupHook.hookNasDeviceProvider` 只按方法名和返回类型挂 `query`，没有按 URI 分流。该 provider 目前只服务设备列表查询，若将来出现别的 URI 需要按 `uri.getPath()` 过滤。
11. `AIDLHook.invokeDeviceState` 用运行时类 `deviceInfo.getClass()` 做 `getMethod("K", ...)` 精确匹配参数类型，SDK 若改成返回 `DeviceInfo` 子类会失配，需要改成按接口声明的方法名取方法再校验唯一参数类型。
12. `ServiceConfigFragment` 的配置写入（`ConfigHelp.save`）在主线程执行，文件只有几百字节，暂不处理。
13. `AutoBackupHook.resetAutoConnectTypeIfIdle` 靠「静态无参且返回自身的方法」和「唯一的 `int` 实例字段」定位 `DistFileClientService` 的单例与连接类型。备份 App 版本升级后这两个条件可能不再唯一，届时只打一条 W 日志、复位失效，表现为「跑过自动备份后手动进备份页不问密码」，排查时先看有没有 `connect type field is not unique` / `singleton method is not unique`。
