package io.github.boyingliu01.whaleaudit.demo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Collections;

/**
 * demo 验收测试：Spring 上下文完整装配（filters=stat,whaleAudit,wall）后，
 * 重放全部 5 场景（含场景 5 分阶段治理端到端）并断言。任何断言失败 → 测试失败 → mvn test 红。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class WhaleAuditDemoApplicationTests {

    @Autowired
    private WhaleAuditDemoHarness harness;

    @Test
    void allFiveScenariosPass() throws Exception {
        harness.runAll(Collections.<String>emptyList());
    }
}
