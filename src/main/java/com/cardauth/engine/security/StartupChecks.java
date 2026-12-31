package com.cardauth.engine.security;

import com.cardauth.engine.config.AppProperties;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Refuses to start with settings that would open the demo's doors on real data, or leave a password
 * everyone can read in this repo. Runs before the server accepts its first request.
 */
@Component
class StartupChecks implements InitializingBean {

    static final int MIN_KEY_LENGTH = 32;

    private final AppProperties app;
    private final AccountService accounts;
    private final String dbUrl;
    private final String dbPassword;

    StartupChecks(AppProperties app, AccountService accounts, @Value("${spring.datasource.url}") String dbUrl,
                  @Value("${spring.datasource.password}") String dbPassword) {
        this.app = app;
        this.accounts = accounts;
        this.dbUrl = dbUrl;
        this.dbPassword = dbPassword;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> problems = problems(app, dbUrl, dbPassword, accounts.hasRealUsers());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Refusing to start:\n- " + String.join("\n- ", problems)
                    + "\nSee docs/security.md");
        }
    }

    static List<String> problems(AppProperties app, String dbUrl, String dbPassword, boolean hasRealUsers) {
        List<String> problems = new ArrayList<>();
        if (app.demo().enabled()) {
            if (hasRealUsers) {
                problems.add("DEMO_MODE is on, but this database has accounts with passwords. "
                        + "Demo mode would let anyone in as the bank's admin. Turn it off or use another database");
            }
            if (isSet(app.admin().email()) || isSet(app.admin().password())) {
                problems.add("DEMO_MODE is on together with ADMIN_EMAIL or ADMIN_PASSWORD. "
                        + "Choose one: a demo anyone can enter, or a real admin");
            }
            return problems;
        }
        if (app.demo().seedOnStartup()) {
            problems.add("DEMO_SEED would put made-up companies in a real database. It needs DEMO_MODE");
        }
        if (app.simulator().autoStart()) {
            problems.add("SIMULATOR_AUTO_START would make fake payments on real cards. It needs DEMO_MODE");
        }
        if (dbPassword.equals("cardauth") && !isOnThisComputer(dbUrl)) {
            problems.add("DB_PASSWORD is the default from this repo. Set your own");
        }
        checkKey(problems, "NETWORK_API_KEY", app.networkApiKey());
        checkKey(problems, "INVESTIGATOR_KEY", app.investigator().key());
        if (isSet(app.networkApiKey()) && app.networkApiKey().equals(app.investigator().key())) {
            problems.add("NETWORK_API_KEY and INVESTIGATOR_KEY are the same. The AI's key must only open the evidence");
        }
        return problems;
    }

    private static void checkKey(List<String> problems, String name, String key) {
        if (isSet(key) && key.strip().length() < MIN_KEY_LENGTH) {
            problems.add(name + " is shorter than " + MIN_KEY_LENGTH + " characters. Make one with: openssl rand -hex 32");
        }
    }

    private static boolean isOnThisComputer(String dbUrl) {
        return dbUrl.startsWith("jdbc:postgresql://localhost:") || dbUrl.startsWith("jdbc:postgresql://127.0.0.1:")
                || dbUrl.startsWith("jdbc:postgresql://localhost/") || dbUrl.startsWith("jdbc:postgresql://127.0.0.1/");
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
