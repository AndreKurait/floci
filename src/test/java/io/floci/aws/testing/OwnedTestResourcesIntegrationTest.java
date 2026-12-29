package io.floci.aws.testing;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * The roles, users and functions the enforcement tests make: what a test made goes with it, and what was there before
 * stays where the test's own call is refused.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OwnedTestResourcesIntegrationTest {

    private static final String OWNER = "000000000000";
    private static final String ALLOW = IamTestPolicies.allow("\"lambda:InvokeFunction\"", "*");

    @InjectSpy
    IamService iamService;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final PartitionCleanup second = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"Role,/service-role/", "Role,/team/", "Role,/fixture/", "User,/", "Function,/"})
    void aRefusedCreationKeepsWhatIsThere(String kind, String path) {
        String name = "existing-" + UUID.randomUUID();
        create(kind, path, name, cleanup);
        AssertionError refused = assertThrows(AssertionError.class, () -> create(kind, path, name, second));
        assertTrue(refused.getMessage().contains("409"), refused.getMessage());
        second.afterEach(mock(ExtensionContext.class));
        assertEquals(200, status(kind, name));
    }

    @ParameterizedTest
    @CsvSource({"Role,/service-role/", "Role,/team/", "Role,/fixture/", "User,/", "Function,/"})
    void whatACreationMadeGoesWithItsTest(String kind, String path) {
        String name = "owned-" + UUID.randomUUID();
        create(kind, path, name, second);
        assertEquals(200, status(kind, name));
        second.afterEach(mock(ExtensionContext.class));
        assertEquals(404, status(kind, name));
    }

    @ParameterizedTest
    @CsvSource({"Role,/service-role/", "Role,/fixture/", "User,/"})
    void aRefusedPolicyKeepsTheOneThere(String kind, String path) {
        String name = "existing-policy-" + UUID.randomUUID();
        create(kind, path, name, cleanup);
        put(kind, name, ALLOW).statusCode(200);
        String before = document(kind, name);
        AwsException unavailable = new AwsException("ServiceFailure", "simulated policy write failure", 500);
        doThrow(unavailable).when(iamService).putRolePolicy(name, "p", "failed-write");
        doThrow(unavailable).when(iamService).putUserPolicy(name, "p", "failed-write");
        try {
            put(kind, name, "failed-write").statusCode(500);
        } finally {
            doCallRealMethod().when(iamService).putRolePolicy(name, "p", "failed-write");
            doCallRealMethod().when(iamService).putUserPolicy(name, "p", "failed-write");
        }
        assertEquals(before, document(kind, name));
    }

    @ParameterizedTest
    @CsvSource({"Role,/service-role/", "Role,/fixture/", "User,/"})
    void anInlinePolicyGoesWithItsOwner(String kind, String path) {
        String name = "owned-policy-" + UUID.randomUUID();
        create(kind, path, name, second);
        put(kind, name, ALLOW).statusCode(200);
        policy(kind, name).statusCode(200);
        second.afterEach(mock(ExtensionContext.class));
        policy(kind, name).statusCode(404);
        assertEquals(404, status(kind, name));
    }

    private void create(String kind, String path, String name, PartitionCleanup owner) {
        switch (kind) {
            case "Role" -> EnforcementFixtures.createRole(owner, baseUri.getPort(), OWNER, path, name, ALLOW);
            case "User" -> EnforcementFixtures.createUser(owner, baseUri.getPort(), iamAuth(), name);
            default -> PublishedFunction.create(owner, baseUri.getPort(), name, OWNER, "us-east-1");
        }
    }

    private int status(String kind, String name) {
        return "Function".equals(kind)
                ? new PublishedFunction(baseUri.getPort(), name, OWNER, "us-east-1").status()
                : iam("Get" + kind, kind + "Name", name).extract().statusCode();
    }

    private ValidatableResponse put(String kind, String name, String document) {
        return iam("Put" + kind + "Policy", kind + "Name", name, "PolicyName", "p", "PolicyDocument", document);
    }

    private String document(String kind, String name) {
        return policy(kind, name).statusCode(200).extract().xmlPath()
                .getString("Get" + kind + "PolicyResponse.Get" + kind + "PolicyResult.PolicyDocument");
    }

    private ValidatableResponse policy(String kind, String name) {
        return iam("Get" + kind + "Policy", kind + "Name", name, "PolicyName", "p");
    }

    private ValidatableResponse iam(String action, String... parameters) {
        return EnforcementFixtures.query(baseUri.getPort(), iamAuth(), action, parameters);
    }

    private static String iamAuth() {
        return EnforcementFixtures.auth(OWNER, "iam");
    }
}
