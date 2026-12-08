package com.myzhgjb.checkpointstore.engine;

import com.myzhgjb.checkpointstore.checkpoint.Checkpoint;
import com.myzhgjb.checkpointstore.checkpoint.CheckpointStore;
import com.myzhgjb.checkpointstore.checkpoint.DurabilityMode;
import com.myzhgjb.checkpointstore.domain.RunContext;
import com.myzhgjb.checkpointstore.domain.RunState;
import com.myzhgjb.checkpointstore.recovery.RecoveryService;
import com.myzhgjb.checkpointstore.replay.ReplayExecutor;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 检查点引擎：模拟一条 6 步的 Agent 流程，每一步「执行 → 改状态 → 落检查点」。
 *
 * <p>核心演示三件事：</p>
 * <ol>
 *   <li>强杀：内存上下文直接丢弃（不丢就不算崩溃，只能算暂停）；</li>
 *   <li>恢复：从最后一条完好检查点重建，只跑剩下的步骤；</li>
 *   <li>对比：不恢复的话要重跑全部 6 步，恢复只跑剩余步骤，重复执行 0 次。</li>
 * </ol>
 */
@Service
public class RunEngine {

    /** 一条标准流程的 6 个步骤 */
    public static final List<String> STEPS = List.of(
            "plan", "fetch_context", "call_tool", "draft_patch", "verify", "finalize");

    private final Map<String, RunContext> live = new ConcurrentHashMap<>();
    private final Map<String, CrashRecord> crashes = new ConcurrentHashMap<>();
    private final CheckpointStore store;
    private final RecoveryService recoveryService;
    private final ReplayExecutor replayExecutor;
    private final DurabilityMode defaultMode;
    private final long stepLatencyMs;
    private final AtomicLong runSeq = new AtomicLong(1000);

    private record CrashRecord(int stepsBeforeCrash, int totalSteps) {
    }

    public RunEngine(CheckpointStore store,
                     RecoveryService recoveryService,
                     ReplayExecutor replayExecutor,
                     @Value("${agent.durability-mode:sync}") String durabilityMode,
                     @Value("${agent.step-latency-ms:18}") long stepLatencyMs) {
        this.store = store;
        this.recoveryService = recoveryService;
        this.replayExecutor = replayExecutor;
        this.defaultMode = DurabilityMode.of(durabilityMode);
        this.stepLatencyMs = Math.max(0, stepLatencyMs);
    }

    /**
     * 启动时做两件事：把磁盘上未完结的 run 捞回内存；首次启动灌演示数据。
     * 这是"服务重启后自动续跑"的入口。
     */
    @PostConstruct
    public void boot() {
        loadExisting();
        if (store.listRuns().isEmpty()) {
            seedDemo();
        }
    }

    /** 只把磁盘上未完结的 run 捞回内存，不灌演示数据（测试用） */
    public void loadExisting() {
        for (String runId : store.listRuns()) {
            store.loadLatest(runId).ifPresent(cp -> {
                try {
                    RunContext ctx = recoveryService.decode(cp);
                    if (!ctx.stateEnum().isTerminal()) {
                        live.put(runId, ctx);
                    }
                } catch (Exception e) {
                    System.err.println("[启动] 检查点损坏无法重建 run=" + runId + " : " + e.getMessage());
                }
            });
        }
    }

    private void seedDemo() {
        // 1) 已跑完的 run
        RunContext done = create("月度对账 Agent");
        advanceAll(done);

        // 2) 跑了一半的 run（演示恢复）
        RunContext half = create("合同条款审阅 Agent");
        for (int i = 0; i < 3; i++) {
            stepOnce(half.getRunId());
        }

        // 3) 刚创建还没开始
        create("供应商准入核查 Agent");
    }

    // ---------------------------------------------------------------- 创建与推进

    public RunContext create(String title) {
        String runId = nextRunId();
        RunContext ctx = new RunContext(runId, title == null || title.isBlank() ? "未命名任务" : title);
        live.put(runId, ctx);
        append(ctx, "created", 0);
        return ctx;
    }

