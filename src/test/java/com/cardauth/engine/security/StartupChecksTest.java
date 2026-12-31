package com.cardauth.engine.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cardauth.engine.CardAuthApplication;
import com.cardauth.engine.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Dangerous settings stop the app from starting. Uses the same variable names a host would set. */
@Testcontainers
class StartupChecksTest {

    private static final String REMOTE = "jdbc:postgresql://db.example.com:5432/cardauth";
    private static final String KEY = "k".repeat(StartupChecks.MIN_KEY_LENGTH);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static Stream<Arguments> dangerous() {
        return Stream.of(
                Arguments.of("DEMO_SEED", Map.of("DEMO_SEED", "true")),
                Arguments.of("SIMULATOR_AUTO_START", Map.of("SIMULATOR_AUTO_START", "true")),
                Arguments.of("DB_PASSWORD", Map.of("DB_URL", REMOTE)),
                Arguments.of("NETWORK_API_KEY", Map.of("NETWORK_API_KEY", "local-network-key")),
                Arguments.of("INVESTIGATOR_KEY", Map.of("INVESTIGATOR_KEY", "local-investigator-key")),
                Arguments.of("the same", Map.of("NETWORK_API_KEY", KEY, "INVESTIGATOR_KEY", KEY)),
                Arguments.of("ADMIN_EMAIL", Map.of("DEMO_MODE", "true", "ADMIN_EMAIL", "boss@bank.test")));
    }

    @ParameterizedTest
    @MethodSource
    void dangerous(String named, Map<String, String> variables) throws Exception {
        assertThat(problems(variables, false)).singleElement().asString().contains(named);
    }

    static Stream<Map<String, String>> fine() {
        return Stream.of(
                Map.of(),
                Map.of("DEMO_MODE", "true", "NETWORK_API_KEY", "local-network-key"), // make run
                Map.of("DEMO_MODE", "true", "SIMULATOR_AUTO_START", "true", "DB_URL", REMOTE, "DB_PASSWORD", "x"), // live demo
                Map.of("DB_URL", REMOTE, "DB_PASSWORD", "x", "NETWORK_API_KEY", KEY, "INVESTIGATOR_KEY", KEY + "2",
                        "ADMIN_EMAIL", "boss@bank.test", "ADMIN_PASSWORD", "a long first password"));
    }

    @ParameterizedTest
    @MethodSource
    void fine(Map<String, String> variables) throws Exception {
        assertThat(problems(variables, false)).isEmpty();
    }

    @Test
    void demoModeNeverStartsOnADatabaseWithRealAccounts() {
        start("DEMO_MODE=false", "ADMIN_EMAIL=boss@bank.test", "ADMIN_PASSWORD=a long first password").close();
        assertThatThrownBy(() -> start("DEMO_MODE=true").close())
                .hasStackTraceContaining("DEMO_MODE is on, but this database has accounts with passwords");
        JdbcTemplate db = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        assertThat(db.queryForObject("SELECT count(*) FROM companies", Integer.class)).isZero(); // no demo data either
        start("DEMO_MODE=false").close(); // and the real one still starts
    }

    private static ConfigurableApplicationContext start(String... variables) {
        List<String> settings = new ArrayList<>(List.of("PORT=0", "DB_URL=" + POSTGRES.getJdbcUrl(),
                "DB_USER=" + POSTGRES.getUsername(), "DB_PASSWORD=" + POSTGRES.getPassword()));
        settings.addAll(List.of(variables));
        return new SpringApplication(CardAuthApplication.class)
                .run(settings.stream().map(s -> "--" + s).toArray(String[]::new));
    }

    @Test
    void everySettingIsInTheExampleFile() throws Exception {
        String example = Files.readString(Path.of(".env.example"));
        Matcher used = Pattern.compile("\\$\\{([A-Z_]+)").matcher(
                new ClassPathResource("application.yml").getContentAsString(StandardCharsets.UTF_8));
        assertThat(used.results().map(m -> m.group(1)).distinct())
                .allSatisfy(name -> assertThat(example).containsPattern("(?m)^" + name + "="));
    }

    /** Reads the real application.yml, so a renamed variable or a changed default fails here. */
    private static List<String> problems(Map<String, String> variables, boolean hasRealUsers) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("host", Map.copyOf(variables)));
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        AppProperties app = Binder.get(env).bind("app", AppProperties.class).get();
        return StartupChecks.problems(app, env.getProperty("spring.datasource.url"),
                env.getProperty("spring.datasource.password"), hasRealUsers);
    }
}
