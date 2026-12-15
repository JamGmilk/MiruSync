# MiruSync 技术架构

## 当前工程基线

- Android Gradle 工程位于仓库根目录，单模块 `:app`。
- UI 采用 MVVM + 单向数据流：`MainActivity` 负责 Compose 渲染和平台 Activity Result（SAF 目录选择）；`MainViewModel` 暴露不可变 `StateFlow<MainUiState>` 并通过 `MainAction` 处理用户事件；`AndroidSyncRepository` 封装 SAF、SQLite、SMB 和同步编排。
- ViewModel 使用 `viewModelScope` 执行可取消工作，Compose 使用 `collectAsStateWithLifecycle()` 收集页面状态。用户操作通过 `MainAction` 进入 ViewModel，ViewModel 发布不可变 `StateFlow<MainUiState>`；服务器表单草稿也属于 UI state，密码只存在内存，不进入持久设置。
- ViewModel 通过构造参数接收 `SyncRepository`，由应用层 `MainViewModelFactory` 组装 Android 实现；接口使用 `SourceRoot`、`SyncSnapshot`、`ServerConnection` 等应用契约，不暴露 Android Uri、scanner 或 SMB 类型。Compose Screen 只接收不可变 UI state 和 action 回调；Activity 负责 SAF 授权与来源重叠检查。任务 key 由 domain 纯函数统一计算。数据 Repository 将契约映射为 SAF/SMB 实现模型，并把 SMB 结果映射为通用仓库结果。
- 当前仍使用 SharedPreferences 保存非秘密的单任务配置及来源 URI；数据库为 SQLiteOpenHelper。Room schema、operation journal 与进程死亡恢复尚未实现。
- Kotlin、Jetpack Compose、Gradle Kotlin DSL；namespace 与 application ID 为 `mirujam.mirusync`，`minSdk = 30`、`targetSdk = 37`、Java source/target compatibility 为 11，具体版本以 Gradle 配置为准。
- 依赖版本集中在 `gradle/libs.versions.toml`。SMBJ 0.15.0 当前用于 SMB 连接和文件操作；库能力不等于目标 NAS 已通过实机兼容验证。

## 逻辑组件

```text
Compose UI (MainActivity)
  ├── SAF Activity Result launcher
  ├── MainScreen (state rendering + action callbacks)
  └── MainViewModel + StateFlow<MainUiState> + MainAction
       └── SyncRepository (application contracts)
            └── AndroidSyncRepository (composition and data mapping)
            ├── LocalSettingsDataSource → SharedPreferences (configuration and source list)
            ├── SourceScanner → SourceScanCoordinator (read-only SAF enumeration)
            ├── SyncExecutor + SQLiteOpenHelper
            └── SmbRemoteStorage (SMBJ 0.15.0)

Planned: Room / DataStore / operation journal / WorkManager / independent use cases
```

差异算法不依赖 SMBJ 类型，SMB 调用集中在 `SmbRemoteStorage`。当前实现尚未抽象通用 `RemoteStorage` 接口，也未验证所有 NAS 对 SMB rename/replace 的行为；设备兼容性结论必须通过目标服务器实测后记录。

## 推荐包边界

```text
mirujam.mirusync/
  data/                 SourceScanner、SQLiteOpenHelper、SMBJ 客户端及 RepositoryResult 映射
  data/repository/      SyncRepository 与 AndroidSyncRepository
  domain/               不依赖 Android/data 的同步 planner 与计划模型
  ui/                   Compose 页面、MainViewModel、MainUiState/MainAction
  worker/               尚未实现；后续 WorkManager 入口
  security/             尚未实现独立凭据存取层
```

可以按实际复杂度调整包名，但禁止把整个同步流程放入 `MainActivity` 或单个巨大 ViewModel。

## 本地目录访问：SAF 优先

