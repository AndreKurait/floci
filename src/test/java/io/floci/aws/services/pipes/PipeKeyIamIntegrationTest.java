package io.floci.aws.services.pipes;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * The key policy that "provides the required permissions for a pipe" allows them to the pipe's execution role
 * (https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-pipes-cmkey.html). With IAM enforcement on, a
 * pipe is given a customer managed key only where its role, which has to trust Pipes, may use it, and a refused request
 * changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PipeKeyIamIntegrationTest {

    private static final String PIPES = "pipes.amazonaws.com";
    private static final List<String> NEEDED = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");
    private static final String CONTEXT = "kms:EncryptionContext:aws:pipe:arn";

    /** The requests that have a pipe use a key: the last gives a pipe that has the key another role. */
    enum Request {
        CREATE, UPDATE_KEY, UPDATE_ROLE
    }

    /** Has no permission on the key: the pipe's role is asked for them. */
    @RegisterExtension
    final KeyCaller user = new KeyCaller("pipes:*", "iam:PassRole");

    private final String pipe = uniqueName("keyed-");
    private String key;
    private String first;

    @BeforeEach
    void open() {
        key = user.key();
        first = role(PIPES, statement("Allow", NEEDED, "*"));
    }

    @AfterEach
    void close() {
        given().header("Authorization", user.rootAuth("pipes")).delete("/v1/pipes/" + pipe);
    }

    // Catches: a permission the guide requires that the role is not asked for, one asked for that it doesn't require,
    // one asked of the caller, or a pipe that a refused request makes or changes.
    @ParameterizedTest
    @EnumSource
    void aPipeUnderAKeyNeedsThePermissionsOfItsRole(Request request) {
        prepare(request);
        for (String missing : NEEDED) {
            assertRefused(request, role(PIPES, statement("Allow",
                    NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key)), missing);
        }
        assertGiven(request, role(PIPES, statement("Allow", NEEDED, key)));
    }

    // Catches: the encryption context the guide's key policy names not sent, or with something else than the pipe's
    // ARN in it.
    @ParameterizedTest
    @EnumSource
    void aPolicyMayNameThePipeOfTheEncryptionContext(Request request) {
        prepare(request);
        String describing = statement("Allow", "kms:DescribeKey", key);
        List<String> encrypting = NEEDED.subList(1, 3);
        assertRefused(request, role(PIPES, describing, onlyWith(encrypting, CONTEXT, arn(pipe + "-other"))),
                "kms:GenerateDataKey");
        // The guide's text names the context so. Its key policy, which Floci follows, says aws:pipe:arn.
        assertRefused(request, role(PIPES, describing, onlyWith(encrypting, "kms:EncryptionContextKeys",
                "aws:pipes:arn")), "kms:GenerateDataKey");

        assertGiven(request, role(PIPES, describing, onlyWith(encrypting, CONTEXT, arn(pipe)),
                onlyWith(encrypting, "kms:EncryptionContextKeys", "aws:pipe:arn")));
    }

    // Catches: a condition on what the guide doesn't say of the pipe's request taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheRequestRefuses() {
        assertRefused(Request.CREATE, role(PIPES, onlyWith(NEEDED, "kms:ViaService", "*")), NEEDED.getFirst());
    }

    // Catches: the request Pipes makes with the role's credentials taken for one a service makes for its caller.
    @Test
    void theRequestIsTheRolesOwn() {
        assertRefused(Request.CREATE, role(PIPES, onlyWith(NEEDED, "aws:CalledVia", "*")), NEEDED.getFirst());
        assertRefused(Request.CREATE, role(PIPES, onlyWith(NEEDED, "aws:ViaAWSService", "true")), NEEDED.getFirst());

        assertGiven(Request.CREATE, role(PIPES, onlyWith(NEEDED, "aws:ViaAWSService", "false")));
    }

    // Catches: a role that is gone or that Pipes can't assume used for the key.
    @ParameterizedTest
    @EnumSource
    void aRoleThatDoesNotTrustPipesUsesNoKey(Request request) {
        prepare(request);
        for (String role : List.of(role("events.amazonaws.com", statement("Allow", "*", "*")),
                "arn:aws:iam::" + user.account() + ":role/" + uniqueName("none-"))) {
            send(request, key, role).statusCode(400)
                    .header("X-Amzn-ErrorType", containsString("ValidationException"));
            assertNothingChanged(request);
        }
    }

    // Catches: a pipe under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource(value = Request.class, names = {"CREATE", "UPDATE_KEY"})
    void aKeyThatCannotEncryptAPipeIsRefused(Request request) {
        prepare(request);
        for (String unusable : user.unusableKeys(Region.US_EAST_1)) {
            send(request, unusable, first).statusCode(400)
                    .header("X-Amzn-ErrorType", containsString("ValidationException"));
        }
        assertNothingChanged(request);
    }

    // Catches: the role asked for a key where the pipe is given nothing new to use.
    @Test
    void anUpdateOfNeitherKeyNorRoleAndTheKeyOfAwsNeedNoPermission() {
        String role = role(PIPES, statement("Allow", NEEDED, key));
        assertGiven(Request.CREATE, role);
        EnforcementFixtures.query(RestAssured.port, user.rootAuth("iam"), "PutRolePolicy", "RoleName",
                role.substring(role.lastIndexOf('/') + 1), "PolicyName", "p", "PolicyDocument",
                policyOf(statement("Deny", "kms:*", "*"))).statusCode(200);

        put(Map.of("RoleArn", role, "Description", "changed")).statusCode(200);
        read().body("Description", equalTo("changed")).body("KmsKeyIdentifier", equalTo(key));
        put(Map.of("RoleArn", role, "KmsKeyIdentifier", "")).statusCode(200);
        read().body("KmsKeyIdentifier", nullValue());
    }

    /** Makes the pipe {@code request} updates, with the first role, and under the key where that stays. */
    private void prepare(Request request) {
        if (request != Request.CREATE) {
            send(Request.CREATE, request == Request.UPDATE_ROLE ? key : "", first).statusCode(200);
        }
    }

    private void assertRefused(Request request, String role, String action) {
        send(request, key, role).statusCode(400).header("X-Amzn-ErrorType", containsString("ValidationException"))
                .body("message", containsString("is not authorized to perform: " + action + " on resource: " + key));
        assertNothingChanged(request);
    }

    private void assertNothingChanged(Request request) {
        if (request == Request.CREATE) {
            given().header("Authorization", user.rootAuth("pipes")).get("/v1/pipes/" + pipe).then().statusCode(404);
            return;
        }
        read().body("RoleArn", equalTo(first))
                .body("KmsKeyIdentifier", request == Request.UPDATE_ROLE ? equalTo(key) : nullValue());
    }

    private void assertGiven(Request request, String role) {
        send(request, key, role).statusCode(200);
        read().body("RoleArn", equalTo(role)).body("KmsKeyIdentifier", equalTo(key));
    }

    private ValidatableResponse send(Request request, String kmsKey, String role) {
        Map<String, Object> body = new HashMap<>(Map.of("RoleArn", role));
        if (request != Request.UPDATE_ROLE) {
            body.put("KmsKeyIdentifier", kmsKey);
        }
        if (request != Request.CREATE) {
            return put(body);
        }
        body.putAll(Map.of("Source", "arn:aws:sqs:us-east-1:" + user.account() + ":source", "Target",
                "arn:aws:sqs:us-east-1:" + user.account() + ":target", "DesiredState", "STOPPED"));
        return given().contentType("application/json").header("Authorization", user.auth("pipes")).body(body)
                .post("/v1/pipes/" + pipe).then();
    }

    private ValidatableResponse put(Map<String, Object> body) {
        return given().contentType("application/json").header("Authorization", user.auth("pipes")).body(body)
                .put("/v1/pipes/" + pipe).then();
    }

    private ValidatableResponse read() {
        return given().header("Authorization", user.rootAuth("pipes")).get("/v1/pipes/" + pipe).then()
                .statusCode(200);
    }

    private String arn(String name) {
        return "arn:aws:pipes:us-east-1:" + user.account() + ":pipe/" + name;
    }

    private String role(String trusted, String... statements) {
        return user.role(trusted, statements).arn();
    }

}
