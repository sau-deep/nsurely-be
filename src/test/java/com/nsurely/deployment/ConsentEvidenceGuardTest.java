package com.nsurely.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * NS-34: off MySQL there are no consent triggers; the guard says so and lets the application start. The MySQL
 * behaviour (missing guard refuses start, valid guard rejects UPDATE/DELETE) is {@link ConsentEvidenceGuardMySqlTest}.
 */
class ConsentEvidenceGuardTest {

    @Test
    void onH2TheReadOnlyEntityIsTheControlAndStartIsNotBlocked() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:consent-guard;DB_CLOSE_DELAY=-1");
        ConsentEvidenceGuard guard = new ConsentEvidenceGuard(h2, true);

        ConsentEvidenceGuard.Status status = guard.check();
        assertThat(status.mysql()).isFalse();
        assertThat(status.guarded()).isTrue();
        assertThat(status.diagnostic()).contains("read-only entity");
        guard.afterSingletonsInstantiated();
        assertThat(guard.health().getStatus().getCode()).isEqualTo("UP");
        assertThat(guard.health().getDetails()).containsEntry("enforcement", "entity only (not MySQL)");
    }
}
