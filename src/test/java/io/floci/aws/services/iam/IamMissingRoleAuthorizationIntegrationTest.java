package io.floci.aws.services.iam;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.iam.IamClient;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class IamMissingRoleAuthorizationIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final IamClient admin = account.client(IamClient.builder());

    @Test
    void scopedLookupDistinguishesAnAbsentRoleFromDeniedNames() {
        String name = "bootstrap-role";
        IamClient caller = account.userClient(IamClient.builder(),
                allow("\"iam:GetRole\"", "arn:aws:iam::" + account.id() + ":role/*" + name));
        assertFailure(caller, name, 404, "NoSuchEntity");
        assertFailure(caller, name + "-unrelated", 403, "AccessDenied");
        admin.createRole(request -> request.roleName(name).path("/bootstrap/")
                .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY));
        assertEquals("arn:aws:iam::" + account.id() + ":role/bootstrap/" + name,
                caller.getRole(request -> request.roleName(name)).role().arn());
        admin.deleteRole(request -> request.roleName(name));
        assertFailure(caller, name, 404, "NoSuchEntity");
    }

    @Test
    void explicitDenyStillAppliesWhenTheRoleDoesNotExist() {
        String name = "denied-role";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"iam:GetRole","Resource":"*"},
                {"Effect":"Deny","Action":"iam:GetRole","Resource":"arn:aws:iam::%s:role/%s"}]}
                """.formatted(account.id(), name);
        IamClient caller = account.userClient(IamClient.builder(), policy);
        assertFailure(caller, name, 403, "AccessDenied");
        assertFailure(caller, "other-" + name, 404, "NoSuchEntity");
    }

    @Test
    void anExistingRoleRetainsItsStoredPathForAuthorization() {
        String name = "path-role";
        IamClient caller = account.userClient(IamClient.builder(),
                allow("\"iam:GetRole\"", "arn:aws:iam::" + account.id() + ":role/" + name));
        assertFailure(caller, name, 404, "NoSuchEntity");
        admin.createRole(request -> request.roleName(name).path("/restricted/")
                .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY));
        assertFailure(caller, name, 403, "AccessDenied");
    }

    private static void assertFailure(IamClient client, String role, int status, String code) {
        assertAwsError(code, status, () -> client.getRole(request -> request.roleName(role)));
    }
}
