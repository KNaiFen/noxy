PLEASE do not join cortex's server and complain/ask for support about this backport, no support will be given there, join https://discord.gg/6rH7nzmfg8 instead


Noxy is an LoD rendering mod for minecraft

本工作区的开发与上游同步说明见 [统一文档](../docs/noxy/README.md)。

当前版本为 `0.1.41`，同时支持 **Minecraft 1.20.1（Forge 47.4.0+）** 与 **Minecraft 1.21.1（NeoForge 21.1.228+）**，Windows 安装包名为 `noxy-0.1.41+1.20.1-legacyforge-windows.jar` 与 `noxy-0.1.41+1.21.1-neoforge-windows.jar`，模组显示名为 Noxy；它保留结构化诊断与原生 Voxy SR 全距离深度，并修复粗细 LOD 交界的边界面误剔除。内部 Mod ID `voxy` 保留兼容，升级时替换旧包，不要同时安装。

`0.1.41` 修复低堆本地摄取模式下区块卸载最终快照被保存软限提前丢弃的隐患，磁盘存储格式与多人准入保持向后兼容（`displayTest="IGNORE_ALL_VERSION"`，老 `.voxy` 缓存零迁移直接复用）：`SectionSavingService` 新增 `canAcceptFinalIngest()` 并经 `VoxyInstance` 暴露，`VoxelIngestService` 保留普通摄取与远程回压的按堆软限（`<3896 MiB: 512` / `<6 GiB: 800` / `>=6 GiB: 1200`），同时让本地区块卸载 `finalUpdate` 在存储健康时保持原有的 `1200` 缓冲上限，避免 `<6 GiB` 堆客户端快速跑图卸载修改区块时丢失最后一份 LOD 快照；`SectionPoolAndSaveLimitCheck` 补齐三档堆（`2G/4G/7G`）最终快照准入与故障恢复断言。建议配套 Voxy Distant `0.2.76` 与 Photon-Noxy `0.4.48`。

`0.1.40` 聚焦上传流非阻塞回收、可选模型上传首项让步与区段数组池并发/按堆分级加固，磁盘存储格式与多人准入保持向后兼容（`displayTest="IGNORE_ALL_VERSION"`，老 `.voxy` 缓存零迁移直接复用）：`UploadStream` 新增非阻塞完成帧回收 `reclaimCompletedFrames()` 供 `canUpload()` 复用，并在 `rawUploadAddress()` 调用 `tick(false)` 后优先重试分配再退回 `glFinish()`（同时补齐 `glFinishCount` 计数）；`ModelFactory` 在开启 `noxy.budgetModelUploads`（默认仍为 `false`）且非 Frex 模式下启用带 `deferredHead` 防饥饿的有界首项让步，且未提交任何模型时跳过空提交；`WorldSection._releaseArray()` 改为 CAS 先占位再入队消除并发超容越界，同时将 `ARRAY_REUSE_CACHE_SIZE`（`64/128/256`）与 `SectionSavingService.INGEST_SOFT_LIMIT`（`512/800/1200`）按 JVM 最大堆分级（`<3896 MiB` / `<6 GiB` / `>=6 GiB`）；补齐离线三档堆压测与并发门禁，并在 305-Mod 双机 256 区块冷/热缓存（含飞行、长距 TP 与主世界↔下界切维）下完成实机验收。建议配套 Voxy Distant `0.2.75` 与 Photon-Noxy `0.4.48`。

