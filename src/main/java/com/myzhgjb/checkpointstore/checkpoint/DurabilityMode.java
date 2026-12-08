package com.myzhgjb.checkpointstore.checkpoint;

/**
 * 落盘模式，对标 LangGraph 的 durability 参数。
 *
 * <p>SYNC：每写一条检查点就落一次盘。慢，但进程被 kill -9 时最多丢当前这一步。</p>
 * <p>BATCH：先攒在内存，flush 时一次写完。快，但崩溃会丢掉未 flush 的部分——
 * 这正是很多"看起来有检查点、恢复后却回退好几步"的线上事故根因。</p>
 */
public enum DurabilityMode {

    SYNC("逐条同步落盘", "每条检查点写完才返回，崩溃最多丢当前一步"),
    BATCH("批量缓冲落盘", "先攒内存再一次性写，吞吐高但崩溃会丢未刷盘部分");

    private final String label;
    private final String description;

    DurabilityMode(String label, String description) {
        this.label = label;
        this.description = description;
    }

    public String getLabel() {
        return label;
    }

    public String getDescription() {
        return description;
    }

    public static DurabilityMode of(String raw) {
        if (raw == null || raw.isBlank()) {
            return SYNC;
        }
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return SYNC;
        }
    }
}
