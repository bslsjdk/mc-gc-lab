# 第二阶段任务单 / Phase 2

> 读这份之前先读 `HANDOFF.md`。第一阶段（T1–T5）已合入 main，CI 绿。
> 但第一阶段有一个必须先说清楚的事实，见下面第 0 节。

## 0. 必须先承认的事实（不要跳过）

第一阶段的「四相恒为 0 B/tick」测的是 **本仓库自己的合成负载**
（`dev.gclab.core.Workload` 里的 `optimizedEntity` / `optimizedBlockEntity` /
`optimizedChunkGen` / `optimizedNetwork`），**不是 Minecraft 原版代码**。

证据：仓库里至今没有任何 `@Mixin`，没有 `mixin` 配置，没有 `*.mixins.json`。
`TickAllocProbe.measurePhases()` 调的是 `workload.optimizedXxx()`。

所以现在的状态是：**仪器准了，被测量的对象还是假的。**
真正的 vanilla 分配量由整 tick 那行 `avg=N B/tick` 反映，而那一行还没有被拆开过。

第二阶段的第一件事就是把仪器接到真实的 vanilla 热路径上。在此之前，
任何「优化完成」的结论都不成立。

## 1. 任务 P0 — 把探针接到真实 vanilla（最高优先）

1. 加 Mixin 基础设施：NeoForge 已自带 Mixin，在 `neoforge.mods.toml` 加
   `[[mixins]] config = "gclab.mixins.json"`，建 `src/main/resources/gclab.mixins.json`。
2. 用 `@Inject(at = @At("HEAD"))` / `@At("RETURN")` 在下列方法前后各取一次
   `Alloc.bytes()`，把差值累加到对应相：
   - `ServerLevel#tick` 里的实体段（或 `Entity#tick` 的调用点）
   - `LevelChunk#tick` / 方块实体段
   - `ServerChunkCache#tick` / `ChunkMap` 的生成与加载
   - `Connection#flush` / 发送段
3. 每相只做「读计数器 + 累加 long」，**探针本身必须 0 分配**，否则测不准。
4. 输出格式保持 `[gclab] phase <name> avg=N B/tick peak=N B`，并新增一行
   `[gclab] phase <name> share=XX.X%` 表示占整 tick 的比例。

**验收**：真实 dedicated server 跑起来，四相之和约等于整 tick 的 `avg`（误差小于 5%）。
做不到就说明注入点选错了，回去改，不要改验收标准。

## 2. 任务 P1 — 云端持续加载世界

现有 smoke 只是「启动 + 空转」，世界是静止的，没有区块生成压力。

1. 新增 CI job `world-load`：
   - 启动 dedicated server，`level-type=normal`，`view-distance=10`
   - 用 `forceload add` 或脚本化传送，让服务器**持续生成新区块**至少 3 分钟
   - 用 `-Dgclab.stopAfterTicks` 控制退出
2. 断言日志里出现：区块生成相的 `avg` 明显大于 0（证明真的在生成），
   且整 tick `avg` 有数。
3. 把这个 job 的日志作为**基线存档**（artifact），后续每次优化都跟它比。

**验收**：连续生成 2000 个以上区块不掉线，日志有完整分相数据。

## 3. 任务 P2 — 真正改 vanilla 的分配点

按 P0 测出的占比从大到小做，一次只动一处，每处单独提交。

| 序 | 目标 | 做法 | 判据 |
|---|---|---|---|
| P2-1 | 实体 AABB | `AABB` 每实体每 tick 新建，改复用可变实例 | 该相 B/tick 降 30% 以上 |
| P2-2 | 碰撞查询 | `List`/`Stream` 临时集合，改预分配缓冲 | 同上 |
| P2-3 | 方块 ID 统计 | `HashMap<Integer,Integer>` 改 `IntIntCounter` | 同上 |
| P2-4 | 网络扇出 | 每观察者一份 `byte[]`，改共享帧缓冲 | 同上 |
| P2-5 | 区块生成 | 噪声临时数组、`PalettedContainer` 拷贝，改复用 | 同上 |
| P2-6 | 光照 | 每区块 `byte[]` 改池化 | 同上 |
| P2-7 | 粒子/掉落物 | 每 tick 新建改池化 | 同上 |

**每一条都必须**：

- 用 `@Redirect` / `@WrapOperation` 做最小替换，不 `@Overwrite` 整个方法
- 有开关（`gclab.optimize.<name>=true|false`），关掉必须回到原版行为
- 开和关各跑一次云端 world-load，两份日志都贴进 PR
- 与其它模组共存测试：至少和 Sodium/Lithium 同装启动一次，不崩

## 4. 任务 P3 — FFM 搬到真实数据

第一阶段的 `OffHeapBlockIds` 是合成演示。这一阶段把它用到真实的大块数据上：

- 候选：区块方块 ID 表、光照数组、噪声生成中间结果
- 要求：`requireAvailable()` 语义不变（缺 FFM 就带原因抛错，绝不降级）
- 要求：给出「堆内 vs 堆外」两份 `avg B/tick` 对照，证明 GC 确实看不见了

## 5. 铁律（沿用，不放松）

1. 先测量，再说快。秒表不是证据，`Alloc` 才是。
2. checksum / 行为必须一致，`selfTest` 会卡。
3. 禁止静默降级：做不到就带原因大声失败。
4. 不新增运行时依赖（Mixin 由 NeoForge 自带，允许）。
5. CI 必须绿，红了先修红。
6. **不许把自己的合成负载当成绩上报。** 只有 vanilla 真实相位的数字才算。

## 6. 汇报格式（每次提交都按这个写）

```
改动：<一句话>
相位：<entity|block_entity|chunk_gen|network_flush>
基线：<云端 world-load 日志里该相的 avg B/tick>
改后：<同上>
降幅：<百分比>
开关：gclab.optimize.<name>
关闭后是否回到基线：<是/否 + 证据链接>
```
