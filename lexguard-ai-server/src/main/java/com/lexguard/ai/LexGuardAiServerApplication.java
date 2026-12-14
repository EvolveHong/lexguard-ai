package com.lexguard.ai;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.lexguard.ai", "com.lexguard.common.prompt"})
@MapperScan("com.lexguard.ai.infrastructure.mapper")
public class LexGuardAiServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardAiServerApplication.class, args);
    }
}
