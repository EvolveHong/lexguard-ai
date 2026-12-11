package com.lexguard.server;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.lexguard.server", "com.lexguard.rag", "com.lexguard.common"})
@MapperScan({"com.lexguard.server.mapper", "com.lexguard.rag.mapper"})
public class LexGuardServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardServerApplication.class, args);
    }
}
