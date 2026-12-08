# checkpoint-store · Agent 检查点存储与崩溃恢复

把 Agent 的每一步都落成一条 append-only 检查点，进程被 `kill -9` 之后能从最后一条完好记录续跑，而不是从头重来。

后端 Spring Boot 3.2.5 + Java 17，前端原生 HTML/CSS/JS（零 CDN，离线可跑），持久化用本地 JSONL 文件，对标 LangGraph 的 `AsyncPostgresSaver`。

---

## 一、这个项目想解决什么

长任务 Agent 真正难的地方不是"能不能跑通一次"，而是跑到第 4 步时进程没了：

- 内存里的中间上下文全部消失；
- 重跑会重复执行已经完成的外部动作；
- 崩溃瞬间写文件，很可能只写出半行 JSON；
- 服务重启后没人知道昨天那批 run 停在哪一步；
- 每条检查点都同步落盘很慢，批量落盘又快得让人担心丢数据。

这个项目把上面每一条都做成了可运行、可测、可在界面上点出来的代码。

---

## 二、核心工程点

### 1. 检查点：append-only + 同步落盘

每次完成一步就追加一行 JSONL（`seq / step / state / durationMs / createdAt / payload`），payload 是整份上下文快照，不是只存状态：

- 写失败直接抛异常中止流程，绝不允许"以为写成功了"继续跑；
- 只追加不修改，历史天然可审计；
- `firstGap()` 检测 seq 缺口，缺号说明有检查点没写成功。

### 2. 抗损坏：坏行跳过，回退最后一条完好记录

`CorruptionGuard` 逐行解析，必须能解析成 JSON 且带 `seq / step / state` 才认。进程被杀留下的半行会被统计进 `corruptedLines`，并标记 `truncatedTail`（尾部损坏基本可以确认是崩溃导致）。

效果：即使检查点文件最后一行是 `{"runId":"RUN-1006","seq":9999,"step":"half_writ`，这个 run 照样能恢复。

### 3. 崩溃恢复：内存直接丢，磁盘说了算

`crash(after=N)` 执行完 N 步后**把内存上下文整个移除**（不丢就不算崩溃，只能算暂停），再用 `resume()` 从磁盘最后一条检查点重建：

```
created → plan → fetch_context → [强杀] → recovered → call_tool → draft_patch → verify → finalize → completed
```

`RecoveryService` 在 `@PostConstruct` 里扫描全部 run，把非终态的捞回内存，服务重启不需要人工干预。

### 4. 不恢复 vs 恢复：用数字说话

崩溃前完成 k 步：

| 方式 | 物理执行步数 | 重复执行 |
|---|---|---|
| 不读检查点、从头重跑（推算） | 6 + k | k |
| 从检查点恢复 | 6 | 0 |

界面上这张对比卡是每次崩溃后现算的，不是写死的文案。

### 5. 落盘模式：SYNC 与 BATCH 的真实代价

同一份 `CheckpointStore` 支持两种 durability：

- `SYNC`：每条检查点独立落盘，append 返回即持久化，崩溃最多丢当前一步；
- `BATCH`：先攒内存、flush 时一次写入，快一个数量级，但崩溃会丢未刷盘部分。

内置压测接口现场跑 300 条，两种模式 flush 后读回都是 300 条，差别只在耗时与崩溃窗口。

---

## 三、架构

```
┌──────────────────────────────────────────────────────────────┐
│  浏览器工作台（原生 HTML/CSS/JS）                              │
│  KPI ×5 │ Run 列表 │ 状态流转 │ 检查点时间线（可展开快照）      │
│         │ 崩溃恢复对比 │ 落盘模式对比                          │
└───────────────────────────┬──────────────────────────────────┘
                            │ REST /api
┌───────────────────────────▼──────────────────────────────────┐
│  RunEngine                                                    │
│  create → advance/stepOnce → crash → resume → compare         │
│  每步：执行(模拟耗时) → 改状态 → append 检查点                 │
└──┬───────────────┬────────────────┬──────────────────┬───────┘
   │               │                │                  │
┌──▼──────────┐ ┌──▼────────────┐ ┌─▼──────────────┐ ┌─▼─────────────┐
│CheckpointSt.│ │CorruptionGuard│ │RecoveryService │ │ReplayExecutor │
│ append-only │ │ 坏行跳过       │ │ 启动扫描+重建  │ │ 重放+去重校验 │
│ SYNC/BATCH  │ │ 尾部损坏标记   │ │ 恢复计数       │ │ seq 连续性    │
└─────────────┘ └───────────────┘ └────────────────┘ └───────────────┘
                            │
                    ┌───────▼────────┐
                    │ data/checkpoints│  runId.jsonl
                    └────────────────┘
```

