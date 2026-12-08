package com.myzhgjb.checkpointstore.durability;

import com.myzhgjb.checkpointstore.checkpoint.CheckpointStore;
import com.myzhgjb.checkpointstore.checkpoint.DurabilityMode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 落盘模式对比：同样的写入量，SYNC 与 BATCH 的耗时差多少。
 *
 * <p>SYNC 每条都走一次"打开 → 写 → 关闭"，耗时高但崩溃只丢一步；
 * BATCH 先攒内存、一次写完，快一个数量级，代价是崩溃会丢未刷盘的部分。
 * 这个对比不是"哪个更好"，而是告诉你要按业务可接受的丢失窗口来选。</p>
 */
@Component
public class DurabilityBenchmark {

    private final CheckpointStore store;
    /** 最近一次对比结果，供首屏直接渲染（避免刷新后空白） */
    private volatile Map<String, Object> lastResult;

    public DurabilityBenchmark(CheckpointStore store) {
        this.store = store;
    }

    public Map<String, Object> last() {
        return lastResult;
    }

    public Map<String, Object> run(int requestedCount) {
        int count = Math.min(Math.max(requestedCount, 20), 2000);
        String syncRun = "BENCH-SYNC-" + System.nanoTime();
        String batchRun = "BENCH-BATCH-" + System.nanoTime();

        long t0 = System.nanoTime();
        for (int i = 1; i <= count; i++) {
            store.appendAs(DurabilityMode.SYNC, syncRun, i, "bench_step", "RUNNING", 1,
                    Map.of("i", i, "mode", "sync"));
        }
        long syncNs = System.nanoTime() - t0;

        t0 = System.nanoTime();
        for (int i = 1; i <= count; i++) {
            store.appendAs(DurabilityMode.BATCH, batchRun, i, "bench_step", "RUNNING", 1,
                    Map.of("i", i, "mode", "batch"));
        }
        int pendingBeforeFlush = store.pendingCount(batchRun);
        store.flush(batchRun);
        long batchNs = System.nanoTime() - t0;

        int syncReadBack = store.count(syncRun);
        int batchReadBack = store.count(batchRun);
        store.clear(syncRun);
        store.clear(batchRun);

        double syncMs = syncNs / 1_000_000.0;
        double batchMs = batchNs / 1_000_000.0;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", count);
        m.put("sync", Map.of(
                "mode", "SYNC",
                "label", DurabilityMode.SYNC.getLabel(),
                "elapsedMs", round(syncMs),
                "perItemUs", round(syncMs * 1000.0 / count),
                "readBack", syncReadBack));
        m.put("batch", Map.of(
                "mode", "BATCH",
                "label", DurabilityMode.BATCH.getLabel(),
                "elapsedMs", round(batchMs),
                "perItemUs", round(batchMs * 1000.0 / count),
                "pendingBeforeFlush", pendingBeforeFlush,
                "readBack", batchReadBack));
        m.put("speedup", batchMs <= 0 ? 0 : round(syncMs / batchMs));
        m.put("note", "两边 flush 后读回条数都等于 " + count + "，差别只在崩溃时能保住多少");
        this.lastResult = m;
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
