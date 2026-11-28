# LMili ABI 高权限通道开发指南

本文档描述 Mili 服务端中 `lmili-abi/1` 契约与其高权限通道（HighPrivilegeAbi）的设计、接入方式与边界。它面向两类读者：需要在自己的插件里使用「客户端位置感知 → 预测性调度 → 区块预加载」能力的插件作者，以及需要审计该通道行为的服务端维护者。

阅读本文前，请确保你已经理解 LMili 的身份体系（`lmili.json`、`PluginIdentity`、`PluginRuntimeContext`）与 Permission 模型；否则建议先读 [Plugin-Identity-System-zh.md](Plugin-Identity-System-zh.md)。

## 一、这条通道为什么存在

普通插件拿到的是 `SCHEDULER` 级别的公开调度：任务被投递到所属 region，受 quota 与 observability 约束，不能指定任意 region，更不能直接驱动 chunk 系统。而「客户端装了一个实现同版本 ABI 的 mod，服务端据此识别玩家实时位置、预测他即将进入的区块、提前把那个区域的方块加载好」属于会显著影响服务端稳定性的操作：它跨越 region 边界、触发异步 IO、并可能长期占用 chunk ticket。

因此我们没有把这些能力塞进公开调度接口，而是把它们收敛成一个显式的、按插件授予的通道：`HighPrivilegeAbi`（接口定义于 `lmili-api/src/main/java/fun/bm/mili/lmili/api/abi/HighPrivilegeAbi.java:42`）。通道的每一次调用都会校验调用方权限等级、经 LMili 统一调度器投递、并在 `PluginRuntimeContext` 上记账。插件侧只面对一个入口对象 `LmiliAbi.highPrivilege()`（`LmiliAbi.java:65`），未安装服务端实现时返回安全空实现，永不返回 `null`（`LmiliAbi.java:75`）。

需要特别说明的是契约的角色变化。早期设计中，「声明 lmili-abi」曾被当作注册的硬性门禁：不声明的插件直接被拒绝加载。该收紧已被移除，当前设计是**注册开放、能力按需授予**——任何符合 LMili Required 调度委托的插件都能注册，只有显式声明了当前 ABI 版本且包含高权能力的插件才会在启用时被提升到 `ADMIN`。因此 `lmili.json` 里的 `abi` 段不再是准入证，而是能力申请表。

## 二、声明格式与解析

`lmili.json` 顶层新增可选段 `abi`：

```json
{
  "id": "example.predictor",
  "name": "Predictor",
  "version": "1.0.0",
  "publisher": "example",
  "type": "plugin",
  "dependencies": [],
  "schedulerDelegation": "lmili_required",
  "abi": {
    "version": "lmili-abi/1",
    "capabilities": ["CLIENT_LINK", "PREDICTIVE_SCHEDULE", "CHUNK_PRELOAD"]
  }
}
```

解析规则集中在 `LmiliJsonLoader.parse`（`lmili-api/src/main/java/fun/bm/mili/lmili/api/identity/LmiliJsonLoader.java:146`）：缺少 `abi` 段时字段为 `null`；写了 `abi` 段但缺少非空 `version` 会抛 `InvalidPluginMetadataException`（`LmiliJsonLoader.java:150`）；`capabilities` 经 `AbiCapability.parseAll` 大小写不敏感解析，未知值被忽略（`AbiCapability.java:57`），常见别名 `CLIENT`/`PREDICT`/`PRELOAD`/`TICKET`/`ADMIN` 亦被接受（`AbiCapability.java:44`）。解析结果随 `Loaded.abi()` 透传到 `PluginIdentity.abi()`（`LmiliJsonLoader.java:221`），并在 `PluginIdentity` 的状态迁移方法中保持不变。

能力集合共五个枚举值（`AbiCapability.java:18`）：

| 能力 | 作用 |
| --- | --- |
| `CLIENT_LINK` | 允许该插件相关的客户端会话经 TISCM 上报位置与能力，服务端可查询 presence |
| `PREDICTIVE_SCHEDULE` | 允许按目标位置预测 region 并把任务投递到该 region |
| `CHUNK_PRELOAD` | 允许异步预加载指定中心、半径的区块（含跨 region） |
| `PLUGIN_TICKET` | 允许以插件名义持有 chunk ticket，长期保留指定区块为 loaded |
| `ADMIN_HOOKS` | 管理级钩子标记；不单独授权任何方法，但与任一高权能力共同出现时参与权限提升判定 |

高权判定只认后四项：`AbiDeclaration.grantsAnyHighPrivilege()`（`AbiDeclaration.java:34`）在 `PREDICTIVE_SCHEDULE`、`CHUNK_PRELOAD`、`PLUGIN_TICKET`、`ADMIN_HOOKS` 中任一出现时返回 `true`。仅声明 `CLIENT_LINK` 的插件不会获得权限提升。

