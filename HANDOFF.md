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

## 5. 任务队列（按顺序做，做完一项提交一次）

| ID | 任务 | 交付判据 |
|---|---|---|
| T1 | 探针细化：按阶段统计分配（实体 tick / 方块实体 / 区块生成 / 网络 flush），不是每 tick 一坨 | 服务器日志按阶段打印 B/tick |
| T2 | 实体 AABB：可复用的可变 `AabbRef` 替代每实体每 tick `new AABB` | 该阶段 B/iter = 0，checksum 一致 |
| T3 | 方块 ID 直方图：`IntIntCounter` 替代 `HashMap<Integer,Integer>`，覆盖真实 `PalettedContainer` 访问模式 | 同上 |
| T4 | 网络扇出：每 tick 每观察者一个 `byte[]` → 共享缓冲批量写 | 同上 |
| T5 | FFM 桥：把 T1-T4 后仍存活的最大分配点搬进堆外 `MemorySegment`（`java.lang.foreign`），让 GC 看不见 | 特性开关保护，native 缺失时必须报错而非降级 |

## 6. 现状

- 已有：`Alloc`（线程分配字节计数器）、`Vec3Buffer`、`IntIntCounter`、`ShortList`、`ObjectPool`、
  `Workload`（合成 tick 切片：位置运算 / 方块计数 / 包扇出）、`Bench`、`TickAllocProbe`、`SelfTest`。
- 基线 vs 优化：基线每轮分配大量短命对象，优化路径复用缓冲，稳态应为 0 字节/轮。
- 已修：pool 自测期望值、CI 任务名（`runPackagedServer` 不是 `packagedServer`）。

## 7. 验收口径（主人看的）

- 云端 dedicated server 跑起来，日志有每 tick 分配字节数。
- `gradle bench` 打出 `alloc_ratio=0.0000`。
- 最终产出：一个能塞进 `mods/` 的 NeoForge jar，全平台（Android/Linux/Windows/macOS）可用。
