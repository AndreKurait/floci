package io.floci.aws.core.common;

import io.floci.aws.core.common.TagOnCreate.TagCheck;
import io.floci.aws.core.common.TagOnCreate.Tagging;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Where the tags a create carries are checked. A create's tagging action is checked on the resource it makes, except
 * where AWS was measured to check it on the operation's own resource: a tagged {@code s3tables:CreateTable} is
 * checked as {@code s3tables:TagResource} on the table bucket, which a grant on the bucket's tables does not reach.
 */
class TagOnCreateOperationScopeTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private static final String BUCKET = "arn:aws:s3tables:" + REGION + ":" + ACCOUNT + ":bucket/analytics";
    private static final String ITS_TABLES = BUCKET + "/table/*";
    private static final String A_TAGGED_BUCKET = "{\"name\":\"analytics\",\"tags\":{\"team\":\"data\"}}";

    private static Tagging tagging(String operation, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.valueOf("application/json"));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        return TagOnCreate.of(operation, request).orElseThrow();
    }

    private static List<TagCheck> checks(String operation, Tagging tagging, List<String> created,
                                         List<String> resources) {
        return TagOnCreate.checks(tagging, operation, "s3tables:TagResource", tagging.checked(), created, resources,
                List.of(), "aws", REGION, ACCOUNT, resource -> Optional.empty());
    }

    @Test
    void aTaggedCreateTableIsCheckedOnTheTableBucketAndNotOnTheTableItMakes() {
        Tagging tagging = tagging("s3tables:CreateTable",
                "{\"name\":\"events\",\"format\":\"ICEBERG\",\"tags\":{\"team\":\"data\"}}");

        List<TagCheck> checks = checks("s3tables:CreateTable", tagging, List.of(ITS_TABLES), List.of(BUCKET));

        assertTrue(tagging.onOperation());
        assertEquals(List.of("s3tables:TagResource"), tagging.actions());
        assertEquals(1, checks.size());
        assertEquals(List.of(BUCKET), checks.getFirst().resources());
        assertEquals(Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team")),
                checks.getFirst().context());
    }

    /**
     * The control: a create the table does not mark is checked on what it makes, as a CreateTableBucket its bucket,
     * without its tags as the bucket's and with them, as nothing says here whether that is there.
     */
    @Test
    void aCreateTheTableDoesNotMarkIsCheckedOnTheResourceItMakes() {
        Tagging tagging = tagging("s3tables:CreateTableBucket", A_TAGGED_BUCKET);

        List<TagCheck> checks = checks("s3tables:CreateTableBucket", tagging, List.of(BUCKET), List.of("*"));

        assertFalse(tagging.onOperation());
        assertEquals(List.of(List.of(BUCKET), List.of(BUCKET)), checks.stream().map(TagCheck::resources).toList());
        assertEquals(List.of(List.of(), List.of("data")), checks.stream()
                .map(check -> check.context().getOrDefault("aws:ResourceTag/team", List.of())).toList());
    }

    /** A create whose request names nothing it makes is checked on the operation's own resources, marked or not. */
    @Test
    void aCreateThatNamesNothingItMakesIsCheckedOnTheOperationsOwnResources() {
        Tagging tagging = tagging("s3tables:CreateTableBucket", A_TAGGED_BUCKET);

        assertEquals(List.of("*"), checks("s3tables:CreateTableBucket", tagging, List.of(), List.of("*")).getFirst()
                .resources());
    }
}