`0.1.39` 聚焦实机 JFR 热点渲染/建网/序列化提速、深水区并发与渲染不变量修复及大范围死代码瘦身，磁盘存储格式与多人准入保持向后兼容（`displayTest="IGNORE_ALL_VERSION"`，老 `.voxy` 缓存零迁移直接复用）：基于实机火焰图热点为 `RenderDataFactory` 增加同块连续行程与最近方块 ID 缓存并简化热循环，`GlStateGuard` 新增仅保护深度拷贝状态的轻量 `captureDepthBlit()`、缓存恒定 GL 上限并复用单次 `MemoryStack`，`VoxyRenderSystem`/`AbstractRenderPipeline` 复用帧级矩阵消除每帧分配，`DownloadStream` 池化回读帧缓冲，`SaveLoadSystem3.deserialize` 复用线程局部 LUT 并跳过非 L0 冗余计数，`Mapper.getBlockStateOpacity` 改为平行密集 `byte[]`，`WorldConversionFactory` 新增全空气段 `biomes == null` 快路径，`RemoteLodWorld.Batch` 切至 fastutil 原始集合，`WorldUpdater`/`WorldVoxilizedSectionMipper` 优化高频循环，同时优化 `HierarchicalBitSet` 释放与清理 24 份无引用历史类/着色器文件；集中修复 15 项深水区渲染、内存与并发隐患（含 `AllocationArena` 高地址解码/失败回滚/空闲合并防溢出、`FlatWaterSummary` 位掩码、`IrisShaderPatch` 曲率半径保护、边界含水块与内凹面误剔除、`WorldEngine`/`WorldSection` 缺失区段重复读盘竞态、线程池许可泄漏、`NodeManager` 子节点合并、失败 `beginMesh` 恢复及 `WeakConcurrentCleanableHashMap` 重复扣减），并补齐离线属性测试与反例回归套件。建议配套 Voxy Distant `0.2.75` 与 Photon-Noxy `0.4.48`。

`0.1.38` 面向客户端远程远景 LOD 接收链路优化覆盖索引守卫、体素占用判定与远程稀疏日志，磁盘与接口保持向后兼容（`displayTest="IGNORE_ALL_VERSION"`，不影响多人服准入，且与 `Voxy Distant 0.2.73`/`0.2.74` 双向兼容）：`CoverageStore.restrict()` 改为先确认版本变化再写盘守卫（`RemoteLodWorld.insertSparse()` 在稀疏体素写入前兜底守卫以保护同版本细化），消除热缓存同版本通知的无谓 fsync；`CoverageStore.beginWrite()` 新增无临时集合快路径，`checkpointIfDue()` 改为常规 5s / 页预算压力 1s 自适应节拍，`Directory.fromCoverage()` 复用临时缓冲；`WorldUpdater.insertSectionLvlIntoWorld()` 新增 `WROTE_NON_AIR` 正证据位，使 `RemoteLodWorld.Batch.publish()` 对非空气写入直接跳过 4,096 体素 `occupancy()` 扫描（全空气写入仍精确扫描以修补任何历史旧掩码）；`NodeManager` 在远程稀疏模式下抑制预期内的 `childExistence == 0` 伪告警日志刷屏（保留本地原版模式告警）。建议配套 Voxy Distant `0.2.74` 与 Photon-Noxy `0.4.48`。

`0.1.37` 集中修复 11 项高/中危渲染、并发、存储与信标缺陷并新增 `CoverageStore.local()` 跨仓接口：修复 `HierarchicalOcclusionTraverser` 向 `GL_MAP_READ_BIT` 只读 GPU 映射缓冲回写计数、`DownloadStream` 回调抛错泄漏 fence/配额及中断关闭清理、`RemoteLodWorld.Batch` 异常泄漏 section 引用与 `abort()` 失败清理、`Mapper` 卸载 Mod 后随机覆盖正常方块反向映射/死循环（改为只读确定性空气占位且保留原 NBT）；加固 `CoverageStore.beginWrite` 先同步落盘 guard 再登记 `unsafePages`、迁移/世界构造失败自动关闭 RocksDB 句柄，并新增 `CoverageStore.local()` 支持停收远程远景后安全恢复本地采集；为 `DistantObjectRenderer` / `NormalBeaconCore` 补齐构造回滚与失败隔离（保持 `getObjectRenderer()` 非空兼容）、修复 `SeenBeacons` 关闭残留与退回主菜单引用泄漏、修正无光影 Normal 管线预乘合成消除远景信标/水亚像素 `coverage²` 衰减，并统一钳制 `IrisShaderPatch` 渲染缩放。建议配套 Voxy Distant `0.2.71` 与 Photon-Noxy `0.4.48`。

