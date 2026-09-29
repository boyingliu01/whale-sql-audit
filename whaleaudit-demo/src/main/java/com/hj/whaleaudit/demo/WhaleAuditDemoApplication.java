package com.hj.whaleaudit.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * whaleAudit demo：Spring Boot 2.7 + H2(MySQL 模式) + Druid filter 链
 * （stat,whaleAudit,wall，链序与归属矩阵说明见 application.yml）。
 */
@SpringBootApplication
public class WhaleAuditDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(WhaleAuditDemoApplication.class, args);
    }
}
