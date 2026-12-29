package io.github.aiops.workbench.generation;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

final class GenerationBudget {
    private GenerationBudget() {}

    static LocalDate ensureToday(JdbcClient jdbc, UUID merchantId) {
        var day = jdbc.sql("select (clock_timestamp() at time zone 'UTC')::date").query(LocalDate.class).single();
        jdbc.sql("insert into generation_budget (merchant_id, budget_day) values (?, ?) on conflict do nothing")
                .params(merchantId, day).update();
        return day;
    }
}