`0.1.36` 重点修复渲染状态/计时冲突、光影采样边界及多 Mod 兼容容错：将 `LodShadowRenderer` GPU 计时改用 8 个 `GL_TIMESTAMP` 查询以彻底避免与外层 `GL_TIME_ELAPSED` 冲突，精确阴影改用 `GlStateGuard` 恢复 FBO/剪裁/模板/剔除状态并在曲率扩展投影后对齐 texel；修复外部采样器泄漏与未映射单元误绑定，为远景对象法线矩阵及深度回退纹理/空视口/SSAO 补齐边界与退化防护；加固 Iris/Sable/Super Resolution/Serene Seasons 可选桥接、生命周期状态恢复与离线回归门禁；并修复 Forge 1.20.1 启动 `Serialization` 包扫描空指针及异步打开 `CoverageStore` 的上下文类加载器报错。建议配套 Voxy Distant `0.2.70` 与 Photon-Noxy `0.4.47`。

`0.1.35` 全面修复高速跑图、高视距与低显存负载下的崩溃及并发隐患：为遍历与间接绘制计算着色器补齐队列/命令容量护栏；修复 `NodeCleaner`（`sort_visibility.comp`）越界与位掩码并将小容量几何缓冲清理余量改为按容量比例封顶；按真实驱动稀疏页对齐几何缓冲并加安全提交回退；补齐节点/几何分配上界校验、满载退避、原生内存空指针防护与 `UploadStream` 提交隔离/单事务预算；加固 RocksDB 关闭顺序与 LZ4/Zstd 损坏记录自愈、多生物群系并发与颜色表动态扩容、子更新去重与覆盖索引单遍淘汰、节点塌缩与建网异常自愈，以及 `WorldEngine` 空闲回收竞态；建议配套 Voxy Distant `0.2.68`。

`0.1.34` 新增 Sable 2.0 兼容（拦截 Plot 区块摄入避免伪地形污染、采用延迟深度遮挡与 R32F 深度快照兼容近景子世界遮挡关系，以及向后兼容的 44 字节远景对象富顶点格式与 Iris 方块材质 ID 查询接口），并修复渲染出口 GL 状态恢复；建议配套 Voxy Distant `0.2.66`。

`0.1.33` 正式支持 Forge 1.20.1 与 NeoForge 1.21.1 双版本（NeoForge 客户端依赖 Sodium），修复并发关停与存储导入可靠性、渲染深度映射与光影补丁、SR 全深度滞留、GL 状态恢复、Chunky Mixin 插件兼容性，以及 NeoForge 光影首帧零尺寸视口与限流期已排队卸载快照刷新等问题；建议配套 Voxy Distant `0.2.65`。

`0.1.27` 自动适配 Serene Seasons Forge `9.1.0.2`：符合气候和光照条件的远景地面、屋顶、树叶顶面在寒冷季节显示雪材质，回暖后恢复原外观；保留真实雪／冰与缓存地形，补齐白桦的目标群系颜色。无需新增季节协议；与 VD 一起使用时升级客户端 VD 至 `0.2.54`，以接受新的 Noxy 版本。适配范围与性能验证见 [季节覆雪说明](../docs/noxy/serene-seasons-compatibility-20261016.md)。

数据库仅保留 RocksDB，已有默认 LOD 缓存继续使用；移除 Redis、LMDB、纯内存存储后端和 Distant Horizons 数据库导入及其命令、依赖。手动配置这些已移除后端的存储配置会明确报错并保留原文件，不会自动覆盖成默认配置。原版世界、区域文件及 ZIP 导入继续保留。