    /**
     * 生成不与磁盘历史冲突的 runId。
     * 只靠自增计数器的话，进程重启后计数器归零，会把新 run 追加进旧 run 的检查点文件里。
     */
    private String nextRunId() {
        long max = 999;
        for (String existing : store.listRuns()) {
            if (existing.startsWith("RUN-")) {
                try {
                    max = Math.max(max, Long.parseLong(existing.substring(4)));
                } catch (NumberFormatException ignore) {
                    // 非 RUN-数字 格式（例如压测临时文件）直接忽略
                }
            }
        }
        long next = Math.max(max + 1, runSeq.incrementAndGet());
        return "RUN-" + next;
    }

    /** 一次性推进到终态（前端"一键跑完"） */
    public RunContext advance(String runId) {
        RunContext ctx = requireLive(runId);
        synchronized (ctx) {
            if (ctx.stateEnum() == RunState.CREATED || ctx.stateEnum() == RunState.PAUSED) {
                ctx.moveTo(RunState.RUNNING);
            }
            int guard = 0;
            while (ctx.getCompletedSteps().size() < STEPS.size() && guard++ < 20) {
                executeStep(ctx, STEPS.get(ctx.getCompletedSteps().size()));
            }
            if (ctx.getCompletedSteps().size() >= STEPS.size() && ctx.stateEnum() == RunState.RUNNING) {
                ctx.moveTo(RunState.COMPLETED);
                append(ctx, "completed", 0);
            }
            flushIfBatch(runId);
            return ctx;
        }
    }

    private void advanceAll(RunContext ctx) {
        advance(ctx.getRunId());
    }

    /** 只推进一步，用于制造"跑到一半"的现场 */
    public RunContext stepOnce(String runId) {
        RunContext ctx = requireLive(runId);
        synchronized (ctx) {
            if (ctx.stateEnum() == RunState.CREATED) {
                ctx.moveTo(RunState.RUNNING);
            }
            if (ctx.getCompletedSteps().size() < STEPS.size()) {
                executeStep(ctx, STEPS.get(ctx.getCompletedSteps().size()));
            }
            if (ctx.getCompletedSteps().size() >= STEPS.size() && ctx.stateEnum() == RunState.RUNNING) {
                ctx.moveTo(RunState.COMPLETED);
                append(ctx, "completed", 0);
            }
            flushIfBatch(runId);
            return ctx;
        }
    }

    private void executeStep(RunContext ctx, String step) {
        long t0 = System.currentTimeMillis();
        sleepQuietly();
        ctx.getCompletedSteps().add(step);
        ctx.setExecutedSteps(ctx.getExecutedSteps() + 1);
        ctx.setLastStep(step);
        append(ctx, step, System.currentTimeMillis() - t0);
    }

    private void append(RunContext ctx, String step, long durationMs) {
        ctx.setCheckpointSeq(ctx.getCheckpointSeq() + 1);
        store.appendAs(defaultMode, ctx.getRunId(), ctx.getCheckpointSeq(), step,
                ctx.getState(), durationMs, ctx.toMap());
    }

    private void flushIfBatch(String runId) {
        if (defaultMode == DurabilityMode.BATCH) {
            store.flush(runId);
        }
    }

    // ---------------------------------------------------------------- 崩溃与恢复

