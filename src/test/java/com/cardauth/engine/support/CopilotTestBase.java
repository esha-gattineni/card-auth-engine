package com.cardauth.engine.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Tests that need the AI copilot: the engine is pointed at {@link FakeCopilot}. */
public abstract class CopilotTestBase extends PostgresTestBase {

    @DynamicPropertySource
    static void copilot(DynamicPropertyRegistry registry) {
        registry.add("app.copilot.base-url", FakeCopilot::url);
        registry.add("app.copilot.api-key", () -> "test-key");
    }
}
