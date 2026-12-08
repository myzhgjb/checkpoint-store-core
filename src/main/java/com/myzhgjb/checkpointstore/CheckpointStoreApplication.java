package com.myzhgjb.checkpointstore;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 检查点存储与崩溃恢复演示服务。
 */
@SpringBootApplication
public class CheckpointStoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(CheckpointStoreApplication.class, args);
    }
}
