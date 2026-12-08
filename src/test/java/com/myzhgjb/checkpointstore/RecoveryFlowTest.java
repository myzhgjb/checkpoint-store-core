package com.myzhgjb.checkpointstore;

import com.myzhgjb.checkpointstore.checkpoint.Checkpoint;
import com.myzhgjb.checkpointstore.domain.RunContext;
import com.myzhgjb.checkpointstore.domain.RunState;
import com.myzhgjb.checkpointstore.engine.RunEngine;
import com.myzhgjb.checkpointstore.recovery.RecoveryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 恢复链路测试：崩溃丢弃上下文、从最后一条检查点续跑、重放不重复、看板统计。
 */
class RecoveryFlowTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    @Test
    @DisplayName("完整推进：6 步跑完，检查点 8 条，状态 COMPLETED")
    void advanceCompletesAllSteps() {
        RunContext ctx = f.engine.create("对账任务");
        f.engine.advance(ctx.getRunId());

        RunContext after = f.engine.requireLive(ctx.getRunId());
        assertEquals(RunState.COMPLETED.name(), after.getState());
        assertEquals(6, after.getCompletedSteps().size());
        assertEquals(6, after.getExecutedSteps());

        List<Checkpoint> cps = f.store.loadAll(ctx.getRunId());
        assertEquals(8, cps.size(), "created + 6 步 + completed");
        assertEquals("completed", cps.get(7).step());
        assertEquals(0, after.getExecutedSteps() - after.getCompletedSteps().size());
    }

    @Test
    @DisplayName("检查点里保存的运行状态与当时状态一致")
    void checkpointCarriesState() {
        RunContext ctx = f.engine.create("状态快照");
        f.engine.stepOnce(ctx.getRunId());
        List<Checkpoint> cps = f.store.loadAll(ctx.getRunId());
        assertEquals("CREATED", cps.get(0).state());
        assertEquals("RUNNING", cps.get(1).state());
        assertTrue(cps.get(1).payload().contains("completedSteps"));
    }

    @Test
    @DisplayName("强杀：内存上下文丢弃，磁盘检查点保留")
    void crashPurgesMemoryKeepsDisk() {
        RunContext ctx = f.engine.create("会被强杀的任务");
        Map<String, Object> r = f.engine.crash(ctx.getRunId(), 2);

        assertEquals(Boolean.TRUE, r.get("crashed"));
        assertEquals(2, ((Number) r.get("stepsBeforeCrash")).intValue());
        assertEquals(Boolean.TRUE, r.get("memoryPurged"));
        assertThrows(IllegalArgumentException.class, () -> f.engine.requireLive(ctx.getRunId()));
        assertEquals(3, f.store.count(ctx.getRunId()), "created + 2 步，检查点仍在磁盘上");
    }

    @Test
    @DisplayName("恢复后续跑：只跑剩余步骤，重复执行 0 次")
    void resumeWithoutDuplicates() {
        RunContext ctx = f.engine.create("恢复任务");
        f.engine.crash(ctx.getRunId(), 2);
        f.engine.resume(ctx.getRunId());

        RunContext after = f.engine.requireLive(ctx.getRunId());
        assertEquals(RunState.COMPLETED.name(), after.getState());
        assertEquals(6, after.getExecutedSteps());
        assertEquals(1, after.getRecoveryCount());

        Map<String, Object> cmp = f.engine.compare(ctx.getRunId());
        @SuppressWarnings("unchecked")
        Map<String, Object> naive = (Map<String, Object>) cmp.get("naive");
        @SuppressWarnings("unchecked")
        Map<String, Object> resumed = (Map<String, Object>) cmp.get("resume");
        assertEquals(8, ((Number) naive.get("executedSteps")).intValue());
        assertEquals(2, ((Number) naive.get("duplicateExecutions")).intValue());
        assertEquals(6, ((Number) resumed.get("executedSteps")).intValue());
        assertEquals(0, ((Number) resumed.get("duplicateExecutions")).intValue());
    }

    @Test
    @DisplayName("恢复从最后一条完好检查点重建上下文")
    void rebuildUsesLatestCheckpoint() {
        RunContext ctx = f.engine.create("重建任务");
        f.engine.stepOnce(ctx.getRunId());
        f.engine.stepOnce(ctx.getRunId());

        RecoveryService fresh = new RecoveryService(f.store);
        RunContext rebuilt = fresh.rebuild(ctx.getRunId());
        assertEquals(ctx.getRunId(), rebuilt.getRunId());
        assertEquals(2, rebuilt.getCompletedSteps().size());
        assertEquals("fetch_context", rebuilt.getLastStep());
    }

    @Test
    @DisplayName("模拟重启：新引擎从磁盘捞回未完结 run 并可继续")
    void restartLoadsUnfinishedRun() {
        RunContext ctx = f.engine.create("跨重启任务");
        f.engine.stepOnce(ctx.getRunId());
        f.engine.crash(ctx.getRunId(), 2);

        RunEngine restarted = f.restart();
        RunContext loaded = restarted.requireLive(ctx.getRunId());
        assertEquals(RunState.RUNNING.name(), loaded.getState());

        restarted.resume(ctx.getRunId());
        assertEquals(RunState.COMPLETED.name(), restarted.requireLive(ctx.getRunId()).getState());
    }

    @Test
    @DisplayName("启动扫描能把未完结 run 找出来")
    void startupScanFindsUnfinished() {
        RunContext a = f.engine.create("未完结的");
        f.engine.stepOnce(a.getRunId());
        RunContext b = f.engine.create("已完结的");
        f.engine.advance(b.getRunId());

        RecoveryService scan = f.freshRecoveryScan();
        List<String> unfinished = scan.unfinishedRunIds();
        assertTrue(unfinished.contains(a.getRunId()));
        assertFalse(unfinished.contains(b.getRunId()));
    }

    @Test
    @DisplayName("检查点被写坏一行，恢复流程仍然跑得通")
    void resumeWorksDespiteCorruptedLine() {
        RunContext ctx = f.engine.create("带坏行的任务");
        f.engine.crash(ctx.getRunId(), 2);
        f.store.injectTruncatedLine(ctx.getRunId());

        f.engine.resume(ctx.getRunId());
        assertEquals(RunState.COMPLETED.name(), f.engine.requireLive(ctx.getRunId()).getState());
        assertEquals(1, f.store.corruptionReport(ctx.getRunId()).get("corruptedLines"));
    }

    @Test
    @DisplayName("回放已完成的 run：步骤不重复、seq 连续")
    void replayCompletedRunClean() {
        RunContext ctx = f.engine.create("回放任务");
        f.engine.advance(ctx.getRunId());

        var result = f.replay.replay(ctx.getRunId(), f.store.loadAll(ctx.getRunId()));
        assertEquals(8, result.replayedCount());
        assertEquals(0, result.duplicates());
        assertTrue(result.monotonic());
        assertEquals("COMPLETED", result.finalState());
    }

    @Test
    @DisplayName("看板统计字段完整且数值自洽")
    void dashboardAggregates() {
        RunContext a = f.engine.create("A");
        f.engine.advance(a.getRunId());
        RunContext b = f.engine.create("B");
        f.engine.crash(b.getRunId(), 2);

        Map<String, Object> d = f.engine.dashboard();
        assertEquals(2, ((Number) d.get("runCount")).intValue());
        assertEquals(11, ((Number) d.get("checkpointCount")).intValue());
        assertEquals(1, ((Number) d.get("unfinishedCount")).intValue());
        assertEquals("SYNC", d.get("durabilityMode"));
        assertNotNull(d.get("avgStepMs"));
        assertNotNull(d.get("recoveryLog"));
    }

    @Test
    @DisplayName("半行损坏演练接口返回可读报告")
    void corruptionDrillReports() {
        RunContext ctx = f.engine.create("演练任务");
        f.engine.stepOnce(ctx.getRunId());
        Map<String, Object> r = f.engine.corruptionDrill(ctx.getRunId());
        @SuppressWarnings("unchecked")
        Map<String, Object> report = (Map<String, Object>) r.get("corruption");
        assertEquals(1, report.get("corruptedLines"));
        assertEquals(true, report.get("truncatedTail"));
        assertEquals(2L, r.get("latestReadableSeq"));
    }

    @Test
    @DisplayName("重启后新建 run 不会追加进历史 run 的检查点文件")
    void newRunIdAvoidsCollisionAfterRestart() {
        RunContext old = f.engine.create("历史任务");
        f.engine.stepOnce(old.getRunId());
        f.engine.crash(old.getRunId(), 2);
        int oldCount = f.store.count(old.getRunId());

        RunEngine restarted = f.restart();
        RunContext fresh = restarted.create("重启后新建");
        assertNotEquals(old.getRunId(), fresh.getRunId());
        assertEquals(oldCount, f.store.count(old.getRunId()), "旧文件不应被追加");
        assertEquals(1, f.store.count(fresh.getRunId()));
    }

    @Test
    @DisplayName("重置后自动灌演示数据（1 完成 / 1 半途 / 1 未开始）")
    void resetSeedsDemoRuns() {
        f.engine.reset();
        Map<String, Object> d = f.engine.dashboard();
        assertEquals(3, ((Number) d.get("runCount")).intValue());
        assertEquals(2, ((Number) d.get("unfinishedCount")).intValue());
        assertEquals(0, ((Number) d.get("recoveryCount")).intValue());
    }
}
