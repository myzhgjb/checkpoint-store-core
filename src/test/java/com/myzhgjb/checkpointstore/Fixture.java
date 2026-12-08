package com.myzhgjb.checkpointstore;

import com.myzhgjb.checkpointstore.checkpoint.CheckpointStore;
import com.myzhgjb.checkpointstore.engine.RunEngine;
import com.myzhgjb.checkpointstore.recovery.RecoveryService;
import com.myzhgjb.checkpointstore.replay.ReplayExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

/**
 * 测试夹具：手工装配组件，不启动 Spring 容器，保证 mvn test 秒级跑完。
 */
public class Fixture {

    public final String dataDir;
    public final CheckpointStore store;
    public final RecoveryService recovery;
    public final ReplayExecutor replay;
    public final RunEngine engine;

    public Fixture() {
        this(dataDir());
    }

    private Fixture(String dataDir) {
        this.dataDir = dataDir;
        this.store = new CheckpointStore(dataDir);
        this.recovery = new RecoveryService(store);
        this.replay = new ReplayExecutor();
        this.engine = new RunEngine(store, recovery, replay, "sync", 0);
    }

    private static String dataDir() {
        return "target/test-data/" + UUID.randomUUID();
    }

    /** 模拟进程重启：同一数据目录重新装配一套组件 */
    public RunEngine restart() {
        CheckpointStore freshStore = new CheckpointStore(dataDir);
        RecoveryService freshRecovery = new RecoveryService(freshStore);
        freshRecovery.scanOnStartup();
        RunEngine freshEngine = new RunEngine(freshStore, freshRecovery, new ReplayExecutor(), "sync", 0);
        freshEngine.loadExisting();
        return freshEngine;
    }

    public RecoveryService freshRecoveryScan() {
        RecoveryService fresh = new RecoveryService(new CheckpointStore(dataDir));
        fresh.scanOnStartup();
        return fresh;
    }

    public void cleanup() {
        try {
            Path path = Path.of(dataDir);
            if (Files.exists(path)) {
                try (var walk = Files.walk(path)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
