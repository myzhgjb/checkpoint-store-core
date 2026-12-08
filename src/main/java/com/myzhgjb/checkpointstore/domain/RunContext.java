package com.myzhgjb.checkpointstore.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次运行的完整上下文（就是检查点里保存的快照）。
 *
 * <p>这里刻意不做"只存状态"的瘦检查点：恢复时要靠它把 Agent 的中间产物
 * 完整重建出来，所以步骤清单、已执行次数、恢复次数全部随快照落盘。</p>
 */
public class RunContext {

    private String runId;
    private String title;
    private String state;
    /** 物理执行过的步骤数（含崩溃后被重做的） */
    private int executedSteps;
    /** 已完成步骤名（顺序即执行顺序） */
    private List<String> completedSteps = new ArrayList<>();
    /** 最后完成的步骤 */
    private String lastStep;
    private long createdAt;
    private long updatedAt;
    /** 从检查点恢复的次数 */
    private int recoveryCount;
    /** 最后一条检查点的序号（批量落盘模式下不能靠数文件行数拿） */
    private long checkpointSeq;

    public RunContext() {
    }

    public RunContext(String runId, String title) {
        this.runId = runId;
        this.title = title;
        this.state = RunState.CREATED.name();
        this.createdAt = System.currentTimeMillis();
        this.updatedAt = this.createdAt;
    }

    public RunState stateEnum() {
        return RunState.valueOf(state);
    }

    public void moveTo(RunState next) {
        this.state = stateEnum().requireTransitionTo(next).name();
        this.updatedAt = System.currentTimeMillis();
    }

    /** 把内存上下文压成可落盘的 Map（检查点 payload） */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("title", title);
        m.put("state", state);
        m.put("executedSteps", executedSteps);
        m.put("completedSteps", new ArrayList<>(completedSteps));
        m.put("lastStep", lastStep);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        m.put("recoveryCount", recoveryCount);
        m.put("checkpointSeq", checkpointSeq);
        return m;
    }

    @SuppressWarnings("unchecked")
    public static RunContext fromMap(Map<String, Object> m) {
        RunContext c = new RunContext();
        c.runId = str(m.get("runId"));
        c.title = str(m.get("title"));
        c.state = str(m.get("state"));
        c.executedSteps = toInt(m.get("executedSteps"));
        Object steps = m.get("completedSteps");
        if (steps instanceof List<?> list) {
            for (Object o : list) {
                c.completedSteps.add(String.valueOf(o));
            }
        }
        c.lastStep = str(m.get("lastStep"));
        c.createdAt = toLong(m.get("createdAt"));
        c.updatedAt = toLong(m.get("updatedAt"));
        c.recoveryCount = toInt(m.get("recoveryCount"));
        c.checkpointSeq = toLong(m.get("checkpointSeq"));
        return c;
    }

    /** 前端摘要视图（不含 payload） */
    public Map<String, Object> toView() {
        Map<String, Object> m = toMap();
        m.put("stateLabel", stateLabel());
        m.put("completedCount", completedSteps.size());
        m.put("duplicates", Math.max(0, executedSteps - completedSteps.size()));
        return m;
    }

    public String stateLabel() {
        return switch (stateEnum()) {
            case CREATED -> "已创建";
            case RUNNING -> "执行中";
            case PAUSED -> "已暂停";
            case COMPLETED -> "已完成";
            case FAILED -> "已失败";
        };
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int toInt(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }

    private static long toLong(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    // --- getters / setters ---

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
    }

    public int getExecutedSteps() {
        return executedSteps;
    }

    public void setExecutedSteps(int executedSteps) {
        this.executedSteps = executedSteps;
    }

    public List<String> getCompletedSteps() {
        return completedSteps;
    }

    public void setCompletedSteps(List<String> completedSteps) {
        this.completedSteps = completedSteps == null ? new ArrayList<>() : completedSteps;
    }

    public String getLastStep() {
        return lastStep;
    }

    public void setLastStep(String lastStep) {
        this.lastStep = lastStep;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(long updatedAt) {
        this.updatedAt = updatedAt;
    }

    public int getRecoveryCount() {
        return recoveryCount;
    }

    public void setRecoveryCount(int recoveryCount) {
        this.recoveryCount = recoveryCount;
    }

    public long getCheckpointSeq() {
        return checkpointSeq;
    }

    public void setCheckpointSeq(long checkpointSeq) {
        this.checkpointSeq = checkpointSeq;
    }
}
