package io.floci.aws.services.s3;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the ACL headers of an S3 creation need beside the creation itself. */
class S3ObjectActionsTest {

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