状态机：

```
CREATED ──► RUNNING ──► COMPLETED
   │           │  ▲
   │           ▼  │
   │         PAUSED
   ▼           │
 FAILED ◄──────┘
```

非法流转（如 `CREATED → COMPLETED`）由 `requireTransitionTo` 直接抛异常。

---

## 四、目录结构

```
checkpoint-store/
├── pom.xml
├── src/main/java/com/myzhgjb/checkpointstore/
│   ├── CheckpointStoreApplication.java
│   ├── domain/          RunState 状态机、RunContext 上下文与快照编解码
│   ├── checkpoint/      Checkpoint、DurabilityMode、CheckpointStore、CorruptionGuard
│   ├── recovery/        RecoveryService（启动扫描 + 从最新检查点重建）
│   ├── replay/          ReplayExecutor（重放 + 重复执行检测）
│   ├── durability/      DurabilityBenchmark（SYNC vs BATCH 实测）
│   ├── engine/          RunEngine（6 步流程、崩溃、恢复、对比）
│   └── api/             RunController
├── src/main/resources/
│   ├── application.yml
│   └── static/          index.html / style.css / app.js
├── src/test/java/...    CheckpointCoreTest(8) + RecoveryFlowTest(13)
└── screenshots/
```

---

## 五、运行

### 1. 环境要求

- JDK 17+
- Maven 3.8+
- 无需数据库、无需 Docker，首次依赖下载后可完全离线

### 2. 打包

```bash
mvn clean package -DskipTests
```

实测输出（节选）：

```
[INFO] Building checkpoint-store 1.0.0
[INFO] --- spring-boot:3.2.5:repackage (repackage) @ checkpoint-store ---
[INFO] Replacing main artifact with repackaged archive
[INFO] BUILD SUCCESS
```

产物：`target/checkpoint-store-1.0.0.jar`（约 21 MB，含内嵌 Tomcat）

### 3. 启动

```bash
java -jar target/checkpoint-store-1.0.0.jar --server.port=8111
```

实测输出（节选）：

```
2026-12-08T11:16:17.051+08:00  INFO 28564 --- [checkpoint-store] [main] o.s.b.w.embedded.tomcat.TomcatWebServer  : Tomcat started on port 8111 (http)
2026-12-08T11:16:17.151+08:00  INFO 28564 --- [checkpoint-store] [main] c.m.c.CheckpointStoreApplication         : Started CheckpointStoreApplication in 3.979 seconds
```

首次启动会自动灌 3 个演示 run：1 个已跑完、1 个跑到第 3 步、1 个刚创建。

### 4. 打开工作台 / 调接口

浏览器访问 <http://localhost:8111>。

```bash
# 新建 run
curl -s -X POST http://localhost:8111/api/runs \
  -H "Content-Type: application/json" -d '{"title":"采购合同条款复核 Agent"}'

# 在第 2 步之后模拟强杀
curl -s -X POST "http://localhost:8111/api/runs/RUN-1006/crash?after=2"

# 看对比：不恢复 8 步 / 恢复 2 步
curl -s http://localhost:8111/api/runs/RUN-1006/compare

# 从检查点恢复并跑完
curl -s -X POST http://localhost:8111/api/runs/RUN-1006/resume

# 往文件尾部注入半行损坏 JSON，验证读取不受影响
curl -s -X POST http://localhost:8111/api/runs/RUN-1006/corrupt-line

# 落盘模式实测
curl -s -X POST "http://localhost:8111/api/durability/benchmark?count=300"
```

### 5. 跑测试

```bash
mvn test
```

实测输出：

