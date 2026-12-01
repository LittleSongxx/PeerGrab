package com.peergrab;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * API 启动入口：统一装配 core 业务组件与 Web 入口。
 */
@SpringBootApplication(scanBasePackages = {"com.peergrab.web", "com.peergrab.core"})
@EnableScheduling
@EnableTransactionManagement
public class PeerGrabApplication {

    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--peergrab.migration.only=true")) {
            com.peergrab.migration.SchemaMigration.run(args);
            return;
        }
        SpringApplication.run(PeerGrabApplication.class, args);
    }

}
