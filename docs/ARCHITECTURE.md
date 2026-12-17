# MiruSync 技术架构

## 当前工程基线

- Android Gradle 工程位于仓库根目录，单模块 `:app`。
- UI 采用 MVVM + 单向数据流：`MainActivity` 负责 Compose 渲染和平台 Activity Result（SAF 目录选择及局域网权限）；`MainViewModel` 暴露不可变 `StateFlow<MainUiState>` 并通过 `MainAction` 处理用户事件；`AndroidSyncRepository` 封装 SAF、Room、SMB 和同步编排。
- ViewModel 使用 `viewModelScope` 执行可取消工作，Compose 使用 `collectAsStateWithLifecycle()` 收集页面状态。用户操作通过 `MainAction` 进入 ViewModel，ViewModel 发布不可变 `StateFlow<MainUiState>`；服务器表单草稿也属于 UI state，手工输入的明文密码不进入持久设置，已保存密码不回填 UI。
- ViewModel 通过构造参数接收 domain 层的 `SyncRepository` 端口，由 `MainViewModelFactory` 注入 Android data 实现；进程级 `SyncRepositoryProvider` 惰性共享 Repository（及其 `BackupDatabase`），避免每个 Factory/ViewModel 重复构造数据库。共享资源不由 ViewModel 关闭。接口使用 `domain.model` 中的应用契约，不暴露 Android Uri、scanner 或 SMB 类型。Compose Screen 只接收不可变 UI state 和 action 回调；Activity 转发选择结果并处理局域网权限，数据层 `SourceSelection` 在 I/O dispatcher 上负责 SAF 读取授权、来源重叠检查与保存。任务 key 由 domain 纯函数统一计算。数据 Repository 将契约映射为 SAF/SMB 实现模型，并把 SMB 结果映射为通用仓库结果。
- `Operation` 表示当前页面唯一在途操作；`Confirmation` 区分普通执行、大量移除二次确认和本地任务移除。设置编辑副本与生效配置分离，取消编辑不改变同步目标。保存设置或变更来源后丢弃扫描及预览；预览重试先使旧计划失效，预览失败/取消及执行完成/失败/取消均不能保留可执行的旧计划。已预览的计划与对应快照作为一对在 `StateFlow.update` 外保存，更新闭包保持纯状态变换。预览与执行可各自使用临时密码或从数据层读取已保存凭据，密码不进入同步计划。
- `SyncExecutor` 直接把平台无关快照和远端清单传给规划器，不复制整批文件元数据。纯 Kotlin `SyncPlanning` 按当前来源筛选任务记录、检查目标根、调用 `SyncPlanner` 并计算确认阈值。`SyncPreviewResult` 包含 `SyncPlan`、文件数阈值和是否创建目标根，回收站数量及二次确认要求由此派生。ViewModel 保留原结果并映射为 UI 状态。预览校验并绑定最新的已持久化扫描 ID，执行消费一次性预览。含回收站操作时在执行锁及配置锁内复扫，按路径与元数据比较文件和目录集合（忽略顺序与新 ID），重读远端和记录并重算整个计划；移除阶段再复核候选，在每次 rename 前重新确认本地证据。锁内使用不再获取配置锁的扫描入口。快照目前也留在 ViewModel 内存，页面只拿简要统计；锁与审批不跨进程。
- **本轮存储方案（待验收）**：Room 通过 KSP 生成数据库和 DAO 实现，新库为 `mirusync-room.db`（v1），无迁移。单任务配置、来源 URI 与可选的密码密文由 SharedPreferences 保存。验证状态见[开发路线](IMPLEMENTATION_PLAN.md#本轮验证与待验收)。
- Kotlin、Jetpack Compose、Gradle Kotlin DSL；namespace 与 application ID 为 `mirujam.mirusync`，`minSdk = 30`、`targetSdk = 37`、Java source/target compatibility 为 11，具体版本以 Gradle 配置为准。
- 依赖版本集中在 `gradle/libs.versions.toml`。SMBJ 0.15.0 当前用于 SMB 连接和文件操作；库能力不等于目标 NAS 已通过实机兼容验证。

## 逻辑组件

```text
Compose UI (MainActivity)
  ├── SAF / local network permission Activity Result launchers
  ├── MainScreen (state rendering + action callbacks)
  └── MainViewModel + StateFlow<MainUiState> + MainAction
       └── SyncRepository (application contracts)
            └── AndroidSyncRepository (composition and data mapping)
            ├── LocalSettingsDataSource → SharedPreferences (configuration, source list, encrypted password)
            ├── PasswordCipher → Android Keystore (AES-256-GCM)
            ├── SourceScanner → SourceScanCoordinator (read-only SAF enumeration)
            ├── SyncExecutor + Room
            └── SmbRemoteStorage (SMBJ 0.15.0)

Room (mirusync-room.db v1)：扫描发现集、成功文件记录、运行历史、文件操作日志与只读对账
```

差异算法不依赖 SMBJ 类型，SMB 调用集中在 `SmbRemoteStorage`。当前实现尚未抽象通用 `RemoteStorage` 接口，也未验证所有 NAS 对 SMB rename/replace 的行为；设备兼容性结论必须通过目标服务器实测后记录。

## 当前规模下的设计取舍

保留单模块、单屏 ViewModel、`MainAction`、只读 `StateFlow`、手动注入和 `SyncRepository` 接口。`SyncPlanner` 处理文件差异，`SyncPlanning` 处理任务范围及批准条件，`SyncExecutionGate` 负责互斥。三者各有独立规则，继续保留。

以下总结本轮取舍及后续方向；验证状态见[开发路线](IMPLEMENTATION_PLAN.md)。

- **来源配置**由 Repository 统一读写。增删操作读取最新配置，串行校验并保存，成功后返回已保存列表。授权状态单独查询，ViewModel 不再传回缓存列表覆盖存储。出现多页面或后台写入后再考虑用 Flow 观察配置和运行记录。
- **快照与模型**在 SAF 边界生成平台无关的 `SyncSnapshot`，保留来源身份、文档标识及可空元数据。预览和执行直接消费快照，打开文件时再解析已持久化的文档 URI。规划只读取所需的元数据字段，执行统一返回 `SyncExecutionResult`。
- **页面状态**让已预览的计划与对应快照一起失效。完整数据留在内部，页面接收摘要和操作明细。加载失败由操作结果决定，提示文本仅供展示。按需提取编辑、确认等事件处理函数和私有 Composable。
- **错误与进度**显式映射协议错误，保留授权失效、目标冲突、计划变化和网络失败等分类。数据层报告阶段与数量，UI 负责文案。大集合统计及映射在后台完成。
- **按需求选型**Room 负责关系数据、约束和事务。配置继续由 SharedPreferences 保存；只有配置需要响应式更新时再评估 DataStore。出现自动同步需求时评估 WorkManager。多个入口复用复杂流程时再提取 UseCase。暂不引入多模块、DI 框架或逐方法转发层。

## 部分来源失败时的仅上传

`SourceScanCoordinator` 保存全配置的本轮尝试，只读取已提交 `COMPLETE` 的发现集；不完整的来源保留 ID、映射及首个原因，不读取部分清单或旧版本。`SyncPlanning` 用显式 `SyncMode` 区分镜像和仅上传，绑定任务、全来源、尝试版本、跳过原因和补传记录。Repository 在执行锁与配置锁内消费批准，复扫并校验参与范围、授权、扫描内容，执行器随后重算远端计划。仅上传不能进入回收分支，发布仍是不覆盖 rename。运行以部分结果或失败收尾；运行摘要保存模式和跳过原因，历史只从 `SUCCESS` 更新完整成功时间。

## 推荐包边界

```text
mirujam.mirusync/
  data/                 SourceScanner、Room 数据库、SMBJ 客户端及 RepositoryResult 映射
  data/repository/      AndroidSyncRepository 与平台数据源适配
  domain/               SyncRepository 端口、同步 planner 与纯 Kotlin 应用契约模型
  ui/                   Compose 页面、MainViewModel、MainUiState/MainAction
  worker/               尚未实现；后续 WorkManager 入口
```

可以按实际复杂度调整包名，但禁止把整个同步流程放入 `MainActivity` 或单个巨大 ViewModel。

## 本地目录访问：SAF 优先

- 使用 `ACTION_OPEN_DOCUMENT_TREE`（Compose 可用 Activity Result 封装）选择用户明确指定的文件夹。
- 成功后以 `takePersistableUriPermission` 保存读取授权。镜像源不请求写授权。保存 tree URI 与展示信息，不把临时路径假设成可重启访问的文件路径。
- 当前通过 `DocumentsContract` 递归查询每层条目，读取 document ID、display name、MIME、size、last modified；大小或修改时间可为空。查询逐层执行，检查 Android `DocumentsContract` 的 `EXTRA_LOADING`、`EXTRA_ERROR`、`EXTRA_INFO` 及 `ContentResolver.EXTRA_TOTAL_COUNT`。存在加载、错误、可能缺项的提示或未知/不匹配总数时要求重扫；不推测 provider 私有分页协议，也无法识别 provider 未报告的遗漏。
- 目录查询核对初始行数、实读行数、结束行数和附加完整性标志。扫描根和子项检查 `COLUMN_FLAGS`，缺失、有非整数或越界值、`FLAG_PARTIAL`、虚拟文档或负大小会使扫描不完整；大小和时间可空，但非空值必须是整数。`SourceScanner.verifiedSize` 在 `ContentResolver.openInputStream` 前和发布前核对单行查询、状态、文档标识、文件名、非目录类型、大小和可空修改时间。不能确定大小时不发布。使用 document URI 读流，不转 `File`，不请求写权限。
- 扫描在 I/O dispatcher 进行；`ScanStore` 以 256 条为批写入文件和目录，最后事务将来源扫描发布为 `COMPLETE`。保留最新尝试及最后成功版本；下次扫描将遗留的 `SCANNING` 标为中断，并清理非当前任务或已移除来源的扫描。历史版本不作为执行证据。规划仍将快照和索引读入内存；已有万级纯 JVM planner 数据，设备端峰值内存未实测。
- 对 SAF 不宣称存在通用可靠的增量目录变更通知。每次同步可重枚举树并与本地数据库比较；重枚举不等于重新传输文件。
- 无法取得修改时间时用大小辅助。当前快速跳过不回读内容，可能漏检同大小、同时间的修改；SHA-256 用于上传校验与回收前核对，尚无可选的全量一致性检查。
- Android 11 对某些位置（例如存储根、部分特殊目录）施加系统选择器限制；遇到不能选择的目录时解释并提供可行路径，不申请 `MANAGE_EXTERNAL_STORAGE` 作为默认绕过方案。
- 不以 MediaStore 作为唯一数据源：它适合媒体索引查询，但本产品必须支持任意非媒体文件。

## 数据层

SharedPreferences 保存一个服务器任务的非秘密配置、可选密码密文和 SAF 来源 URI；Room 保存成功文件记录、扫描发现集、运行摘要和文件操作日志。切换后，旧 SQLiteOpenHelper 数据库 `mirusync.db` 及其 journal/WAL/SHM 辅助文件应原样保留，不打开、不导入、不清理。旧库中的未决操作日志也不得参与恢复或对账；切换后须重新扫描，不能凭保留的来源配置认领远端文件。

「记住密码」默认关闭。勾选后保存时，`PasswordCipher` 使用 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 内的 AES-256 密钥，以 GCM 和提供程序生成的随机 IV 加密密码。版本化密文和 IV 与服务器配置在同一次提交中写入；AAD 绑定主机、端口、账号及域。不记录明文、不回填 UI、不跨配置使用旧凭据。取消勾选并保存或移除任务都会清除密文；解密失败不尝试连接，可重新输入或更新保存的密码。不要求生物识别，不实现后台同步。

建议持久化的文件记录字段：`taskId`、`sourceId`、规范化的 `relativePath`、可选 URI/document ID、可空 size、可空 modified time、可空 SHA-256、上次成功上传时的源快照、远端相对路径、最近一次完整扫描标识及状态。首版可沿用目标 `task_key`，以 `(task_key, source_id, path)` 唯一标识记录，另行检查同一目标下跨来源的路径冲突。`source_id` 在添加来源时生成并持久化。配置、扫描、历史记录和执行校验使用同一标识。新库中无法确认归属的记录仅保留为只读历史，禁止据此覆盖或移除。大小、时间和路径信息不能单独证明内容绝对相同；规划器须清晰区分“快速元数据策略”和“内容校验策略”。

`LocalSettingsDataSource` 在配置锁和 I/O dispatcher 内用 `commit()` 保存，磁盘提交失败后当前实例拒绝再信任内存中的设置。选择器返回后先在 UI 确认映射，再校验并持久化；重新授权须在最新配置中匹配 URI、ID 和别名。移除任务比对用户确认的配置与来源集合后，一次提交移除相关键，再尝试释放读授权，不访问远端。`allowBackup=false`，并在 `backup_rules.xml`、`data_extraction_rules.xml` 排除数据库与偏好设置；不能据此保证所有厂商换机工具的行为。

旧版 SQLite v6 迁移保留旧运行，未绑定目标的旧行不进入当前目标历史。v7 为 `runs` 增加可空 `finished` 与 `problem_path`，不推测旧时间或路径。这些迁移仅适用于旧版。

在 Room 新库中，`RunHistory` 依 `task_key` 和插入顺序取最近 20 条，另查最后一次成功的完成时间；时间只展示，不参与批准或排序。`OperationJournal` 保存任务、来源、正式与暂存路径、校验摘要和阶段；先持久化 rename 意图，收到服务器确认后再以单一事务提交成功索引与完成阶段。进程首次访问同步索引或运行记录时将遗留 `RUNNING` 标为 `INTERRUPTED`。保存目标或取消执行后刷新目标历史。历史详情在 I/O dispatcher 查询当前目标与指定运行的文件操作日志，按插入倒序每页至多 50 条，不读取摘要字段（SHA-256）、不连接 SMB、不改变操作状态，也不需要迁移。分页只保留当前页，不在 UI 中驻留整个日志。启动不解密凭据、也不自动连接；通过连接测试、预览或执行入口连接当前目标后，只读核对未完成操作。

## 路径与安全

- 远端路径使用组件列表或专门类型构造，不能把用户输入直接拼入协议路径。拒绝绝对路径、`.`、`..`、NUL 和 SMB 分隔符注入，处理 Unicode 和大小写碰撞。
- `pathKey` 只用于冲突检测：ASCII 小写，非 ASCII 经大小写转换及 NFC 比较。保留原始名字，不等同所有 NAS 的比较规则。目标根排除内部目录名，拒绝尾点、尾空格、控制字符及 SMB 特殊字符。列目录逐层开句柄检查重解析点，并直接遍历目录句柄；源与远端均不猜测非法路径的替代名称。
- 任务拥有一个明确的远端根。所有 list/write/move/delete 必须验证目标仍位于该根内。
- 凭据不进入日志。错误信息可显示主机和 share 名，但避免泄露账号秘密。
- SMB 只在用户配置的可信网络中使用。面向公网远程访问建议用户使用 VPN；不要建议直接暴露 TCP 445。

## 并发与任务执行

- 当前单任务由进程共享的 `AndroidSyncRepository` 在 `execute` 入口使用非排队 `Mutex.tryLock` 互斥：并发调用立即返回 `BUSY` 中文失败，不进入执行器，也不写运行记录或访问远端；调用方需重新预览后主动重试。锁持有至执行及其取消清理结束，finally 释放；这仅覆盖当前进程，不提供跨进程或进程死亡恢复保证。
- SAF I/O、哈希、SMB I/O 不运行在主线程。执行循环在文件操作边界检查协程取消；SMBJ 调用是同步阻塞调用，取消不保证即时中断当前网络操作，需结合客户端超时和资源关闭处理。
- 大文件以 128 KiB 应用缓冲区读流；SMBJ 配置 60 秒读、写、事务及 socket 读取超时，不保证 TCP 建连或取消总时长。运行中传输失败停止，不自动重试或重放不确定写入。`SyncExecutor.Run` 每次独立计数；`SMB2Writer` 的同步进度回调按写响应累计字节，发布和回收仅在服务器确认且本地事务成功后计件。
- `withSmbSession` 在 I/O dispatcher 内按一次测试、一次预览或一次执行分别创建客户端，单次作用域内串行复用连接、会话与 `DiskShare`，不跨操作留存密码或句柄。禁用目录租约，回收阶段重新打开目录枚举，不复用预览清单。共享、连接由 `use` 关闭，最后擦除应用的密码副本并关闭客户端。SQLite 写入异常不会被当作成功的传输。
- Android 17 局域网限制参见 [Android 官方说明](https://developer.android.com/privacy-and-security/local-network-permission)。当前 target 37；`MainActivity` 在 API 37+ 的 SMB 入口检查并按需请求 `ACCESS_LOCAL_NETWORK`，Repository 在连接和配置复核时再检查。要求新授权时丢弃可执行预览，授权回调只提示用户重试；本地设置和扫描不依赖该权限。该策略面向局域网 NAS，也会要求通过 VPN 或其他地址访问的用户授权，实机待验。
- 核对依据：本地 SDK 37.2 `DocumentsContract`、`SharedPreferences`、`FullBackup` 源码，以及 [SMBJ 0.15.0 发布源码](https://repo.maven.apache.org/maven2/com/hierynomus/smbj/0.15.0/smbj-0.15.0-sources.jar) 与 POM（Apache-2.0）。`SmbConfig` 默认列出 SMB 2.0.2、2.1、3.0、3.0.2、3.1.1；Android 分支默认注册 NTLM，不据此承诺 Kerberos、协商版本、加密或特定 NAS 可用。
- 前台可见的手动长任务应遵从目标 SDK 的后台/前台服务规则；后台定时功能后续用 WorkManager，WorkManager 不承诺准点运行。不要把任务计划和 UI 生命周期绑定。
- 上传采用远端临时文件，成功并验证后才发布最终路径；正式发布仅允许不覆盖 rename：SMBJ 0.15.0 的 `FileRenameInformation` 无法将替换绑定到已验证的目标对象。现有目标即使哈希与同来源记录相符亦保留并报冲突。设备/NAS 分享模式及 rename 行为待实测。
