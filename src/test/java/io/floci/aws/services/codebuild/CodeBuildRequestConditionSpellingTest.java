package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeBuildRequestConditionSpellingTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeBuildRequestConditionSpelling spelling = new CodeBuildRequestConditionSpelling();

    @ParameterizedTest
    @CsvSource({"environment,null", "environment,missing", "override,null", "override,missing"})
    void defaultsOnlyEnvironmentValuesWithoutChangingTheOriginalBody(String member, String value) throws Exception {
        String variables = "[{\"name\":\"MODE\",\"value\":\"safe\"},{\"name\":\"MODE\""
                + ("null".equals(value) ? ",\"value\":null" : "") + "}]";
        JsonNode sent = mapper.readTree(("environment".equals(member)
                ? "{\"environment\":{\"environmentVariables\":%s},\"description\":null}"
                : "{\"environmentVariablesOverride\":%s,\"description\":null}").formatted(variables));
        JsonNode original = sent.deepCopy();

        JsonNode prepared = spelling.requestBody(sent);
        JsonNode values = "environment".equals(member) ? prepared.at("/environment/environmentVariables")
                : prepared.path("environmentVariablesOverride");
        assertEquals("safe", values.get(0).path("value").asString());
        assertTrue(values.get(1).has("value"));
        assertEquals("", values.get(1).path("value").asString());
        assertTrue(prepared.path("description").isNull());
        assertEquals(original, sent);
    }

    @Test
    void anAbsentEnvironmentDoesNotAcquireVariablesOrChangeOtherNulls() throws Exception {
        JsonNode sent = mapper.readTree("{\"source\":{\"location\":null},\"name\":\"project\"}");
        JsonNode prepared = spelling.requestBody(sent);
        assertEquals(sent, prepared);
        assertFalse(prepared.has("environment"));
        assertFalse(prepared.has("environmentVariablesOverride"));
        assertTrue(prepared.at("/source/location").isNull());
    }
}
