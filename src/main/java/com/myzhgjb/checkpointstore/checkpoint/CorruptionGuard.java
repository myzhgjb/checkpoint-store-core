package com.myzhgjb.checkpointstore.checkpoint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 损坏防护：进程被强杀时很可能只写出半行 JSON。
 *
 * <p>读取策略是"逐行校验、坏行跳过、不整体失败"——一个 run 的历史里出现一行
 * 坏数据，不应该让整个 run 起不来。同时记录坏行数量与是否发生在文件尾部，
 * 尾部损坏基本可以确认是崩溃导致，中间损坏则更像是磁盘/并发写入问题。</p>
 */
public final class CorruptionGuard {

    private CorruptionGuard() {
    }

    public record Scan(List<String> validLines, int corruptedLines, boolean truncatedTail) {
        public int validCount() {
            return validLines.size();
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static Scan scan(Path file) {
        if (file == null || !Files.exists(file)) {
            return new Scan(List.of(), 0, false);
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("检查点读取失败: " + file, e);
        }
        List<String> valid = new ArrayList<>();
        int corrupted = 0;
        boolean tail = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            if (isCompleteCheckpoint(line)) {
                valid.add(line);
            } else {
                corrupted++;
                if (i == lines.size() - 1) {
                    tail = true;
                }
            }
        }
        return new Scan(valid, corrupted, tail);
    }

    /** 一行必须能解析成 JSON，且带 seq / step / state 三个必备字段才算完好 */
    static boolean isCompleteCheckpoint(String line) {
        try {
            JsonNode node = MAPPER.readTree(line);
            return node != null
                    && node.hasNonNull("seq")
                    && node.hasNonNull("step")
                    && node.hasNonNull("state");
        } catch (Exception e) {
            return false;
        }
    }
}
