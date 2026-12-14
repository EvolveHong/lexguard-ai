package com.lexguard.biz;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = {"com.lexguard.biz"})
@MapperScan("com.lexguard.biz.infrastructure.mapper")
public class LexGuardBizServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardBizServerApplication.class, args);
    }
}
