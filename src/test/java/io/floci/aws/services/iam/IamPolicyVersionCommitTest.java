package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.PolicyVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A managed policy's default version is an authorization input: a refused store write must leave every reader the
 * versions, the default and the version counter the store holds.
 */
class IamPolicyVersionCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String V1 = policyDocument("one");
    private static final String V2 = policyDocument("two");
    private static final String V3 = policyDocument("three");

    private final AtomicBoolean refuse = new AtomicBoolean();
    private IamService iam;
    private String policyArn;
    private String userKeyId;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, IamPolicy> policies = new InMemoryStorage<>() {
            @Override
            public void put(String key, IamPolicy value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the policy store refused the write");
                }
                super.put(key, value);
            }
        };
        iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), policies,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), false);
        iam.createUser("alice", "/");
        userKeyId = iam.createAccessKey("alice").getAccessKeyId();
        policyArn = iam.createPolicy("managed", "/", null, V1, Map.of()).getArn();
        iam.attachUserPolicy("alice", policyArn);
        iam.createPolicyVersion(policyArn, V2, false);
    }

    /** The default document IAM evaluates for the attached policy: what the authorization path reads. */
    private String evaluatedDocument() {
        return iam.heldPolicies(userKeyId).orElseThrow().identity().stream()
                .filter(held -> policyArn.equals(held.arn())).findFirst().orElseThrow().document();
    }

    private List<String> versionIds() {
        return iam.listPolicyVersions(policyArn).stream().map(PolicyVersion::getVersionId).toList();
    }

    private String defaultId() {
        return iam.listPolicyVersions(policyArn).stream().filter(PolicyVersion::isDefaultVersion)
                .map(PolicyVersion::getVersionId).findFirst().orElseThrow();
    }

    @Test
    void aRefusedNewDefaultVersionLeavesTheDefaultDocumentTheStoreHolds() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.createPolicyVersion(policyArn, V3, true));

        assertEquals(V1, evaluatedDocument());
        assertEquals(List.of("v1", "v2"), versionIds());
        assertEquals("v1", defaultId());
        assertEquals("v1", iam.getPolicy(policyArn).getDefaultVersionId());
    }

    @Test
    void aRefusedNewVersionDoesNotSpendAVersionNumber() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> iam.createPolicyVersion(policyArn, V3, false));
        refuse.set(false);

        PolicyVersion created = iam.createPolicyVersion(policyArn, V3, false);

        assertEquals("v3", created.getVersionId());
        assertEquals(List.of("v1", "v2", "v3"), versionIds());
    }

    @Test
    void aRefusedSetDefaultLeavesTheDefaultVersionAndItsFlags() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.setDefaultPolicyVersion(policyArn, "v2"));

        assertEquals(V1, evaluatedDocument());
        assertEquals("v1", defaultId());
        assertTrue(iam.getPolicyVersion(policyArn, "v1").isDefaultVersion());
        assertFalse(iam.getPolicyVersion(policyArn, "v2").isDefaultVersion());
    }

    @Test
    void aRefusedVersionDeleteLeavesTheVersionInPlace() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.deletePolicyVersion(policyArn, "v2"));

        assertEquals(List.of("v1", "v2"), versionIds());
    }

    @Test
    void aRefusedClearLeavesEveryVersionInPlace() {
        iam.detachUserPolicy("alice", policyArn);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> iam.clearNonDefaultPolicyVersions(policyArn));

        assertEquals(List.of("v1", "v2"), versionIds());
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredVersions() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> iam.setDefaultPolicyVersion(policyArn, "v2"));
        refuse.set(false);

        iam.setDefaultPolicyVersion(policyArn, "v2");
        iam.deletePolicyVersion(policyArn, "v1");

        assertEquals(V2, evaluatedDocument());
        assertEquals(List.of("v2"), versionIds());
    }

    @Test
    void aVersionAReaderTookKeepsItsFlagAfterALaterWrite() {
        PolicyVersion before = iam.getPolicyVersion(policyArn, "v1");

        iam.setDefaultPolicyVersion(policyArn, "v2");

        assertTrue(before.isDefaultVersion());
        assertFalse(iam.getPolicyVersion(policyArn, "v1").isDefaultVersion());
        assertTrue(iam.getPolicyVersion(policyArn, "v2").isDefaultVersion());
        assertEquals(V2, evaluatedDocument());
    }
}