原生依赖按 Windows x64、Linux x64（RocksDB 同时保留 glibc/musl）和 macOS ARM64 分包，文件名分别以 `-windows.jar`、`-linux.jar`、`-macos-arm64.jar` 结尾。本地 `./gradlew :1.20.1-forge:build` 和 `./gradlew :1.21.1-neoforge:build` 默认只打 Windows 包；其他平台使用同一命令加 `-PnativePlatform=linux` 或 `-PnativePlatform=macos-arm64`。选择与运行平台一致的 Noxy 和 VD 包；macOS 的原生库打包不代表已经验证客户端的 OpenGL 渲染兼容性。

主配置为 `config/noxy-config.json`；没有新文件时自动读取旧 `voxy-config.json` 并保存到新文件，旧文件保留。两者同时存在时使用新文件。渲染配置为 `config/noxy-render.json`，其中原 `voxy.*` 设置键会按原值保存为 `noxy.*`，旧键仍可读取。

多人服务器安装配套 VD 后，Noxy 使用“`server.uuid` 配置值＋存档专属 5 位后缀”识别地图，缓存保存在 `.voxy/saves/<配置值>-<后缀>/`，不同连接地址共用同一份缓存。同配置的不同局域网存档、重建后的服务端存档使用不同后缀。配置值留空时自动生成并保存，也可自定义 1～64 位字母、数字、下划线或连字符，修改后重启服务端。旧 UUID 和地址目录保留，不自动合并；未安装 VD 的服务器继续按地址识别。实例关闭会立即唤醒清理线程，避免进服时等待一秒定时睡眠。

`0.1.22` 配套 VD `0.2.48` 在服务端身份到达前延迟打开缓存，修复首次进服及客户端重启后仍生成地址缓存目录的问题；沿用 `0.1.21` 的身份目录和维度标识。

`0.1.23` 配套 VD `0.2.49` 只在 Embeddium 构建线程已接入当前实例时扣减专用服务线程，修复地图身份切换后配置 6 线程实际只用 2 线程的问题。大范围接收仍有区段反复加载和保存成本，实测及限制见 [持续接收掉速调查](../docs/voxy-distant/reports/receive-slowdown-20261015.md)。

`0.1.24` 配套 VD `0.2.50` 合并保存任务等待快照期间的更新，并按区域补齐远处缺失数据，减少共享父节点的重复加载和保存；保存反压阈值、缓存上限和持久化确认规则保持不变。[验证结果与适用范围](../docs/voxy-distant/reports/receive-locality-fix-20261015.md)。

`0.1.26` 配套 VD `0.2.52` 将远程批次的即时渲染发布与保存提交分开，相邻响应合并共享父节点的保存；达到现有节点阈值、接收 tick 或关闭会话时提交。VD 服务端请求额度可结转一个 tick 的未用额度，减少 tick 边界错位引起的重试。`0.1.25` / VD `0.2.51` 的写入期间合并方案已撤回。[接收批次优化验证](../docs/voxy-distant/reports/receive-batch-optimization-20261015.md)。

诊断输出在 `logs/voxy-diagnostics/`：优先阅读 `summary.json` 的计数、异常样本和最新状态，再按事件查 `latest.jsonl`；历史文件每 8 MiB 轮转并 gzip 压缩，最多保留 4 个。WARN/ERROR 仍保留在游戏日志，JSONL 中保留完整异常栈。配套 VD `0.2.36` 的常规性能诊断需在双端 `voxy_distant.toml` 设 `debug.enabled=true`，逐列 `verbose` 默认关闭。格式、性能对照与使用边界见 [日志系统验证](../docs/noxy/logging-system-20261012.md)。

Noxy 的九项模型修复与渲染优化见 [配置与迁移验证](../docs/noxy/render-cpu-boost-migration-validation.md)，默认值沿用 Render CPU Boost；修改 `config/noxy-render.json` 后重启。与 Render CPU Boost 配合时请升级到 `0.4.2+1.20.1`，避免旧版重复注入。

