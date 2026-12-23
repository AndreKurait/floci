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

    /**
     * The tags an object's creation carries, and the {@code x-amz-tagging-directive} that decides whether a copy
     * takes them, are headers of a request sent as JSON as well: each the table of tag-on-create operations names for
     * S3 is read from its member.
     */
    @Test
    void everyTaggingHeaderOfTheTagOnCreateTableIsReadFromItsMember() throws Exception {
        JsonNode table;
        try (InputStream in = getClass().getResourceAsStream("/aws/iam-tag-on-create.json")) {
            table = JacksonConfig.jsonMapper().readTree(in);
        }
        Set<String> named = new TreeSet<>();
        table.path("operations").properties().stream().filter(operation -> operation.getKey().startsWith("s3:"))
                .forEach(operation -> operation.getValue().path("tags").forEach(tags -> {
                    named.add(tags.path("header").asString(""));
                    named.add(tags.path("when").path("header").asString(""));
                }));
        named.remove("");

        assertFalse(named.isEmpty());
        Set<String> unread = new TreeSet<>(named);
        unread.removeAll(S3ObjectActions.headersReadFromMembers());
        assertEquals(Set.of(), unread);
    }
}
