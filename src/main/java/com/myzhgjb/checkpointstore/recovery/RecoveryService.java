package com.myzhgjb.checkpointstore.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.checkpointstore.checkpoint.Checkpoint;
import com.myzhgjb.checkpointstore.checkpoint.CheckpointStore;
import com.myzhgjb.checkpointstore.domain.RunContext;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 恢复服务：启动扫描 + 从最新检查点重建上下文。
 *
 * <p>服务重启后第一件事不是接流量，而是问自己"上次有没有跑一半的活"。
 * 这里在 @PostConstruct 里扫描磁盘上所有 run，凡是未完结的（非 COMPLETED/FAILED）
 * 都从最后一条完好检查点把上下文捞回来。读取时坏行由 CheckpointStore 跳过，
 * 因此即使崩溃留下半行 JSON，也不会卡住启动。</p>
 */
@Service
public class RecoveryService {

    private final CheckpointStore store;
    private final ObjectMapper mapper = new ObjectMapper();
    /** 启动扫描发现的未完结 run */
    private final Set<String> startupUnfinished = ConcurrentHashMap.newKeySet();
    /** 显式恢复次数（含崩溃后恢复） */
    private final AtomicInteger recoveryCount = new AtomicInteger();
    private final AtomicInteger rebuiltCount = new AtomicInteger();
    private final List<Map<String, Object>> recoveryLog = new ArrayList<>();

    public RecoveryService(CheckpointStore store) {
        this.store = store;
    }

    @PostConstruct
    public void scanOnStartup() {
        for (String runId : store.listRuns()) {
            Optional<Checkpoint> latest = store.loadLatest(runId);
            if (latest.isEmpty()) {
                continue;
            }
            try {
                RunContext ctx = decode(latest.get());
                if (!ctx.stateEnum().isTerminal()) {
                    startupUnfinished.add(runId);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
        if (!startupUnfinished.isEmpty()) {
            System.out.println("[恢复] 启动扫描发现未完结 run: " + startupUnfinished);
        }
    }

    /** 从最后一条完好检查点重建上下文 */
    public RunContext rebuild(String runId) {
        Checkpoint last = store.loadLatest(runId)
                .orElseThrow(() -> new IllegalArgumentException("找不到该 run 的检查点: " + runId));
        RunContext ctx = decode(last);
        rebuiltCount.incrementAndGet();
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("runId", runId);
        log.put("fromSeq", last.seq());
        log.put("fromStep", last.step());
        log.put("state", last.state());
        log.put("at", java.time.Instant.now().toString());
        synchronized (recoveryLog) {
            recoveryLog.add(log);
        }
        return ctx;
    }

    public void recordRecovery() {
        recoveryCount.incrementAndGet();
    }

    public RunContext decode(Checkpoint cp) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = mapper.readValue(cp.payload(), Map.class);
            return RunContext.fromMap(payload);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    public List<String> unfinishedRunIds() {
        List<String> list = new ArrayList<>(startupUnfinished);
        // 运行期新增的未完结 run 也要算进来
        for (String runId : store.listRuns()) {
            Optional<Checkpoint> latest = store.loadLatest(runId);
            if (latest.isPresent()) {
                try {
                    if (!decode(latest.get()).stateEnum().isTerminal() && !list.contains(runId)) {
                        list.add(runId);
                    }
                } catch (Exception ignore) {
                }
            }
        }
        return list;
    }

    public int recoveryCount() {
        return recoveryCount.get();
    }

    public int rebuiltCount() {
        return rebuiltCount.get();
    }

    public List<Map<String, Object>> log() {
        synchronized (recoveryLog) {
            return new ArrayList<>(recoveryLog);
        }
    }

    public void reset() {
        startupUnfinished.clear();
        recoveryCount.set(0);
        rebuiltCount.set(0);
        synchronized (recoveryLog) {
            recoveryLog.clear();
        }
    }
}
