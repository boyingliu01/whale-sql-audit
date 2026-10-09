package io.github.boyingliu01.whaleaudit.rules;

import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WhaleRulesTest {

    @Test
    void registryContainsEightRulesInOrder() {
        List<WhaleRule> rules = WhaleRules.defaults();
        assertThat(rules).hasSize(8);
        assertThat(rules).extracting(WhaleRule::id)
                .containsExactly("WH001", "WH002", "WH003", "WH004", "WH005", "WH006", "WH007", "WH008");
    }

    @Test
    void ruleIdsAreUnique() {
        List<WhaleRule> rules = WhaleRules.defaults();
        assertThat(rules).extracting(WhaleRule::id).doesNotHaveDuplicates();
    }

    @Test
    void byIdLookup() {
        assertThat(WhaleRules.byId("WH001")).isInstanceOf(Whale001NoWhereUpdateDelete.class);
        assertThat(WhaleRules.byId("WH005")).isInstanceOf(Whale005DeepPagination.class);
        assertThat(WhaleRules.byId("WH099")).isNull();
        assertThat(WhaleRules.byId(null)).isNull();
    }

    @Test
    void ruleInstancesAreSharedSingletons() {
        assertThat(WhaleRules.byId("WH001")).isSameAs(WhaleRules.defaults().get(0));
    }
}
