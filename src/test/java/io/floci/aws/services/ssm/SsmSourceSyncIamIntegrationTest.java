package io.floci.aws.services.ssm;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ResourceDataSyncItem;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.trustPolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmSourceSyncIamIntegrationTest extends SsmSourceSyncFixture {
    private static final String LIST = "ssm:ListResourceDataSync";
    private static final String UPDATE = "ssm:UpdateResourceDataSync";
    private static final String MUTATIONS =
            "[\"ssm:CreateResourceDataSync\",\"ssm:UpdateResourceDataSync\",\"ssm:DeleteResourceDataSync\"]";

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void namedGrantsAuthorizeExactlyOneSyncAndDeniedMutationsPreserveCompleteRows(String region) {
        verifyExactGrants(region, region.startsWith("us-gov-") ? "aws-us-gov" : "aws");
    }

    @Test
    void listingRequiresWildcardResourceAndSourceConditionsMatchTheReturnedCollection() {
        openWithSource(account.id());
        Map<String, ResourceDataSyncItem> before = syncs(root);
        grant(statement("Allow", LIST, arn("source")));
        assertDenied(() -> syncs(user));
        grant(allowOfType("\"" + LIST + "\"", "*", SOURCE));
        assertEquals(before, syncs(user));
        assertDenied(() -> user.listResourceDataSync());
        assertDenied(() -> user.listResourceDataSync(request -> request.syncType("SyncToDestination")));
        grant(allowOfType("\"" + LIST + "\"", "*", "SyncToDestination"));
        assertEquals(List.of(), user.listResourceDataSync().resourceDataSyncItems());
        assertDenied(() -> syncs(user));
        assertEquals(before, syncs(root));
    }

    @Test
    void syncTypeConditionsDenyEachSourceMutationWithoutChangingTheCollection() {
        openWithSource(account.id());
        create(root, "sibling");
        ResourceDataSyncItem sibling = syncs(root).get("sibling");
        grant(allowOfType(MUTATIONS, "*", "SyncToDestination"));
        assertMutationsDenied("denied", "source", "us-west-2");
        grant(allowOfType("\"" + UPDATE + "\"", arn("source"), SOURCE));
        update(user, "source", "us-west-2");
        assertEquals(sibling, syncs(root).get("sibling"));
        assertEquals(List.of("us-west-2"), syncs(root).get("source").syncSource().sourceRegions());
    }

    @Test
    void aSignedStsSessionPolicyCapsTheSameNamedSync() {
        openWithSource(account.id());
        Map<String, ResourceDataSyncItem> before = syncs(root);
        String role = iam.createRole(request -> request.roleName("source-sync").assumeRolePolicyDocument(
                trustPolicy("{\"AWS\":\"arn:aws:iam::" + account.id() + ":root\"}"))).role().arn();
        iam.putRolePolicy(request -> request.roleName("source-sync").policyName("grants").policyDocument(
                policyOf(statement("Allow", List.of(LIST, UPDATE), "*"))));
        Credentials credentials = account.client(StsClient.builder()).assumeRole(request -> request.roleArn(role)
                .roleSessionName("source-sync").policy(policyOf(statement("Allow", LIST, "*") + ","
                        + statement("Allow", UPDATE, arn("other"))))).credentials();
        try (SsmClient session = client(AwsSessionCredentials.create(credentials.accessKeyId(),
                credentials.secretAccessKey(), credentials.sessionToken()))) {
            assertEquals(before, syncs(session));
            assertDenied(() -> update(session, "source", "us-west-2"));
            assertEquals(before, syncs(root));
        }
    }

    @Test
    void anExplicitDenyOverridesTheExactNamedAllowWithoutMutatingAnySource() {
        openWithSource(account.id());
        grant(statement("Allow", "ssm:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":" + MUTATIONS
                + ",\"Resource\":\"" + arn("source") + "\"}");
        assertMutationsDenied("source", "source", "us-west-2");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aServiceControlPolicyRestrictsTheNamedSourceForMemberRootAndUser(boolean rootCaller) {
        OrganizationsClient organizations = account.client(OrganizationsClient.builder());
        organizations.createOrganization(request -> request.featureSet("ALL"));
        String organizationRoot = organizations.listRoots().roots().getFirst().id();
        organizations.enablePolicyType(request -> request.rootId(organizationRoot).policyType("SERVICE_CONTROL_POLICY"));
        String member = organizations.createAccount(request -> request.accountName("source-sync-member")
                .email(UUID.randomUUID() + "@example.test")).createAccountStatus().accountId();
        openWithSource(member);
        create(root, "sibling");
        grant(statement("Allow", "ssm:*", "*"));
        Map<String, ResourceDataSyncItem> before = syncs(root);
        String policyId = organizations.createPolicy(request -> request.name("source-sync-ceiling")
                .type("SERVICE_CONTROL_POLICY").description("Source sync")
                .content(policyOf(statement("Deny", UPDATE, arn("source"))))).policy().policySummary().id();
        organizations.attachPolicy(request -> request.policyId(policyId).targetId(member));

        SsmClient caller = rootCaller ? root : user;
        assertEquals(before, syncs(caller));
        assertDenied(() -> update(caller, "source", "us-west-2"));
        assertEquals(before, syncs(root));
        update(caller, "sibling", "us-west-2");
        assertEquals(before.get("source"), syncs(root).get("source"));
        assertEquals(List.of("us-west-2"), syncs(root).get("sibling").syncSource().sourceRegions());
    }

    private void openWithSource(String owner) {
        open(owner, "us-east-1", "aws");
        create(root, "source");
    }

    /** {@code actions} is a JSON string or array. */
    private static String allowOfType(String actions, String resource, String syncType) {
        return """
                {"Effect":"Allow","Action":%s,"Resource":"%s",
                "Condition":{"StringEquals":{"ssm:SyncType":"%s"}}}""".formatted(actions, resource, syncType);
    }
}