- 使用 `ACTION_OPEN_DOCUMENT_TREE`（Compose 可用 Activity Result 封装）选择用户明确指定的文件夹。
- 成功后以 `takePersistableUriPermission` 保存读取授权。镜像源不请求写授权。保存 tree URI 与展示信息，不把临时路径假设成可重启访问的文件路径。
- 当前通过 `DocumentsContract` 递归查询每层条目，读取 document ID、display name、MIME、size、last modified；大小或修改时间可为空。查询逐层执行且可取消，但未实现分页；扫描结果与每个目录条目暂存于内存。
- 当前扫描器保存 document URI，执行上传时使用 `ContentResolver.openInputStream` 读取；禁止将 URI 转成 `File` 路径后假定可访问。未来若增加独立数据源抽象，可封装为 `SourceDocument`。
- 当前 scanner 在 I/O dispatcher 扫描，但将完整文件列表保留在内存，执行期间还会建立路径索引；尚未实现数据库分批写入或 10,000 项内存剖析。目标是后续引入分页/分批持久化，不能把此目标视为当前能力。
- 对 SAF 不宣称存在通用可靠的增量目录变更通知。每次同步可重枚举树并与本地数据库比较；重枚举不等于重新传输文件。
- 无法取得修改时间时用大小辅助；属性相同但内容可能变更时，按策略做 SHA-256 校验或提供完整验证。内容流只读取一次时可边读边哈希。
- Android 11 对某些位置（例如存储根、部分特殊目录）施加系统选择器限制；遇到不能选择的目录时解释并提供可行路径，不申请 `MANAGE_EXTERNAL_STORAGE` 作为默认绕过方案。
- 不以 MediaStore 作为唯一数据源：它适合媒体索引查询，但本产品必须支持任意非媒体文件。

## 数据层

当前 SharedPreferences 保存一个服务器任务的非秘密配置和 SAF 来源 URI；SQLiteOpenHelper 保存成功文件记录与最近运行摘要。未实现 Room/DataStore、operation journal、多任务关系或专用凭据存取层。服务器密码不持久化，由用户在内存表单中提供；不得写入日志或持久化存储。若未来增加凭据保存，需采用 Android 适用的密钥保护方案，不要自创加密算法。

建议持久化的文件记录字段：`taskId`、`sourceId`、规范化的 `relativePath`、可选 URI/document ID、可空 size、可空 modified time、可空 SHA-256、上次成功上传时的源快照、远端相对路径、最近一次完整扫描标识及状态。采用 `(taskId, sourceId, relativePath)` 唯一键。大小、时间和路径信息不能单独证明内容绝对相同；规划器须清晰区分“快速元数据策略”和“内容校验策略”。

当前运行表仅保存开始时间、最终状态和摘要；同步操作没有持久化 journal，进程死亡后的恢复尚未实现。后续运行记录应增加阶段、扫描完整性与取消状态；操作记录应能识别临时上传、校验、发布或回收站移动的完成状态。

## 路径与安全

- 远端路径使用组件列表或专门类型构造，不能把用户输入直接拼入协议路径。拒绝绝对路径、`.`、`..`、NUL 和 SMB 分隔符注入，处理 Unicode 和大小写碰撞。
- 保留原始相对路径和名字，不默默改写 Unicode；服务器大小写不敏感导致重名时报告冲突，不覆盖。
- 任务拥有一个明确的远端根。所有 list/write/move/delete 必须验证目标仍位于该根内。
- 凭据不进入日志。错误信息可显示主机和 share 名，但避免泄露账号秘密。
- SMB 只在用户配置的可信网络中使用。面向公网远程访问建议用户使用 VPN；不要建议直接暴露 TCP 445。

## 并发与任务执行

- 同一任务同一时刻只运行一个 sync run；不同任务可串行首发，确保服务器与 SAF 提供程序负载可控。
- SAF I/O、哈希、SMB I/O 不运行在主线程。执行循环在文件操作边界检查协程取消；SMBJ 调用是同步阻塞调用，取消不保证即时中断当前网络操作，需结合客户端超时和资源关闭处理。
- 当前大文件使用固定 128 KiB 缓冲区流式传输，不整体载入 RAM；SMBJ 客户端配置 60 秒连接/读取超时。尚未实现自动重试与退避。目标设计应为可重试网络错误设置有限重试，并排除权限、认证和冲突错误。
- 前台可见的手动长任务应遵从目标 SDK 的后台/前台服务规则；后台定时功能后续用 WorkManager，WorkManager 不承诺准点运行。不要把任务计划和 UI 生命周期绑定。
- 上传采用远端临时文件，成功并验证后才发布最终路径；如果 SMB server/provider 不支持所需 rename/replace 语义，使用保守策略且不得留下看似成功的半文件。
