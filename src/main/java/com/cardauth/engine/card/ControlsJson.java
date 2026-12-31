package com.cardauth.engine.card;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;

/** How card rules are stored as JSON in Postgres: the same snake_case shape the API uses. */
public final class ControlsJson {

    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults() // reads and writes rules exactly as before
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .changeDefaultPropertyInclusion(i -> i.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();

    private ControlsJson() {
    }

    public static String write(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    public static CardControls readControls(String json) {
        return read(json, new TypeReference<>() { });
    }

    public static List<VelocityLimit> readVelocity(String json) {
        return read(json, new TypeReference<>() { });
    }

    private static <T> T read(String json, TypeReference<T> type) {
        if (json == null) {
            return null;
        }
        try {
            return JSON.readValue(json, type);
        } catch (JacksonException e) {
            throw new IllegalStateException("Stored card rules are not valid JSON", e);
        }
    }
}