```
[INFO] Tests run: 8, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.checkpointstore.CheckpointCoreTest
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.checkpointstore.RecoveryFlowTest
[INFO] Tests run: 21, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

覆盖点：非法状态流转、终态判断、append-only 读回顺序、半行损坏跳过、seq 缺口检测、SYNC/BATCH 语义、压测读回一致性、重放重复检测、强杀后内存丢弃、恢复 0 重复、重启捞回未完结 run、坏行下仍能恢复、runId 重启不冲突、看板统计自洽。

---

## 六、运行截图

### 1. 强杀之后：上下文已丢弃，检查点在磁盘上

![工作台](screenshots/01-workbench.png)

从图里能看到：

- 左侧列表 `RUN-1006` 标注「仅磁盘」，状态仍为执行中——内存上下文已经没了；
- KPI 显示 6 个 run、34 条检查点、3 个未完结；
- 对比卡：不读检查点要跑 **8 步 / 重复 2 次**，从检查点恢复只需 **2 步 / 重复 0 次**；
- 时间线只有 3 条（`created / plan / fetch_context`），第 4 步还没开始就被杀了；
- 底部落盘对比：SYNC 1469.66 ms，BATCH 30.9 ms，快 47.56×，两边读回都是 300 条。

### 2. 恢复之后：只补剩下的 4 步

![恢复完成](screenshots/02-resumed.png)

- 状态流转走完 4 个节点，KPI「恢复次数」从 0 变 1；
- 时间线变成 9 条，第 4 条是 `recovered`（恢复检查点），后面接着 `call_tool / draft_patch / verify / finalize`；
- 对比卡：恢复后执行 **6 步**，重复执行 **0 次**；
- 回放校验：重放 9 条、重复 0 次、seq 连续 ✔、终态 COMPLETED；
- 顶部检查点徽章从 34 变 40，说明恢复过程本身也落了盘。

---

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | 看板统计（含上次落盘对比结果） |
| GET | `/api/runs` | run 列表（内存优先，崩溃的从磁盘读状态） |
| POST | `/api/runs` | 新建 run |
| GET | `/api/runs/{id}` | 详情：run + 检查点 + 损坏报告 + 回放 + 对比 |
| GET | `/api/runs/{id}/checkpoints` | 检查点列表 |
| POST | `/api/runs/{id}/advance` | 一键跑到终态 |
| POST | `/api/runs/{id}/step` | 只推进一步 |
| POST | `/api/runs/{id}/crash?after=N` | 第 N 步后模拟强杀（丢弃内存） |
| POST | `/api/runs/{id}/resume` | 从检查点恢复并继续 |
| GET | `/api/runs/{id}/compare` | 不恢复 vs 恢复 对比 |
| POST | `/api/runs/{id}/corrupt-line` | 注入半行损坏 JSON 并返回读取报告 |
| POST | `/api/durability/benchmark?count=N` | SYNC vs BATCH 写入耗时对比 |
| POST | `/api/reset` | 重置演示数据 |

---

## 八、实测数据

| 场景 | 结果 |
|---|---|
| 完整链路（6 步） | 8 条检查点（created + 6 步 + completed） |
| 第 2 步后强杀 | 磁盘剩 3 条，内存上下文丢弃 |
| 恢复续跑 | 物理执行 6 步，重复 0 次 |
| 不恢复从头重跑（推算） | 物理执行 8 步，重复 2 次 |
| 半行 JSON 注入 | corruptedLines=1、truncatedTail=true，仍能读到 seq=3 的最后完好记录 |
| 300 条写入 SYNC | 614 ~ 1470 ms（每次 open/append/close） |
| 300 条写入 BATCH | 6.5 ~ 33 ms |
| 加速比 | 47× ~ 94×（同一台机器，多次测量波动） |
| 服务重启 | 未完结 run 由启动扫描自动捞回内存 |

---

## 九、与原版/理想方案的差距

| 维度 | 生产方案 | 本项目 |
|---|---|---|
| 存储 | PostgreSQL + `AsyncPostgresSaver` | 本地 JSONL 文件 |
| 并发写 | 事务 + 行锁 | 单进程 + 对象锁 |
| 崩溃模拟 | 真 kill -9 | 主动丢弃内存上下文并保留磁盘 |
| 压缩/归档 | 定期 checkpoint prune | 无（演示数据量小） |
| 时间旅行 | 任意 checkpoint 分叉 | 只做最新点续跑（回放器只做校验） |
| BATCH 落盘 | fsync + WAL | 内存缓冲 + 显式 flush |

刻意保留的边界：

- 不提供"跳过检查点"的开关——检查点写失败就是流程失败；
- 坏行只跳过不修复，修复需要人工判断，自动"猜"一行回来更危险；
- 崩溃后必须显式 resume，不做"重启自动接着跑"的隐式行为（避免把不该继续的任务续上）。

---

## 十、许可

MIT License。代码可自由用于学习与二次开发。

> 本项目为工程演示，所有 run、步骤均为仿真数据。