## 三、授权模型

授权分为两层，缺一不可。

第一层在插件启用时执行一次。`PluginIdentityBootstrap.handlePluginEnable` 在构建完 `PluginRuntimeContext` 之后检查 abi 声明，命中「版本为当前版本且含任一高权能力」时调用 `ctx.elevatePermission(PermissionLevel.ADMIN)`（`PluginIdentityBootstrap.java:180`，方法定义见 `PluginRuntimeContext.java:113`）。`elevatePermission` 只在目标等级严格高于当前等级时生效，因此显式降级的调用不会被静默覆盖。这是唯一一次权限提升，日志形如 `plugin {} granted ADMIN via lmili-abi capabilities {}`（`PluginIdentityBootstrap.java:183`）。没有声明 abi、声明版本过旧、或只声明 `CLIENT_LINK` 的插件保持原有权限上下文。

第二层在每次高权限方法调用时执行。`HighPrivilegeAbiImpl.authorize`（`lmili-server/src/main/java/fun/bm/mili/lmili/abi/HighPrivilegeAbiImpl.java:128`）先调用接口默认方法 `requireCaller(owner)`（`HighPrivilegeAbi.java:120`）确认运行上下文存在且等级不低于 `requiredLevel()`（默认 `ADMIN`，`HighPrivilegeAbi.java:46`），再读取 `ctx.identity().abi()` 校验其声明是否授予本次所需的具体能力。任一条件不满足即记录告警并返回失败，绝不抛异常给调用方之外的地方。实现应始终先 `authorize` 再执行业务逻辑，四个高权方法的实现都遵循这一顺序。

## 四、客户端链路

客户端侧需要一个实现同版本 ABI 的 mod：通过 TISCM 协议握手时发送 `client_announce`，携带 `abi_version`、`capabilities`、`dimension`、`x/y/z`、`tick`；随后以 `client_position` 增量上报位置。协议命名空间为 `tiscm`（`TISCMProtocol.java:31`），两个新包 id 定义为 `client_announce`（握手包）与 `client_position`（非握手包）（`TISCMProtocol.java:227`），并已进入服务端下发的 `SUPPORTED_C2S_PACKETS` 列表（`TISCMProtocol.java:168`），因此客户端只有在声明支持这两个包时才会收到握手响应。

处理逻辑位于 `handleClientAnnounce`（`TISCMProtocol.java:114`）与 `handleClientPosition`（`TISCMProtocol.java:144`）：前者校验 `abi_version` 等于 `lmili-abi/1` 后构造 `ClientPresence` 写入；后者要求已存在 presence（未 announce 的客户端直接忽略），并以 `withPosition` 生成新快照更新。玩家退出时 `onPlayerLeave` 清除 presence（`TISCMProtocol.java:100`）。presence 的数据结构 `ClientPresence`（`ClientPresence.java:28`）提供 `chunkX()/chunkZ()`（坐标除以 16 向下取整，`ClientPresence.java:69`）与 `isStale(currentTick, maxAgeTicks)`（`ClientPresence.java:80`）。

失效数据由 `evictStale`（`HighPrivilegeAbiImpl.java:105`）清理：超过 `STALE_TICKS = 1200` tick（即 60 秒，`HighPrivilegeAbiImpl.java:64`）的 presence 被移除，到期的 chunk ticket 被释放。清理挂在已有的每 global tick 采样路径上（`TISCMProtocol.broadcastMsptSample`，`TISCMProtocol.java:44`），不引入额外线程。

## 五、服务端实现要点

实现类为 `HighPrivilegeAbiImpl`（`HighPrivilegeAbiImpl.java:50`），由 `RuntimeBootstrap.installObservability` 在装配观测原语时一次性安装（`RuntimeBootstrap.java:167`），安装失败仅告警不阻断启动。

`predictedRegionId`（`HighPrivilegeAbiImpl.java:154`）读取玩家速度向量，长度小于 0.0001（近乎静止）时返回空；否则单位化方向并沿 `lookaheadChunks` 外推，得到预测 chunk 坐标后调用 `regionIdAt`。`regionIdAt`（`HighPrivilegeAbiImpl.java:322`）通过 `level.regioniser.getRegionAtUnsynchronised(chunkX, chunkZ)` 取 region id；返回 0 表示全局 region，按「无对应调度域」处理为空。

`scheduleForPlayer`（`HighPrivilegeAbiImpl.java:174`）优先使用 presence 的 chunk 坐标，缺失时回退到 `ServerPlayer.blockPosition()`，定位 region 后经 `PluginSchedulerBridge.submit` 投递一个 `RegionTask.builder(...).blocking(true)` 的一次性任务（任务体在目标 region 线程运行，可安全访问该 region 的方块与实体）。

