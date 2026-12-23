package com.cardauth.engine.simulator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * On startup, if there are no companies yet, loads the demo companies and cards from
 * {@code db/demo/seed.sql}. So a fresh deploy has something to swipe straight away.
 * Turn off with {@code DEMO_SEED=false}.
 */
@Component
@Order(1)
@ConditionalOnProperty(name = "app.demo.seed-on-startup", havingValue = "true")
public class DemoDataLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataLoader.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public DemoDataLoader(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Long companies = jdbc.queryForObject("SELECT count(*) FROM companies", Long.class);
        if (companies != null && companies > 0) {
            return;
        }
        String script = new ClassPathResource("db/demo/seed.sql").getContentAsString(StandardCharsets.UTF_8)
                .lines()
                .filter(line -> !line.strip().equalsIgnoreCase("BEGIN;") && !line.strip().equalsIgnoreCase("COMMIT;"))
                .collect(Collectors.joining("\n"));
        tx.executeWithoutResult(s -> jdbc.execute(script)); // all or nothing
        log.info("Loaded demo data: 2 companies, 4 cards");
    }
}
