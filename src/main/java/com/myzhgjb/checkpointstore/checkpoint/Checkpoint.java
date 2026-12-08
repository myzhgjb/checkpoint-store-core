package com.myzhgjb.checkpointstore.checkpoint;

/**
 * 一条检查点。
 *
 * @param runId      所属运行
 * @param seq        序号，正常应为 1,2,3...（用于缺口检测）
 * @param step       完成的步骤名
 * @param state      落盘时的运行状态
 * @param durationMs 该步骤耗时（毫秒）
 * @param createdAt  ISO-8601 时间戳
 * @param payload    完整上下文快照（JSON 字符串）
 */
public record Checkpoint(
        String runId,
        long seq,
        String step,
        String state,
        long durationMs,
        String createdAt,
        String payload) {
}
