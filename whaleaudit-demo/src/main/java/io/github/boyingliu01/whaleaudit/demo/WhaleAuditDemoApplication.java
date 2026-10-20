package io.github.boyingliu01.whaleaudit.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * whaleAudit demo：Spring Boot 2.7 + H2(MySQL 模式) + Druid filter 链
 * （stat,whaleAudit,wall，链序与归属矩阵说明见 application.yml）。
 *
 * <p><b>退出码</b>：{@code 0}=全部场景断言通过。断言失败与场景参数非法都抛
 * {@link IllegalStateException}（后者消息以 {@value #USAGE_ERROR_PREFIX} 开头，
 * 便于与断言失败区分），经 CommandLineRunner 冒泡 → Spring Boot 启动失败 →
 * 进程退出码非 0。CI 只区分「成功 / 失败」，这一层语义已足够。</p>
 */
@SpringBootApplication(proxyBeanMethods = false)
public final class WhaleAuditDemoApplication {

    /** 用法错误消息前缀，供脚本/人工区分「参数写错」与「断言失败」 */
    public static final String USAGE_ERROR_PREFIX = "[用法错误]";

    /** 工具类私有构造器（main 为静态入口，不允许实例化） */
    private WhaleAuditDemoApplication() {
    }

    public static void main(String[] args) {
        SpringApplication.run(WhaleAuditDemoApplication.class, args);
    }
}