`preloadChunks`（`HighPrivilegeAbiImpl.java:213`）把半径换算成方块数（`radiusChunks * 16`），中心点 Y 取玩家当前 Y，然后同样经 `PluginSchedulerBridge.submit` 投递阻塞任务，在目标 region 线程调用 `((ChunkSystemServerLevel) level).moonrise$loadChunksAsync(center, radiusBlocks, Priority.NORMAL, callback)` 完成异步加载。

`preloadChunkTicket`（`HighPrivilegeAbiImpl.java:260`）用 `CraftWorld.addPluginChunkTicket(x, z, bukkitPlugin)` 持有 ticket，并把到期信息记入 `tickets` 表；`evictStale` 在 tick 到达 `releaseTick` 时调用 `TicketEntry.release()`（`HighPrivilegeAbiImpl.java:337`）执行 `removePluginChunkTicket`。ticket 的归属插件由 `resolveBukkitPlugin` 从 identity 的 `bukkitPluginName` 反查（`HighPrivilegeAbiImpl.java:298`）。

另有一个服务端下行的 `S2CPacket.PRELOAD_CHUNK_REQUEST("preload_chunk_request")`（`TISCMProtocol.java:256`）已定义但目前没有发送方，属于预留的客户端预加载请求通道。

## 六、插件接入步骤

1. 确认插件使用 LMILI_REQUIRED 调度委托（否则会被 §C 策略拒绝）。
2. 在 `lmili.json` 中声明 `abi.version = "lmili-abi/1"`，并按需加入能力项。只申请真正用到的能力。
3. 代码中通过 `fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege()` 获取通道对象；未安装实现时它是安全空实现，无需判空。
4. 调用前先用 `presenceOf(player.getUniqueId())` 确认客户端已上报，再使用 `predictedRegionId` / `scheduleForPlayer` / `preloadChunks` / `preloadChunkTicket`。所有失败路径都通过返回值表达，按 `false`/`empty` 分支处理即可。

```java
HighPrivilegeAbi abi = LmiliAbi.highPrivilege();
if (!abi.isAvailable()) return;

UUID playerId = player.getUniqueId();
Optional<ClientPresence> p = abi.presenceOf(playerId);
p.ifPresent(pres -> {
    OptionalLong target = abi.predictedRegionId(playerId, 2);
    if (target.isEmpty()) return;
    abi.preloadChunks(OWNER, playerId, pres.chunkX() + 2, pres.chunkZ() + 2, 1);
});
```

## 七、禁止事项

以下行为在本通道的设计中不被允许，实现层面已封堵或校验：

- 禁止绕过 `authorize` 直接调用调度器内部接口，或直接向 `MinecraftScheduler` 提交任务；高权方法必须先校验权限与能力。
- 禁止在插件代码里自建线程执行区块加载或调度；一切任务须经 `PluginSchedulerBridge` 投递，由目标 region 线程执行。
- 禁止声明与实际用途不符的能力。`ADMIN_HOOKS` 不能单独作为提权理由，但它与任一高权能力并存时会把插件提升到 ADMIN，因此按需最小化声明。
- 禁止依赖过期 presence 做决策。快照超过 60 秒即被清理，调用方应以 `updatedTick()` 自行判断新鲜度。
- 禁止假设 region 一定存在。全局 region（id 为 0）没有调度域，预测与调度会返回空；实现需要优雅降级。
- 禁止在客户端 mod 中伪造服务端未校验的版本字段：`handleClientAnnounce` 会丢弃版本不匹配的 announce，且后续 position 更新因缺少 presence 而被忽略。
- 禁止把 `PRELOAD_CHUNK_REQUEST` 当作已可用能力依赖：它当前只是协议占位，尚无发送逻辑。

## 八、验证状态与变更提示

截至本文写作时，`lmili-api` 与 `lmili-server` 均可通过编译，完整打包链（`createPaperclipJar`）成功，产物服务端 jar 内可见 `fun/bm/mili/lmili/abi/*`、`TISCMProtocol$C2SPacket` 与 `PluginIdentityBootstrap`。尚未在真实客户端 + 服务端的联调环境中端到端验证位置上报与预加载链路，因此上文描述的客户端行为属于按代码路径的可预期行为，而非实测结论。

契约版本 `lmili-abi/1` 一旦发布即视为冻结：新增能力位可以递增次版本，修改已有语义必须提升主版本并同步 `LmiliAbi.VERSION`。注册门禁曾经存在又移除的历史已在代码与本文档中一并更正，若你在旧文档中看到「未声明 abi 的插件会被拒绝加载」的描述，以本文档为准。
