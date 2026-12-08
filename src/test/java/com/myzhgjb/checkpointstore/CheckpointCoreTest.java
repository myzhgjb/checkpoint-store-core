package com.myzhgjb.checkpointstore;

import com.myzhgjb.checkpointstore.checkpoint.Checkpoint;
import com.myzhgjb.checkpointstore.checkpoint.CheckpointStore;
import com.myzhgjb.checkpointstore.checkpoint.DurabilityMode;
import com.myzhgjb.checkpointstore.domain.RunState;
import com.myzhgjb.checkpointstore.durability.DurabilityBenchmark;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 存储层测试：状态机、append-only、损坏跳过、缺口检测、落盘模式。
 */
class CheckpointCoreTest {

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
    @DisplayName("非法状态跳转被拒绝：CREATED 不能直接 COMPLETED")
    void illegalTransitionRejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> RunState.CREATED.requireTransitionTo(RunState.COMPLETED));
        assertTrue(e.getMessage().contains("非法状态流转"));
    }

    @Test
    @DisplayName("合法流转放行：CREATED→RUNNING→PAUSED→RUNNING→COMPLETED")
    void legalTransitionChainAccepted() {
        assertEquals(RunState.RUNNING, RunState.CREATED.requireTransitionTo(RunState.RUNNING));
        assertEquals(RunState.PAUSED, RunState.RUNNING.requireTransitionTo(RunState.PAUSED));
        assertEquals(RunState.RUNNING, RunState.PAUSED.requireTransitionTo(RunState.RUNNING));
        assertEquals(RunState.COMPLETED, RunState.RUNNING.requireTransitionTo(RunState.COMPLETED));
        assertTrue(RunState.COMPLETED.isTerminal());
        assertTrue(RunState.FAILED.isTerminal());
        assertFalse(RunState.RUNNING.isTerminal());
    }

    @Test
    @DisplayName("append-only 写入后按 seq 升序读回")
    void appendAndReloadInOrder() {
        String runId = "RUN-T1";
        for (int i = 1; i <= 3; i++) {
            f.store.append(runId, i, "step_" + i, "RUNNING", 5, Map.of("i", i));
        }
        List<Checkpoint> all = f.store.loadAll(runId);
        assertEquals(3, all.size());
        assertEquals(1, all.get(0).seq());
        assertEquals(3, all.get(2).seq());
        assertEquals("step_3", f.store.loadLatest(runId).orElseThrow().step());
    }

    @Test
    @DisplayName("崩溃留下的半行 JSON 被跳过，回退到最后一条完好记录")
    void corruptedHalfLineSkipped() {
        String runId = "RUN-T2";
        f.store.append(runId, 1, "plan", "RUNNING", 3, Map.of("a", 1));
        f.store.append(runId, 2, "call_tool", "RUNNING", 4, Map.of("a", 2));
        f.store.injectTruncatedLine(runId);

        List<Checkpoint> all = f.store.loadAll(runId);
        assertEquals(2, all.size(), "坏行不应进入结果");
        assertEquals(2, f.store.loadLatest(runId).orElseThrow().seq());

        Map<String, Object> report = f.store.corruptionReport(runId);
        assertEquals(1, report.get("corruptedLines"));
        assertEquals(true, report.get("truncatedTail"));
    }

    @Test
    @DisplayName("seq 缺号能被检测：缺第 2 条时 firstGap 返回 2")
    void gapDetected() {
        String runId = "RUN-T3";
        f.store.append(runId, 1, "plan", "RUNNING", 1, Map.of());
        f.store.append(runId, 3, "draft", "RUNNING", 1, Map.of());
        assertEquals(2L, f.store.firstGap(runId));
        assertEquals(0L, f.store.firstGap("RUN-UNKNOWN"));
    }

    @Test
    @DisplayName("SYNC 立刻可见、BATCH 需 flush 才可见")
    void durabilityModesBehaveDifferently() {
        String syncRun = "RUN-S";
        String batchRun = "RUN-B";
        f.store.appendAs(DurabilityMode.SYNC, syncRun, 1, "plan", "RUNNING", 1, Map.of());
        assertEquals(1, f.store.count(syncRun), "SYNC 写完即可读到");

        f.store.appendAs(DurabilityMode.BATCH, batchRun, 1, "plan", "RUNNING", 1, Map.of());
        assertEquals(0, f.store.count(batchRun), "BATCH 未 flush 前磁盘上没有");
        assertEquals(1, f.store.pendingCount(batchRun));
        assertEquals(1, f.store.flush(batchRun));
        assertEquals(1, f.store.count(batchRun));
    }

    @Test
    @DisplayName("落盘对比：两种模式 flush 后条数一致，BATCH 明显更快")
    void benchmarkBothModesDurable() {
        DurabilityBenchmark benchmark = new DurabilityBenchmark(f.store);
        Map<String, Object> r = benchmark.run(60);
        assertEquals(60, r.get("count"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sync = (Map<String, Object>) r.get("sync");
        @SuppressWarnings("unchecked")
        Map<String, Object> batch = (Map<String, Object>) r.get("batch");
        assertEquals(60, sync.get("readBack"));
        assertEquals(60, batch.get("readBack"));
        assertTrue(((Number) sync.get("elapsedMs")).doubleValue()
                >= ((Number) batch.get("elapsedMs")).doubleValue());
    }

    @Test
    @DisplayName("回放器能识别重复步骤与 seq 断裂")
    void replayDetectsDuplicatesAndGap() {
        String runId = "RUN-R";
        f.store.append(runId, 1, "plan", "RUNNING", 1, Map.of());
        f.store.append(runId, 2, "plan", "RUNNING", 1, Map.of());
        f.store.append(runId, 4, "verify", "RUNNING", 1, Map.of());
        var result = f.replay.replay(runId, f.store.loadAll(runId));
        assertEquals(1, result.duplicates(), "同名步骤第二次出现应计为重复执行");
        assertFalse(result.monotonic(), "seq 从 2 跳到 4 应判定不连续");
    }
}
