package io.floci.aws.services.iam;

import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.testutil.S3OnlySessions;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A service-call key stands for a service principal's calls for one source, never for an IAM identity: what it may do
 * and for which source come from its registration alone, the caller context IAM reads for a key allows it nothing,
 * and it names no IAM principal.
 */
class ServiceCallKeyTest {

    private static final String WORKSPACE_A = "arn:aws:aps:us-east-1:000000000000:workspace/ws-a";
    private static final String WORKSPACE_B = "arn:aws:aps:us-east-1:111111111111:workspace/ws-b";

    @Test
    void aServiceCallKeyIsNoIamIdentity() {
        IamService iam = S3OnlySessions.create().iam();
        ServiceCallKey key = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"), WORKSPACE_A,
                "000000000000");

        CallerContext context = iam.resolveCallerContext(key.accessKeyId());
        // Allowed nothing as an identity, rather than let through as a key IAM does not know.
        assertNotNull(context);
        assertTrue(context.identityPolicies().isEmpty());
        assertNull(context.principalArn());
        assertTrue(iam.resolveCallerArns(key.accessKeyId()).isEmpty());
        assertTrue(iam.forwardAccess(key.accessKeyId()).isEmpty());
        assertTrue(iam.presignedScope(key.accessKeyId()).isEmpty());
        // Not an access key IAM holds or lists, nor an account's root.
        assertTrue(iam.findAccessKey(key.accessKeyId()).isEmpty());
        assertTrue(!iam.isKnownAccessKey(key.accessKeyId()));
        assertTrue(!key.accessKeyId().matches("\\d{12}"));
        // Its requests run in its source's account.
        assertEquals("000000000000", iam.resolveAccountId(key.accessKeyId()).orElseThrow());
    }

    /** Each source gets a key of its own, which stands for that source alone. */
    @Test
    void eachSourceGetsItsOwnKey() {
        IamService iam = S3OnlySessions.create().iam();
        ServiceCallKey a = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"), WORKSPACE_A,
                "000000000000");
        ServiceCallKey b = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"), WORKSPACE_B,
                "111111111111");

        assertNotEquals(a.accessKeyId(), b.accessKeyId());
        assertNotEquals(a.secretAccessKey(), b.secretAccessKey());
        assertEquals(WORKSPACE_A, iam.serviceCallKey(a.accessKeyId()).orElseThrow().sourceArn());
        assertEquals(WORKSPACE_B, iam.serviceCallKey(b.accessKeyId()).orElseThrow().sourceArn());
        assertEquals("111111111111", iam.resolveAccountId(b.accessKeyId()).orElseThrow());
        assertEquals(Set.of("sns:Publish"), iam.serviceCallKey(a.accessKeyId()).orElseThrow().actions());

        iam.retireServiceCallKey(a.accessKeyId());

        assertTrue(iam.serviceCallKey(a.accessKeyId()).isEmpty());
        assertTrue(iam.serviceCallKey(b.accessKeyId()).isPresent());
    }

    /** Nothing that renders a key shows its secret. */
    @Test
    void aServiceCallKeyRendersWithoutItsSecret() {
        IamService iam = S3OnlySessions.create().iam();
        ServiceCallKey key = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"), WORKSPACE_A,
                "000000000000");

        assertTrue(!key.toString().contains(key.secretAccessKey()), key.toString());
    }
}
