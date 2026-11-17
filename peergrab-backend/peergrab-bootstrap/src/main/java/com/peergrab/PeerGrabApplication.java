package com.peergrab;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * API 启动入口：统一装配 core 业务组件与 Web 入口。
 */
@SpringBootApplication
@EnableScheduling
@EnableTransactionManagement
public class PeerGrabApplication {

    public static void main(String[] args) {
        SpringApplication.run(PeerGrabApplication.class, args);
    }

}
