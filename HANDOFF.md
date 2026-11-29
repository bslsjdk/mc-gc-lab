# 交接单 / Handoff

给接手的 AI：读完这份再动任何代码。你的产出必须能被别人复现，否则视为未完成。

## 0. 一句话目标

把 Minecraft Java 版（26.3 / NeoForge 26.3.0.115 / JDK 25）热路径的**稳态分配降到 0 字节/tick**，
并用仓库里的仪器量化证明。市面上 Lithium/Sodium 类模组优化的是“算得快”，没人动“少造垃圾”，
GC 停顿的真正驱动是分配速率，不是算法速度。这就是我们的空档。

## 1. 仓库

- 主仓库：https://github.com/bslsjdk/mc-gc-lab （public，main 分支，MIT）
- 上游项目（不要乱改）：https://github.com/bslsjdk/jpe-optimizer ，真实主干是 `work/rust-world-frame-budget`
- 本实验室只做 GC/分配方向，不碰渲染管线，不改启动器。

## 2. 凭证

- GitHub PAT（classic/fine-grained，需 repo + workflow 权限）见聊天中给出的 token。
- 用完请通知主人吊销；**不要把 token 写进任何提交、日志、issue**。
- 需要测试 MC 服务器时：CI 里已有 `runPackagedServer` job，会在 GitHub 云端真实起一个
  dedicated server 并装 jar 跑。本地没有 JDK 也能测，靠云端。

## 3. 构建与验证（全部必须绿）

```bash
gradle build -x test      # 编译
gradle selfTest           # 输出 SELFTEST=PASS
gradle bench              # 输出 BENCH_RESULT=PASS，alloc_ratio=0.0000
gradle runPackagedServer  # 真实 dedicated server，日志出现 [gclab] tick allocation probe active
```

CI：`.github/workflows/ci.yml`，两个 job：`build`（selfTest + bench）和 `server-smoke`（云端真服务器）。

## 4. 铁律

1. **先测量。** 没有 `dev.gclab.core.Alloc` 的字节数就不许说“更快”。秒表不是证据。
2. **结果必须一致。** 优化路径和基线路径的 checksum 必须完全相等，`selfTest` 会卡。
3. **禁止静默降级。** 做不到 0 分配就大声失败并说明原因，不许偷偷退回分配版。
4. **不新增运行时依赖。** 只有 JDK 25 + NeoForge。
5. 每次提交必须 CI 绿。红了先修红，不要堆功能。

## 5. 任务队列（全部完成，2026-11-29）

| ID | 任务 | 交付判据 | 状态 |
|---|---|---|---|
| T1 | 探针细化：按阶段统计分配（实体 tick / 方块实体 / 区块生成 / 网络 flush），不是每 tick 一坨 | 服务器日志按阶段打印 B/tick | 完成：`[gclab] phase <name> avg=N B/tick` 四行 |
| T2 | 实体 AABB：可复用的可变 `AabbRef` 替代每实体每 tick `new AABB` | 该阶段 B/iter = 0，checksum 一致 | 完成：0 vs 基线 458,832 B/iter |
| T3 | 方块 ID 直方图：`IntIntCounter` 替代 `HashMap<Integer,Integer>`，覆盖真实 `PalettedContainer` 访问模式 | 同上 | 完成：block_entity / chunk_gen 均 0 B/iter |
| T4 | 网络扇出：每 tick 每观察者一个 `byte[]` → 共享缓冲批量写 | 同上 | 完成：单一 `short[]` 帧缓冲，0 B/iter |
| T5 | FFM 桥：把 T1-T4 后仍存活的最大分配点搬进堆外 `MemorySegment`（`java.lang.foreign`），让 GC 看不见 | 特性开关保护，native 缺失时必须报错而非降级 | 完成：`OffHeapBlockIds`，`-Dgclab.ffm=true`，8 MiB 堆外，遍历 0 B |

## 6. 现状

- 核心库：`Alloc`、`AabbRef`、`Vec3Buffer`、`IntIntCounter`、`ShortList`、`ObjectPool`、
  `OffHeapBlockIds`（FFM）、`Workload`（四相合成 tick：entity / block_entity / chunk_gen /
  network_flush）、`Bench`、`TickAllocProbe`、`SelfTest`。
- 本地实测（JDK 25，`gradle bench`）：基线 38,294,016 B/iter，优化 0 B/iter，
  `alloc_ratio=0.0000`，`checksums_equal=true`；FFM 开关下 8,388,608 B 在堆外，仍 0 B/iter。
- 真实 dedicated server：四相探针恒为 `avg=0 B/tick`；整 tick 的均值（vanilla 自身垃圾）
  照常打印，作为对照。
- CI：`build` 跑 selfTest + 普通/FFM 两轮 bench；`server-smoke` 构建 jar → 复制进 `run/mods/`
  → 起真服务器（`-PgclabStopTicks=600` 自动停）→ 断言探针激活、`BENCH_RESULT=PASS`、四相为 0。

## 7. 验收口径（主人看的）

- 云端 dedicated server 跑起来，日志有每 tick 分配字节数和分阶段 B/tick。
- `gradle bench` 打出 `alloc_ratio=0.0000`，`optimized_by_phase` 四项全 0。
- 最终产出：一个能塞进 `mods/` 的 NeoForge jar（`build/libs/gclab-0.1.0.jar`），
  Android/Linux/Windows/macOS 通用；FFM 为可选开关，运行时缺 FFM 会带原因报错，不降级。
