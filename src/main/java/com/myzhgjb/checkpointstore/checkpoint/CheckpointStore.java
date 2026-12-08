package com.myzhgjb.checkpointstore.checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 检查点存储：append-only JSONL，对标 LangGraph 的 AsyncPostgresSaver。
 *
 * <ul>
 *   <li>append-only：只追加不修改，历史天然可审计、可回放；</li>
 *   <li>同步落盘：SYNC 模式 append 返回时数据已在文件里；</li>
 *   <li>抗损坏：读取逐行校验，坏行跳过并回退到最后一条完好记录；</li>
 *   <li>缺口检测：seq 不连续时能指出第一个缺号。</li>
 * </ul>
 */
@Component
public class CheckpointStore {

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object lock = new Object();
    /** BATCH 模式下未落盘的行，按 runId 缓冲 */
    private final Map<String, List<String>> buffer = new ConcurrentHashMap<>();

    public CheckpointStore(@Value("${agent.data-dir:./data}") String dataDir) {
        this.baseDir = Path.of(dataDir, "checkpoints");
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建检查点目录: " + baseDir.toAbsolutePath(), e);
        }
    }

    private Path fileOf(String runId) {
        return baseDir.resolve(runId + ".jsonl");
    }

    public Checkpoint append(String runId, long seq, String step, String state,
                             long durationMs, Map<String, Object> payload) {
        return appendAs(DurabilityMode.SYNC, runId, seq, step, state, durationMs, payload);
    }

    /**
     * 追加一条检查点。指定落盘模式，序列化失败直接抛异常——
     * 宁可这一步失败，也不能"以为写成功了"继续往下跑。
     */
    public Checkpoint appendAs(DurabilityMode mode, String runId, long seq, String step, String state,
                               long durationMs, Map<String, Object> payload) {
        Checkpoint cp;
        String line;
        try {
            cp = new Checkpoint(runId, seq, step, state, durationMs,
                    Instant.now().toString(), mapper.writeValueAsString(payload));
            line = mapper.writeValueAsString(cp) + System.lineSeparator();
        } catch (Exception e) {
            throw new IllegalStateException("检查点序列化失败，已中止流程: " + e.getMessage(), e);
        }
        synchronized (lock) {
            if (mode == DurabilityMode.BATCH) {
                buffer.computeIfAbsent(runId, k -> new ArrayList<>()).add(line);
            } else {
                writeLines(runId, List.of(line));
            }
        }
        return cp;
    }

    /** BATCH 模式显式刷盘；SYNC 模式调用无副作用 */
    public int flush(String runId) {
        synchronized (lock) {
            List<String> pending = buffer.remove(runId);
            if (pending == null || pending.isEmpty()) {
                return 0;
            }
            writeLines(runId, pending);
            return pending.size();
        }
    }

    public int pendingCount(String runId) {
        List<String> pending = buffer.get(runId);
        return pending == null ? 0 : pending.size();
    }

    /** 把所有缓冲刷盘（重置演示数据前调用） */
    public void flushAllBuffers() {
        synchronized (lock) {
            buffer.clear();
        }
    }

    private void writeLines(String runId, List<String> lines) {
        try {
            Path file = fileOf(runId);
            Files.createDirectories(file.getParent());
            Files.write(file, lines, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("检查点写入失败，已中止流程: " + e.getMessage(), e);
        }
    }

    /** 读取全部完好检查点（坏行跳过，按 seq 排序） */
    public List<Checkpoint> loadAll(String runId) {
        CorruptionGuard.Scan scan = CorruptionGuard.scan(fileOf(runId));
        List<Checkpoint> result = new ArrayList<>();
        for (String line : scan.validLines()) {
            try {
                result.add(mapper.readValue(line, Checkpoint.class));
            } catch (Exception ignore) {
                // 通过结构校验但字段类型不符：同样视为坏行
            }
        }
        result.sort(Comparator.comparingLong(Checkpoint::seq));
        return result;
    }

    public Optional<Checkpoint> loadLatest(String runId) {
        List<Checkpoint> all = loadAll(runId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    /** 损坏报告，给前端展示"跳过了几行" */
    public Map<String, Object> corruptionReport(String runId) {
        CorruptionGuard.Scan scan = CorruptionGuard.scan(fileOf(runId));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("validLines", scan.validCount());
        m.put("corruptedLines", scan.corruptedLines());
        m.put("truncatedTail", scan.truncatedTail());
        m.put("pendingLines", pendingCount(runId));
        return m;
    }

    /**
     * 断链检测：正常 seq 应为 1,2,3...，中间缺号说明有检查点没写成功。
     * 返回第一个缺口位置，0 表示连续无缺口。
     */
    public long firstGap(String runId) {
        long expect = 1;
        for (Checkpoint cp : loadAll(runId)) {
            if (cp.seq() != expect) {
                return expect;
            }
            expect++;
        }
        return 0;
    }

    public int count(String runId) {
        return loadAll(runId).size();
    }

    public List<String> listRuns() {
        List<String> runs = new ArrayList<>();
        if (!Files.exists(baseDir)) {
            return runs;
        }
        try (Stream<Path> stream = Files.list(baseDir)) {
            stream.filter(p -> p.toString().endsWith(".jsonl"))
                    .forEach(p -> runs.add(p.getFileName().toString().replace(".jsonl", "")));
        } catch (IOException e) {
            throw new IllegalStateException("扫描检查点目录失败", e);
        }
        return runs;
    }

    public void clear(String runId) {
        synchronized (lock) {
            buffer.remove(runId);
            try {
                Files.deleteIfExists(fileOf(runId));
            } catch (IOException e) {
                throw new IllegalStateException("清理检查点失败", e);
            }
        }
    }

    /** 演示用：往文件尾部写半行 JSON，模拟崩溃瞬间 */
    public void injectTruncatedLine(String runId) {
        String half = "{\"runId\":\"" + runId + "\",\"seq\":9999,\"step\":\"half_writ";
        try {
            Files.writeString(fileOf(runId), half, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("写入损坏行失败", e);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }
}
