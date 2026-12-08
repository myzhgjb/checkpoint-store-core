package com.myzhgjb.checkpointstore.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 一次 Agent 运行（run）的状态机。
 *
 * <p>长任务最怕的不是"跑错"，而是"跑到一半状态说不清"。所以状态与合法流转
 * 都写成显式白名单，任何跳步都会被 requireTransitionTo 拒绝：</p>
 *
 * <pre>
 * CREATED ──► RUNNING ──► COMPLETED
 *    │           │  ▲
 *    │           ▼  │
 *    │         PAUSED
 *    ▼           │
 *   FAILED ◄─────┘
 * </pre>
 */
public enum RunState {

    /** 刚创建，还没执行任何业务步骤 */
    CREATED,
    /** 正在执行 */
    RUNNING,
    /** 已暂停（等待外部输入/审批），可从检查点继续 */
    PAUSED,
    /** 全部步骤完成 */
    COMPLETED,
    /** 失败终止 */
    FAILED;

    private static final Map<RunState, Set<RunState>> ALLOWED = new EnumMap<>(RunState.class);

    static {
        ALLOWED.put(CREATED, EnumSet.of(RUNNING, FAILED));
        ALLOWED.put(RUNNING, EnumSet.of(PAUSED, COMPLETED, FAILED));
        ALLOWED.put(PAUSED, EnumSet.of(RUNNING, FAILED));
        ALLOWED.put(COMPLETED, EnumSet.noneOf(RunState.class));
        ALLOWED.put(FAILED, EnumSet.noneOf(RunState.class));
    }

    public boolean canTransitionTo(RunState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<RunState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    /** 终态：不会再被自动推进，也不会被启动扫描重新捞起 */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }

    public RunState requireTransitionTo(RunState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }
}
