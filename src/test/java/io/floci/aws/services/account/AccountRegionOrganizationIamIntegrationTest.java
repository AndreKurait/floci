package io.floci.aws.services.account;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.organizations.OrganizationsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.account.AccountRegionViews.TARGET;
import static io.floci.aws.services.account.AccountRegionViews.settled;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the management account and a delegated administrator need to see and change a member's Regions. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AccountRegionOrganizationIamIntegrationTest {

    private static final String PRINCIPAL = "account.amazonaws.com";

    @RegisterExtension
    final TestAccount management = new TestAccount();
    @RegisterExtension
    final TestAccount delegate = new TestAccount();
    @RegisterExtension
    final TestAccount target = new TestAccount();

    @Inject
    MutableClock clock;

    private final OrganizationsClient organizations = management.client(OrganizationsClient.builder());
    private final AccountClient member = target.client(AccountClient.builder());
    private String organization;
    private Map<String, String> before;

    @BeforeEach
    void createOrganization() {
        organization = organizations.createOrganization(request -> request.featureSet("ALL")).organization().id();
        for (TestAccount invited : List.of(delegate, target)) {
            String handshake = organizations.inviteAccountToOrganization(request -> request
                    .target(party -> party.id(invited.id()).type("ACCOUNT"))).handshake().id();
            invited.client(OrganizationsClient.builder()).acceptHandshake(request -> request.handshakeId(handshake));
        }
        organizations.enableAWSServiceAccess(request -> request.servicePrincipal(PRINCIPAL));
        before = AccountRegionViews.of(member);
        assertEquals(36, before.size());
        assertEquals("DISABLED", before.get(TARGET));
    }

    @Test
    void anExactManagementOrganizationMemberArnAuthorizesTheTargetsWholeRegionView() {
        AccountClient caller = user(management, memberArn());
        assertEquals(36, caller.listRegions(request -> request.accountId(target.id())).regions().size());
        assertEquals("DISABLED", status(caller, target.id()));
        enable(caller, target.id());
        assertEquals("ENABLED", settled(member, clock));
        for (TestAccount sibling : List.of(management, delegate)) {
            assertEquals(before, AccountRegionViews.of(sibling.client(AccountClient.builder())));
        }
        assertDenied(() -> status(caller, delegate.id()));
        assertDenied(() -> disable(caller, delegate.id()));
        disable(caller, target.id());
        assertEquals("DISABLED", settled(member, clock));
    }

    @Test
    void aGrantWithAnotherOrganizationManagementAccountOrPartitionCannotAdmitTheTarget() {
        for (String arn : List.of(
                memberArn().replace(organization, "o-abcdefghij"),
                memberArn().replace(management.id(), "999988887777"),
                memberArn().replace("arn:aws:", "arn:aws-cn:"))) {
            AccountClient caller = user(management, arn);
            assertDenied(() -> caller.listRegions(request -> request.accountId(target.id())));
            assertDenied(() -> status(caller, target.id()));
            assertDenied(() -> enable(caller, target.id()));
            assertDenied(() -> disable(caller, target.id()));
        }
        assertEquals(before, AccountRegionViews.of(member));
    }

    @Test
    void trustedAccessAndDelegatedAdministratorChecksStillApplyAfterTheIamResourceGrant() {
        AccountClient caller = user(delegate, memberArn());
        AccountClient manager = user(management, memberArn());
        assertDenied(() -> status(caller, target.id()));
        assertDenied(() -> enable(caller, target.id()));
        registerDelegate();
        assertEquals("DISABLED", status(caller, target.id()));
        enable(caller, target.id());
        assertEquals("ENABLED", settled(member, clock));

        deregisterDelegate();
        organizations.disableAWSServiceAccess(request -> request.servicePrincipal(PRINCIPAL));
        assertDenied(() -> disable(caller, target.id()));
        assertDenied(() -> disable(manager, target.id()));
        assertEquals("ENABLED", settled(member, clock));

        organizations.enableAWSServiceAccess(request -> request.servicePrincipal(PRINCIPAL));
        registerDelegate();
        assertEquals("ENABLED", status(caller, target.id()));
        deregisterDelegate();
        assertDenied(() -> disable(caller, target.id()));
    }

    @Test
    void managementSelfAccountIdAndTargetsOutsideTheOrganizationRemainRejected() {
        AccountClient caller = user(management, "*");
        assertAwsError("ValidationException", 400,
                () -> caller.listRegions(request -> request.accountId(management.id())));
        assertDenied(() -> status(caller, "999988887777"));
        assertDenied(() -> enable(caller, "999988887777"));
        assertEquals(before, AccountRegionViews.of(member));
    }

    private String memberArn() {
        return "arn:aws:account::" + management.id() + ":account/" + organization + "/" + target.id();
    }

    /** A user of {@code account} who may do everything of Account Management on {@code resource}. */
    private static AccountClient user(TestAccount account, String resource) {
        return account.userClient(AccountClient.builder(), IamTestPolicies.allow("\"account:*\"", resource));
    }

    private static String status(AccountClient caller, String account) {
        return caller.getRegionOptStatus(request -> request.accountId(account).regionName(TARGET))
                .regionOptStatusAsString();
    }

    private static void enable(AccountClient caller, String account) {
        caller.enableRegion(request -> request.accountId(account).regionName(TARGET));
    }

    private static void disable(AccountClient caller, String account) {
        caller.disableRegion(request -> request.accountId(account).regionName(TARGET));
    }

    private void registerDelegate() {
        organizations.registerDelegatedAdministrator(
                request -> request.accountId(delegate.id()).servicePrincipal(PRINCIPAL));
    }

    private void deregisterDelegate() {
        organizations.deregisterDelegatedAdministrator(
                request -> request.accountId(delegate.id()).servicePrincipal(PRINCIPAL));
    }

    private static void assertDenied(Runnable call) {
        assertAwsError("AccessDeniedException", 403, call::run);
    }
}
