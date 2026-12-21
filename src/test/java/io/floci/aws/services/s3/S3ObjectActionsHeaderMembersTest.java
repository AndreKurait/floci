package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Every header the generated table names as setting what an S3 operation's conditionally required action governs is
 * one a request sent as JSON is read for, through the member botocore gives it, so a regeneration naming another
 * header fails here rather than leaving that header unread for such a request.
 */
class S3ObjectActionsHeaderMembersTest {

    @Test
    void everySettingHeaderOfTheGeneratedTableIsReadFromItsMember() throws Exception {
        JsonNode table;
        try (InputStream in = getClass().getResourceAsStream("/aws/iam-authorized-actions.json")) {
            table = JacksonConfig.jsonMapper().readTree(in);
        }
        Set<String> named = new TreeSet<>();
        table.path("settingHeaders").path("s3").properties().forEach(operation -> operation.getValue()
                .forEach(setting -> setting.path("headers").forEach(header -> named.add(header.asString()))));

        assertFalse(named.isEmpty());
        Set<String> unread = new TreeSet<>(named);
        unread.removeAll(S3ObjectActions.headersReadFromMembers());
        assertEquals(Set.of(), unread);
    }
}
