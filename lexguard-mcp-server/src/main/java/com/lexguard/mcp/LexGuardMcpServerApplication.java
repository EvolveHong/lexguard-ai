package com.lexguard.mcp;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = {"com.lexguard.mcp", "com.lexguard.rag", "com.lexguard.common"})
@MapperScan({"com.lexguard.mcp.mapper", "com.lexguard.rag.mapper"})
public class LexGuardMcpServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LexGuardMcpServerApplication.class, args);
    }
}
