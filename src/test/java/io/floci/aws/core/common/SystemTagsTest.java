package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SystemTagsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STACK_NAME = "aws:cloudformation:stack-name";

    @Test
    void theyDoNotCountTowardsTheTagsAResourceCanHave() {
        assertEquals(1, SystemTags.counted(Map.of(STACK_NAME, "s", "AWS:other", "o", "a", "b")));
        assertEquals(1, SystemTags.counted(MAPPER.readTree("{\"" + STACK_NAME + "\": \"s\", \"a\": \"b\"}")));
        assertEquals(3, SystemTags.counted(MAPPER.readTree("[{\"Key\": \"" + STACK_NAME
                + "\"}, {\"key\": \"a\"}, {\"Key\": \"awsome\"}, {}]")));
    }
}
