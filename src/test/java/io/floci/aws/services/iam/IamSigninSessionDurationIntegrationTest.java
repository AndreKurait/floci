package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.LoginProfile;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code MaxSigninSessionDuration} of a role and of a login profile, as AWS's evaluation suite records it:
 * {@code check_update_role_signin_duration_with_reset_in_one_request_rejected},
 * {@code check_list_roles_item_agrees_with_get_role} and {@code check_get_login_profile_returns_create_settings}.
 */
@QuarkusTest
class IamSigninSessionDurationIntegrationTest {

    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    private static final String BOTH =
            "MaxSigninSessionDuration and ResetMaxSigninSessionDuration cannot both be specified.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "signin-" + UUID.randomUUID();
    private IamClient iam;

    @BeforeEach
    void openClient() {
        iam = AwsTestClients.create(IamClient.builder(), "000000000000", Region.US_EAST_1);
        cleanup.register(iam::close);
    }

    @Test
    void aRoleKeepsItsLimitUntilAnUpdateChangesOrResetsIt() {
        assertEquals(7200, roleWithLimit(7200).maxSigninSessionDuration());
        assertRead(7200);

        assertAwsError("InvalidInput", 400, BOTH, () -> iam.updateRole(r -> r.roleName(name).description("both")
                .maxSigninSessionDuration(28800).resetMaxSigninSessionDuration(true)));
        assertRead(7200);
        assertNull(iam.getRole(r -> r.roleName(name)).role().description());

        iam.updateRole(r -> r.roleName(name).description("limit left out").resetMaxSigninSessionDuration(false));
        assertRead(7200);
        iam.updateRole(r -> r.roleName(name).resetMaxSigninSessionDuration(true));
        assertRead(3600);
        iam.updateRole(r -> r.roleName(name).maxSigninSessionDuration(28800));
        assertRead(28800);
    }

    @Test
    void aRoleWithoutALimitReadsAsOneHour() {
        assertNull(roleWithLimit(null).maxSigninSessionDuration());

        assertRead(3600);
    }

    @Test
    void aLoginProfileKeepsItsLimitUntilAnUpdateChangesOrResetsIt() {
        iam.createUser(r -> r.userName(name));
        cleanup.register(() -> iam.deleteUser(r -> r.userName(name)));
        cleanup.register(() -> iam.deleteLoginProfile(r -> r.userName(name)));
        assertEquals(604800, iam.createLoginProfile(r -> r.userName(name).password("Sup3r-Secret!")
                .passwordResetRequired(true).maxSigninSessionDuration(604800))
                .loginProfile().maxSigninSessionDuration());
        assertEquals(604800, loginProfile().maxSigninSessionDuration());

        assertAwsError("InvalidInput", 400, BOTH, () -> iam.updateLoginProfile(r -> r.userName(name)
                .passwordResetRequired(false).maxSigninSessionDuration(28800).resetMaxSigninSessionDuration(true)));
        assertEquals(604800, loginProfile().maxSigninSessionDuration());

        iam.updateLoginProfile(r -> r.userName(name).password("An0ther-Secret!"));
        assertEquals(604800, loginProfile().maxSigninSessionDuration());
        iam.updateLoginProfile(r -> r.userName(name).maxSigninSessionDuration(28800));
        assertEquals(28800, loginProfile().maxSigninSessionDuration());
        assertTrue(loginProfile().passwordResetRequired());
        iam.updateLoginProfile(r -> r.userName(name).resetMaxSigninSessionDuration(true));
        assertNull(loginProfile().maxSigninSessionDuration());
    }

    private Role roleWithLimit(Integer maxSigninSessionDuration) {
        Role role = iam.createRole(r -> r.roleName(name).path("/" + name + "/").assumeRolePolicyDocument(TRUST)
                .maxSessionDuration(7200).maxSigninSessionDuration(maxSigninSessionDuration)).role();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(name)));
        return role;
    }

    /** What GetRole and ListRoles answer for the role. */
    private void assertRead(int maxSigninSessionDuration) {
        Role role = iam.getRole(r -> r.roleName(name)).role();
        assertEquals(maxSigninSessionDuration, role.maxSigninSessionDuration());
        assertEquals(7200, role.maxSessionDuration());
        assertEquals(List.of(maxSigninSessionDuration), iam.listRoles(r -> r.pathPrefix("/" + name + "/")).roles()
                .stream().map(Role::maxSigninSessionDuration).toList());
    }

    private LoginProfile loginProfile() {
        return iam.getLoginProfile(r -> r.userName(name)).loginProfile();
    }
}
