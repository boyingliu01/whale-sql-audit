package io.github.boyingliu01.whaleaudit.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * demo 启动入口：默认重放全部 7 场景并断言（设计 §7 断言清单 + 场景 6
 * dialog-survey 真实 SQL 端到端 + 场景 7 PostgreSQL 方言端到端）。
 *
 * <p>可选择性重放单场景：{@code java -jar whaleaudit-demo.jar scenario2}
 * （scenario6 = dialog-survey 端到端，scenario7 = PG 方言端到端，单独重放亦可）。
 * 未知场景名属用法错误，打印合法值后立刻失败退出，<b>不会</b>静默跳过。</p>
 *
 * <p>退出码语义：{@code 0}=全部断言通过；非 0=失败。断言失败抛 {@link AssertionError}；
 * 场景参数非法抛 {@link IllegalStateException}（消息前缀
 * {@link WhaleAuditDemoApplication#USAGE_ERROR_PREFIX}），两者都经 CommandLineRunner
 * 冒泡 → Spring Boot 启动失败 → 进程退出码非 0。</p>
 */
@Component
public class WhaleAuditDemoHarnessRunner implements CommandLineRunner {

    private static final Logger LOG = LoggerFactory.getLogger(WhaleAuditDemoHarnessRunner.class);

    private final WhaleAuditDemoHarness harness;
    private final DialogSurveyE2EHarness dialogSurveyE2E;
    private final PostgresDialectDemoHarness postgresDialect;

    public WhaleAuditDemoHarnessRunner(WhaleAuditDemoHarness harness, DialogSurveyE2EHarness dialogSurveyE2E,
                                       PostgresDialectDemoHarness postgresDialect) {
        this.harness = harness;
        this.dialogSurveyE2E = dialogSurveyE2E;
        this.postgresDialect = postgresDialect;
    }

    @Override
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    public void run(String... args) throws Exception {
        List<String> only = Arrays.asList(args);
        List<String> unknown = unknownScenarios(only);
        if (!unknown.isEmpty()) {
            rejectUnknownScenarios(unknown);
        }
        if (LOG.isInfoEnabled()) {
            LOG.info("[demo] 开始重放场景: {}", only.isEmpty() ? "全部（scenario1-7）" : only);
        }
        harness.runAll(only);
        if (only.isEmpty() || only.contains("scenario6")) {
            dialogSurveyE2E.runScenario();
        }
        if (only.isEmpty() || only.contains("scenario7")) {
            postgresDialect.runScenario();
        }
        LOG.info("[demo] 全部场景断言通过");
    }

    /** 过滤出不在白名单内的场景参数（保持输入顺序，便于报错定位） */
    static List<String> unknownScenarios(List<String> only) {
        List<String> unknown = new ArrayList<String>();
        for (String arg : only) {
            if (!WhaleAuditDemoHarness.KNOWN_SCENARIOS.contains(arg)) {
                unknown.add(arg);
            }
        }
        return unknown;
    }

    /**
     * 非法参数处置：打印合法值后抛出，让这次运行以非 0 退出码结束。
     *
     * <p>为什么必须抛而不是「记个标记然后照常结束」：此前 {@code shouldRun()} 对未知场景名
     * 直接返回 false，于是 {@code java -jar ... scenario99} 一个场景都没跑，却照样打印
     * 「全部场景断言通过」并以 0 退出——拼错参数得到假绿。抛出后 Spring Boot 启动失败，
     * 退出码非 0，CI 与人都能立刻发现。</p>
     */
    @SuppressFBWarnings(value = "CRLF_INJECTION_LOGS", justification = "CRLF_INJECTION_LOGS 日志实参为内部状态/配置值/异常消息，非外部不可信输入，无日志注入面")
    private static void rejectUnknownScenarios(List<String> unknown) {
        String message = WhaleAuditDemoApplication.USAGE_ERROR_PREFIX + "未知场景参数: " + unknown
                + "；合法值: " + WhaleAuditDemoHarness.KNOWN_SCENARIOS + "；不带参数=重放全部";
        LOG.error("[demo] {}", message);
        throw new IllegalStateException(message);
    }
}
