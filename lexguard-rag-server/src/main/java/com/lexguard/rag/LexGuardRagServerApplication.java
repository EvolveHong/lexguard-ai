package com.lexguard.rag;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.lexguard.rag", "com.lexguard.common.prompt"})
@MapperScan("com.lexguard.rag.mapper")
public class LexGuardRagServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardRagServerApplication.class, args);
    }
}
