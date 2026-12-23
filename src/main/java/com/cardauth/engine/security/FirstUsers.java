package com.cardauth.engine.security;

import com.cardauth.engine.config.AppProperties;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** On startup: the demo's one-click visitors, or the first real admin from ADMIN_EMAIL and ADMIN_PASSWORD. */
@Component
@Order(2) // after DemoDataLoader has created the companies
class FirstUsers implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FirstUsers.class);

    private final AccountService accounts;
    private final AppProperties properties;
    private final JdbcClient jdbc;

    FirstUsers(AccountService accounts, AppProperties properties, JdbcClient jdbc) {
        this.accounts = accounts;
        this.properties = properties;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.demo().enabled()) {
            log.warn("DEMO MODE: anyone can sign in without a password. Never use it with real data.");
            demoUser("admin@demo.local", "Bank admin", null);
            demoUser("acme@demo.local", "Acme Robotics finance", "c0000000-0000-0000-0000-000000000001");
            demoUser("tiny@demo.local", "Tiny Coffee finance", "c0000000-0000-0000-0000-000000000002");
            return;
        }
        accounts.signOutDemoUsers();
        AppProperties.Admin admin = properties.admin();
        if (admin != null && admin.email() != null && !admin.email().isBlank() && !accounts.hasRealUsers()) {
            if (admin.password() == null || admin.password().length() < 12) {
                throw new IllegalStateException("ADMIN_PASSWORD must be at least 12 characters");
            }
            accounts.createUser(admin.email(), "Admin", admin.password(), null);
            log.info("Created the first admin account");
        }
    }

    private void demoUser(String email, String name, String companyId) {
        jdbc.sql("""
                        INSERT INTO app_users (email, name, role, company_id)
                        SELECT :email, :name, :role, CAST(:company AS uuid)
                         WHERE CAST(:company AS uuid) IS NULL
                            OR EXISTS (SELECT 1 FROM companies WHERE id = CAST(:company AS uuid))
                        ON CONFLICT DO NOTHING
                        """)
                .param("email", email).param("name", name).param("company", companyId)
                .param("role", (companyId == null ? Role.ISSUER_ADMIN : Role.FINANCE_ADMIN).dbValue())
                .update();
    }
}