自 `0.2.15-beta-noxy.3` 起原生包含 Voxy Shadows 的远近地形阴影、Photon 接口和重载管理；请移除独立 `voxy-shadows` JAR。使用阴影需要 Oculus/Iris 与配套光影包，普通渲染无需它们。配置及验收边界见 [阴影迁移](../docs/noxy/shadows-migration-validation.md)。

`0.1.13` 原生包含 Voxy SR 的全距离 inverse clip-W 深度和既有光影重载修复，请移除独立 `voxy-sr` JAR。Forge 1.20.1 的 `config/noxy-render.json` 新增 `features.fullDistanceDepth`，默认 false；缺少该键时读取旧 Voxy SR 的总开关与深度选择，旧文件保留。配套 Photon 发布能力为 `NOXY_SR_FULL_DEPTH`，同时保留 `VOXYSR_FULL_DEPTH` / `vxSrDepthNear`；只有 Photon + DLSS 明确采用时才改变超分与插帧深度。SR/Wisteria 仍为可选外部模组，详见 [迁移、配置及验证](../docs/noxy/sr-migration-validation.md)。

`0.2.15-beta-noxy.4` 修复迁移组合审查发现的空查询及邻接网格竞态、渲染器重建后的近景遮挡恢复、光影采样器泄漏；实现与验证见 [修复记录](../docs/noxy/integration-fix-plan.md)。

`0.2.15-beta-noxy.5` 合并群系颜色表重建，按就绪模型 ID 唤醒网格，并将预算上传后的映射发布与唤醒交给模型工作线程。模型等待／上传预算仍默认关闭；需要限制上传长帧时建议成对开启。新增默认关闭的“自然树叶”选项，阴影仍使用简化实心轮廓；实测范围与消融结果见 [客户端优化执行记录](../docs/noxy/client-optimization-implementation.md)。

`0.2.15-beta-noxy.6` 将远景网格依赖收紧到实际读取的邻面，并按粗层边界面跟踪版本；同一区段的运行中更新合并重建，父节点占用只扫描本批更新的子区域；参考 VSS／Neo Voxy 的分析和新旧对照见 [CPU 优化记录](../docs/noxy/vss-neo-cpu-optimization.md)。

`0.2.15-beta-noxy.7` 跳过已确认同版本且 L0～L4 内容完全相同的原版快照，减少重复网格构建与保存；Forge 复用 Embeddium 后台构建的实心遮挡结果，移除上传时主线程的全区段扫描。验证及适用范围见 [重复工作消除记录](../docs/noxy/cpu-work-elimination-20261012.md)。

`0.2.15-beta-noxy.9` 合并网格结果待接收期间的重复构建，直接解码快照光照，减少单人生成的父层重复写入，并让群系重排后的模型上传继续遵守帧预算。配套 VD `.32` 直接复制群系快照并合并保存检查点。实测与限制见 [CPU 突发优化记录](../docs/noxy/cpu-surge-optimization-20261012.md)。

`0.2.15-beta-noxy.10` 修复原始上传分配跨帧残留，按近景区段变化复用阴影覆盖位图，并为 Photon 提供可选硬件阴影比较采样。没有新增光影或 VD 硬依赖；组合采样、消融和收益边界见 [Photon 组合优化](../docs/noxy/photon-combination-optimization-20261012.md)。

`0.2.15-beta-noxy.11` 发布明确的 `NOXY` 光影能力宏，Photon 可直接识别原生地形阴影、当前位置、历史、几何设置及硬件比较采样。原 `VOXY_SHADOWS_*` / `vx_lod_*` 接口仍保留；配套 Photon 菜单改为 Noxy 原生阴影，已有设置继续生效。接口与验证见 [Photon 阴影设置](../../mc-shaders/docs/photon/lod_shadows.md)。
