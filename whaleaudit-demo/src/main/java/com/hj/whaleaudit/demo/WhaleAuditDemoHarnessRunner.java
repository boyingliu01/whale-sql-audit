package com.hj.whaleaudit.demo;

import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * demo 启动入口：默认重放全部 4 场景并断言（设计 §7 断言清单）。
 *
 * <p>可选择性重放单场景：{@code java -jar whaleaudit-demo.jar scenario2}。
 * 断言失败抛 AssertionError → Spring Boot 启动失败 → 进程退出码非 0（CI 可跑）。</p>
 */
@Component
public class WhaleAuditDemoHarnessRunner implements CommandLineRunner {

    private final WhaleAuditDemoHarness harness;

    public WhaleAuditDemoHarnessRunner(WhaleAuditDemoHarness harness) {
        this.harness = harness;
    }

    @Override
    public void run(String... args) throws Exception {
        List<String> only = Arrays.asList(args);
        System.out.println("[demo] 开始重放场景: " + (only.isEmpty() ? "全部（scenario1-4）" : only));
        harness.runAll(only);
        System.out.println("[demo] 全部场景断言通过");
    }
}
