package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The IAM actions of S3's operations, and what the ACL headers of an S3 creation need beside the creation itself. */
class S3ObjectActionsTest {

    private static final Pattern NAMED_OPERATION = Pattern.compile("S3ObjectActions\\.forOperation\\(\"(\\w+)\"\\)");
    private static final Pattern NAMED_CONTROL_OPERATION =
            Pattern.compile("S3ObjectActions\\.forControlOperation\\(\"(\\w+)\"\\)");

    /**
     * S3's own checks name the action of the operation they handle as the IAM table gives it, so a rename the table
     * reads from the Service Reference, by S3's model or as a version's counterpart applies to them as it does to IAM.
     */
    @ParameterizedTest
    @CsvSource({
            "CreateBucket, s3:CreateBucket",
            "DeleteBucketCors, s3:PutBucketCORS",
            "GetPublicAccessBlock, s3:GetBucketPublicAccessBlock",
            "DeleteBucketReplication, s3:PutReplicationConfiguration",
            "ListObjectVersions, s3:ListBucketVersions",
            "HeadBucket, s3:ListBucket",
            "HeadObject, s3:GetObject",
            "UploadPartCopy, s3:PutObject",
            "ListParts, s3:ListMultipartUploadParts",
            "GetObjectTagging, s3:GetObjectTagging"
    })
    void anOperationIsCheckedAsTheActionTheIamTableGivesIt(String operation, String action) {
        assertEquals(action, S3ObjectActions.forOperation(operation));
    }

    /** S3 Control's operations are checked as the IAM table gives them for that model's requests. */
    @ParameterizedTest
    @CsvSource({
            "GetPublicAccessBlock, s3:GetAccountPublicAccessBlock",
            "PutAccessPointPolicy, s3:PutAccessPointPolicy"
    })
    void aControlOperationIsCheckedAsTheActionTheIamTableGivesItsModel(String operation, String action) {
        assertEquals(action, S3ObjectActions.forControlOperation(operation));
    }

    /**
     * An operation name the table does not hold is checked as {@code s3:<name>}, an action no policy names, so each
     * operation S3's own checks name must be one of S3's model: a misspelt name would leave a Deny on the real action
     * unread.
     */
    @Test
    void everyOperationS3sOwnChecksNameIsOneOfItsModel() throws IOException {
        assertEveryNamedOperationIsOneOf("s3", NAMED_OPERATION);
    }

    /** Likewise, each S3 Control operation S3's own checks name must be one of S3 Control's model. */
    @Test
    void everyControlOperationS3sOwnChecksNameIsOneOfS3ControlsModel() throws IOException {
        assertEveryNamedOperationIsOneOf("s3control", NAMED_CONTROL_OPERATION);
    }

    private static void assertEveryNamedOperationIsOneOf(String model, Pattern naming) throws IOException {
        JsonNode operations;
        try (InputStream routes = S3ObjectActionsTest.class.getResourceAsStream("/aws/rest-routes.json")) {
            operations = JacksonConfig.jsonMapper().readTree(routes).path("models").path(model).path("operations");
        }
        List<String> named = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                Matcher matcher = naming.matcher(Files.readString(source));
                while (matcher.find()) {
                    named.add(matcher.group(1));
                }
            }
        }
        assertFalse(named.isEmpty());
        assertEquals(new TreeSet<>(), new TreeSet<>(named.stream().filter(name -> !operations.has(name)).toList()));
    }

    private static final List<String> GRANT_HEADERS = List.of("x-amz-grant-read", "x-amz-grant-write",
            "x-amz-grant-read-acp", "x-amz-grant-write-acp", "x-amz-grant-full-control");
    private static final String GRANTEE = "id=\"79a59df900b949e55d96a1e698fbacedfd6e09d98eacf8f8d5218e7cd47ef2be\"";

    /**
     * A bucket's creation setting an ACL by a grant header needs {@code s3:PutBucketAcl}, as one setting a canned ACL
     * other than the private one does, whatever canned ACL comes with it; a blank header sets none.
     */
    @Test
    void aBucketCreationWithAGrantHeaderNeedsThePermissionToSetItsAcl() {
        assertEquals(List.of(), S3ObjectActions.bucketCreationActions(Map.<String, String>of()::get));
        assertEquals(List.of(), S3ObjectActions.bucketCreationActions(Map.of("x-amz-acl", "private")::get));
        assertEquals(List.of("s3:PutBucketAcl"),
                S3ObjectActions.bucketCreationActions(Map.of("x-amz-acl", "public-read")::get));
        for (String header : GRANT_HEADERS) {
            assertEquals(List.of("s3:PutBucketAcl"),
                    S3ObjectActions.bucketCreationActions(Map.of(header, GRANTEE)::get), header);
            assertEquals(List.of("s3:PutBucketAcl"), S3ObjectActions.bucketCreationActions(
                    Map.of("x-amz-acl", "private", header, GRANTEE)::get), header);
            assertEquals(List.of(), S3ObjectActions.bucketCreationActions(Map.of(header, " ")::get), header);
        }
    }

    /**
     * An explicit private ACL is the default one, which changes no ACL and needs no permission to set one, only when
     * no grant header sets one beside it.
     */
    @Test
    void anExplicitPrivateAclIsTheDefaultOnlyWithoutAGrantHeader() {
        IamAuthorizedActions.Companion acl = IamAuthorizedActions.companions("s3:PutObject").stream()
                .filter(companion -> "s3:PutObjectAcl".equals(companion.action()) && "ACL".equals(companion.member()))
                .findFirst().orElseThrow();
        assertTrue(S3ObjectActions.isDefaultPrivateAcl(acl, Map.of("x-amz-acl", "private")::get));
        assertFalse(S3ObjectActions.isDefaultPrivateAcl(acl, Map.of("x-amz-acl", "public-read")::get));
        assertFalse(S3ObjectActions.isDefaultPrivateAcl(acl, Map.<String, String>of()::get));
        for (String header : GRANT_HEADERS) {
            assertFalse(S3ObjectActions.isDefaultPrivateAcl(acl,
                    Map.of("x-amz-acl", "private", header, GRANTEE)::get), header);
            assertTrue(S3ObjectActions.isDefaultPrivateAcl(acl, Map.of("x-amz-acl", "private", header, " ")::get),
                    header);
        }
    }
}
