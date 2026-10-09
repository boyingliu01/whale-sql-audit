package io.github.boyingliu01.whaleaudit.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * whaleAudit demo：Spring Boot 2.7 + H2(MySQL 模式) + Druid filter 链
 * （stat,whaleAudit,wall，链序与归属矩阵说明见 application.yml）。
 */
@SpringBootApplication(proxyBeanMethods = false)
public final class WhaleAuditDemoApplication {

    /** 工具类私有构造器（main 为静态入口，不允许实例化） */
    private WhaleAuditDemoApplication() {
    }

    public static void main(String[] args) {
        SpringApplication.run(WhaleAuditDemoApplication.class, args);
    }
}