    /**
     * 模拟在第 N 步完成后进程被强杀：内存上下文直接丢掉。
     * 注意这里不捕获任何异常——真实场景就是 kill -9，没有 catch 的机会。
     */
    public Map<String, Object> crash(String runId, int afterSteps) {
        RunContext ctx = requireLive(runId);
        int target = Math.max(1, afterSteps);
        synchronized (ctx) {
            if (ctx.stateEnum() == RunState.CREATED) {
                ctx.moveTo(RunState.RUNNING);
            }
            int executed = 0;
            while (executed < target && ctx.getCompletedSteps().size() < STEPS.size()) {
                executeStep(ctx, STEPS.get(ctx.getCompletedSteps().size()));
                executed++;
            }
            boolean finished = ctx.getCompletedSteps().size() >= STEPS.size();
            flushIfBatch(runId);
            if (finished) {
                return Map.of("crashed", false,
                        "reason", "步骤已跑完，没有可强杀的运行期上下文",
                        "completedSteps", ctx.getCompletedSteps().size());
            }
            int before = ctx.getCompletedSteps().size();
            crashes.put(runId, new CrashRecord(before, STEPS.size()));
            live.remove(runId);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("crashed", true);
            m.put("runId", runId);
            m.put("stepsBeforeCrash", before);
            m.put("remainingSteps", STEPS.size() - before);
            m.put("totalSteps", STEPS.size());
            m.put("memoryPurged", true);
            m.put("lastCheckpointSeq", store.count(runId));
            m.put("corruption", store.corruptionReport(runId));
            return m;
        }
    }

    /** 从检查点恢复并继续跑完。内存里没有就从磁盘重建。 */
    public RunContext resume(String runId) {
        RunContext ctx = live.get(runId);
        if (ctx == null) {
            ctx = recoveryService.rebuild(runId);
            ctx.setRecoveryCount(ctx.getRecoveryCount() + 1);
            live.put(runId, ctx);
            recoveryService.recordRecovery();
            // 记录一条恢复检查点，方便审计"什么时候从哪一步接上的"
            append(ctx, "recovered", 0);
        }
        return advance(runId);
    }

    /** 不恢复 vs 恢复 的对比数据 */
    public Map<String, Object> compare(String runId) {
        CrashRecord cr = crashes.get(runId);
        RunContext ctx = live.get(runId);
        int total = STEPS.size();
        int k = cr == null ? (ctx == null ? 0 : ctx.getCompletedSteps().size()) : cr.stepsBeforeCrash();

        Map<String, Object> naive = new LinkedHashMap<>();
        naive.put("executedSteps", total + k);
        naive.put("duplicateExecutions", k);
        naive.put("note", "不读检查点，从第 1 步重跑整条流程（推算）");

        int actualExecuted = ctx == null ? k : ctx.getExecutedSteps();
        int actualCompleted = ctx == null ? k : ctx.getCompletedSteps().size();
        Map<String, Object> resumed = new LinkedHashMap<>();
        resumed.put("executedSteps", actualExecuted);
        resumed.put("duplicateExecutions", Math.max(0, actualExecuted - actualCompleted));
        resumed.put("note", ctx == null
                ? "尚未恢复，当前只执行了崩溃前的步骤"
                : (cr == null ? "本 run 未发生崩溃，无需恢复" : "从第 " + k + " 条检查点续跑"));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("totalSteps", total);
        m.put("stepsBeforeCrash", k);
        m.put("resumed", cr != null && ctx != null);
        m.put("naive", naive);
        m.put("resume", resumed);
        return m;
    }

