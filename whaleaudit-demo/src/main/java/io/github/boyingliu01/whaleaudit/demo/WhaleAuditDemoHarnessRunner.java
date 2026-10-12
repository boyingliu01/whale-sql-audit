package io.github.boyingliu01.whaleaudit.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * demo 启动入口：默认重放全部 6 场景并断言（设计 §7 断言清单 + 场景 6
 * dialog-survey 真实 SQL 端到端）。
 *
 * <p>可选择性重放单场景：{@code java -jar whaleaudit-demo.jar scenario2}
 * （scenario6 = dialog-survey 端到端，单独重放亦可）。
 * 断言失败抛 AssertionError → Spring Boot 启动失败 → 进程退出码非 0（CI 可跑）。</p>
 */
@Component
public class WhaleAuditDemoHarnessRunner implements CommandLineRunner {

    private static final Logger LOG = LoggerFactory.getLogger(WhaleAuditDemoHarnessRunner.class);

    private final WhaleAuditDemoHarness harness;
    private final DialogSurveyE2EHarness dialogSurveyE2E;

    public WhaleAuditDemoHarnessRunner(WhaleAuditDemoHarness harness, DialogSurveyE2EHarness dialogSurveyE2E) {
        this.harness = harness;
        this.dialogSurveyE2E = dialogSurveyE2E;
    }

    @Override
    public void run(String... args) throws Exception {
        List<String> only = Arrays.asList(args);
        if (LOG.isInfoEnabled()) {
            LOG.info("[demo] 开始重放场景: {}", only.isEmpty() ? "全部（scenario1-6）" : only);
        }
        harness.runAll(only);
        if (only.isEmpty() || only.contains("scenario6")) {
            dialogSurveyE2E.runScenario();
        }
        LOG.info("[demo] 全部场景断言通过");
    }
}
