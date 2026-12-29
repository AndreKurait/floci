package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.iam.model.Role;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The console sign-in session limit of a role over the wire: CreateRole takes
 * {@code MaxSigninSessionDuration}, GetRole and ListRoles answer it, UpdateRole changes it, and
 * {@code ResetMaxSigninSessionDuration} takes it off. A role never given one answers none. A user's login profile
 * has one of its own, by the same members.
 */
@QuarkusTest
class IamRoleSigninSessionDurationIntegrationTest {

    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private final String name = "signin-" + UUID.randomUUID();
    private IamClient iam;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void client() {
        iam = AwsTestClients.create(IamClient.builder(), "test", Region.EU_WEST_1, endpoint);
    }

    @AfterEach
    void removeTheRole() {
        try {
            iam.deleteRole(request -> request.roleName(name));
        } catch (IamException ignored) {
            // The test that refused the create left no role to delete.
        } finally {
            iam.close();
        }
    }

    @Test
    void theLimitGivenToCreateRoleIsAnsweredByGetRoleAndListRoles() {
        Role created = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(TRUST)
                .maxSigninSessionDuration(7200)).role();

        assertEquals(7200, created.maxSigninSessionDuration());
        assertEquals(7200, role().maxSigninSessionDuration());
        assertTrue(iam.listRolesPaginator().roles().stream()
                .anyMatch(listed -> name.equals(listed.roleName()) && Integer.valueOf(7200)
                        .equals(listed.maxSigninSessionDuration())));
    }

    @Test
    void aRoleCreatedWithoutOneAnswersNone() {
        iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(TRUST));

        assertNull(role().maxSigninSessionDuration());
        assertEquals(3600, role().maxSessionDuration());
    }

    @Test
    void updateRoleChangesTheLimitAndTheResetFlagTakesItOff() {
        iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(TRUST)
                .maxSigninSessionDuration(7200));

        iam.updateRole(request -> request.roleName(name).description("only the description"));
        assertEquals(7200, role().maxSigninSessionDuration());

        iam.updateRole(request -> request.roleName(name).maxSigninSessionDuration(14400));
        assertEquals(14400, role().maxSigninSessionDuration());
        assertEquals(3600, role().maxSessionDuration());

        iam.updateRole(request -> request.roleName(name).resetMaxSigninSessionDuration(true));
        assertNull(role().maxSigninSessionDuration());
    }

    @Test
    void aLimitOutsideTheModeledRangeIsRefusedAndNoRoleIsMade() {
        IamException refused = assertThrows(IamException.class, () -> iam.createRole(request -> request
                .roleName(name).assumeRolePolicyDocument(TRUST).maxSigninSessionDuration(3599)));

        assertEquals(400, refused.statusCode());
        assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
        assertThrows(IamException.class, this::role);
    }

    @Test
    void aLoginProfileKeepsItsLimitThroughAPasswordChangeUntilItIsReset() {
        iam.createUser(request -> request.userName(name));
        try {
            assertEquals(7200, iam.createLoginProfile(request -> request.userName(name).password("Sup3r$ecret!")
                    .maxSigninSessionDuration(7200)).loginProfile().maxSigninSessionDuration());

            iam.updateLoginProfile(request -> request.userName(name).password("An0ther$ecret!"));
            assertEquals(7200, loginProfileLimit());
            iam.updateLoginProfile(request -> request.userName(name).maxSigninSessionDuration(14400));
            assertEquals(14400, loginProfileLimit());
            iam.updateLoginProfile(request -> request.userName(name).resetMaxSigninSessionDuration(true));
            assertNull(loginProfileLimit());
        } finally {
            iam.deleteLoginProfile(request -> request.userName(name));
            iam.deleteUser(request -> request.userName(name));
        }
    }

    private Integer loginProfileLimit() {
        return iam.getLoginProfile(request -> request.userName(name)).loginProfile().maxSigninSessionDuration();
    }

    private Role role() {
        return iam.getRole(request -> request.roleName(name)).role();
    }
}