    /** 演示：向后端文件尾部注入半行损坏 JSON，再读一次证明能跳过 */
    public Map<String, Object> corruptionDrill(String runId) {
        store.injectTruncatedLine(runId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("injected", "{\"runId\":\"" + runId + "\",\"seq\":9999,\"step\":\"half_writ");
        m.put("corruption", store.corruptionReport(runId));
        m.put("latestReadableSeq", store.loadLatest(runId).map(Checkpoint::seq).orElse(-1L));
        m.put("firstGap", store.firstGap(runId));
        return m;
    }

    // ---------------------------------------------------------------- 查询

    public RunContext requireLive(String runId) {
        RunContext ctx = live.get(runId);
        if (ctx == null) {
            throw new IllegalArgumentException("run 不在内存中（可能已被强杀），请先调用恢复: " + runId);
        }
        return ctx;
    }

    /** 列表：内存上下文优先，崩溃过的 run 从磁盘最后一条检查点读状态 */
    public List<Map<String, Object>> listRuns() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String runId : store.listRuns()) {
            RunContext ctx = live.get(runId);
            boolean inMemory = ctx != null;
            if (ctx == null) {
                Optional<Checkpoint> latest = store.loadLatest(runId);
                if (latest.isEmpty()) {
                    continue;
                }
                ctx = recoveryService.decode(latest.get());
            }
            Map<String, Object> v = ctx.toView();
            v.put("inMemory", inMemory);
            v.put("checkpointCount", store.count(runId));
            v.put("corruption", store.corruptionReport(runId));
            list.add(v);
        }
        list.sort(Comparator.comparingLong(m -> -((Number) m.get("createdAt")).longValue()));
        return list;
    }

    public Map<String, Object> detail(String runId) {
        List<Checkpoint> cps = store.loadAll(runId);
        if (cps.isEmpty()) {
            throw new IllegalArgumentException("找不到该 run: " + runId);
        }
        RunContext ctx = live.get(runId);
        if (ctx == null) {
            ctx = recoveryService.decode(cps.get(cps.size() - 1));
        }
        ReplayExecutor.ReplayResult replay = replayExecutor.replay(runId, cps);
        List<Map<String, Object>> cpViews = new ArrayList<>();
        for (Checkpoint cp : cps) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("durationMs", cp.durationMs());
            m.put("createdAt", cp.createdAt());
            m.put("payload", cp.payload());
            cpViews.add(m);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run", ctx.toView());
        m.put("inMemory", live.containsKey(runId));
        m.put("checkpoints", cpViews);
        m.put("corruption", store.corruptionReport(runId));
        m.put("firstGap", store.firstGap(runId));
        m.put("replay", Map.of(
                "replayedSteps", replay.replayedSteps(),
                "replayedCount", replay.replayedCount(),
                "duplicates", replay.duplicates(),
                "monotonic", replay.monotonic(),
                "finalState", replay.finalState()));
        m.put("compare", compare(runId));
        m.put("steps", STEPS);
        m.put("durabilityMode", defaultMode.name());
        return m;
    }

    public Map<String, Object> dashboard() {
        List<String> runs = store.listRuns();
        int totalCheckpoints = 0;
        long durationSum = 0;
        int durationCount = 0;
        int duplicates = 0;
        int corrupted = 0;
        int unfinished = 0;
        for (String runId : runs) {
            List<Checkpoint> cps = store.loadAll(runId);
            totalCheckpoints += cps.size();
            for (Checkpoint cp : cps) {
                if (cp.durationMs() > 0) {
                    durationSum += cp.durationMs();
                    durationCount++;
                }
            }
            duplicates += replayExecutor.replay(runId, cps).duplicates();
            corrupted += ((Number) store.corruptionReport(runId).get("corruptedLines")).intValue();
            if (!cps.isEmpty()) {
                try {
                    if (!recoveryService.decode(cps.get(cps.size() - 1)).stateEnum().isTerminal()) {
                        unfinished++;
                    }
                } catch (Exception ignore) {
                }
            }
        }
        long avgStepMs = durationCount == 0 ? 0 : Math.round((double) durationSum / durationCount);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runCount", runs.size());
        m.put("checkpointCount", totalCheckpoints);
        m.put("unfinishedCount", unfinished);
        m.put("avgStepMs", avgStepMs);
        m.put("recoveryCount", recoveryService.recoveryCount());
        m.put("durabilityMode", defaultMode.name());
        m.put("durabilityLabel", defaultMode.getLabel());
        m.put("corruptedLines", corrupted);
        m.put("replayDuplicates", duplicates);
        m.put("recoveryLog", recoveryService.log());
        return m;
    }

    public List<Map<String, Object>> checkpointsOf(String runId) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Checkpoint cp : store.loadAll(runId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("durationMs", cp.durationMs());
            m.put("createdAt", cp.createdAt());
            m.put("payload", cp.payload());
            list.add(m);
        }
        return list;
    }

    public void reset() {
        for (String runId : new ArrayList<>(store.listRuns())) {
            store.clear(runId);
        }
        live.clear();
        crashes.clear();
        recoveryService.reset();
        store.flushAllBuffers();
        seedDemo();
    }

    private void sleepQuietly() {
        if (stepLatencyMs <= 0) {
            return;
        }
        try {
            Thread.sleep(stepLatencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
