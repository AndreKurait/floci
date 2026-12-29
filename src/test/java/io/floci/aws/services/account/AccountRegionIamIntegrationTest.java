package io.floci.aws.services.account;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.AccountRegionTransition;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.account.AccountRegionViews.TARGET;
import static io.floci.aws.services.account.AccountRegionViews.settled;
import static io.floci.aws.services.account.AccountRegionViews.status;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.allowIf;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.deny;
import static io.floci.aws.testing.IamTestPolicies.equal;
import static io.floci.aws.testing.IamTestPolicies.on;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The Region operations of Account Management, called with signatures that are checked and with IAM enforcement. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AccountRegionIamIntegrationTest {

    private static final String BODY = "{\"RegionName\":\"" + TARGET + "\"}";
    private static final String EVERYTHING = "\"account:*\"";
    /** Names another operation than the request's path does. */
    private static final Map<String, String> SPOOFED = Map.of("Action", "ListRegions", "Operation", "ListRegions");
    private static final TypeReference<Map<String, AccountRegionTransition>> TRANSITIONS = new TypeReference<>() {};

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @Inject
    StorageFactory factory;
    @Inject
    MutableClock clock;

    private final AccountClient admin = account.client(AccountClient.builder());
    private final String arn = "arn:aws:account::" + account.id() + ":account";

    @Test
    void allFourActionsRequireGrantsAndExplicitDenialsPreserveTheWholeStore() {
        assertNothingAllowed(EMPTY_POLICY_DOCUMENT);
        assertNothingAllowed(both(allow(EVERYTHING, "*"), deny(allow(EVERYTHING, arn))));
    }

    @Test
    void theExactOwnAccountArnAllowsAllFourTypedSdkOperations() {
        AccountClient caller = account.userClient(AccountClient.builder(), allow(EVERYTHING, arn));
        assertEquals(36, AccountRegionViews.of(caller).size());
        assertEquals("DISABLED", status(caller, TARGET));
        caller.enableRegion(request -> request.regionName(TARGET));
        assertEquals("ENABLED", settled(admin, clock));
        assertEquals("ENABLED", status(caller, TARGET));
        caller.disableRegion(request -> request.regionName(TARGET));
        assertEquals("DISABLED", settled(admin, clock));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:account::999988887777:account", "arn:aws-cn:account::%s:account"})
    void anArnForAnotherOwnerOrPartitionCannotAuthorizeAnyRegionOperation(String wrongArn) {
        assertNothingAllowed(allow(EVERYTHING, wrongArn.formatted(account.id())));
    }

    @Test
    void targetRegionConditionsReadTheActualUncachedBodyBeforeEachNamedAction() {
        AccessKey user = account.user(forRegion(EVERYTHING, TARGET));
        AccountClient caller = account.client(AccountClient.builder(), user);
        assertRegionDenied(caller, "ap-east-2");
        assertEquals("DISABLED", status(caller, TARGET));
        caller.enableRegion(request -> request.regionName(TARGET));
        assertEquals("ENABLED", settled(admin, clock));

        account.setPolicy(user, forRegion(EVERYTHING, "ap-east-2"));
        assertRegionDenied(caller, TARGET);
        account.setPolicy(user, forRegion(EVERYTHING, TARGET));
        caller.disableRegion(request -> request.regionName(TARGET));
        assertEquals("DISABLED", settled(admin, clock));
    }

    @Test
    void blankAuthorizationPresignedRequestsStillCheckExactResourceAndTargetRegion() throws Exception {
        String enable = "\"account:EnableRegion\"";
        AccessKey user = account.user(forRegion(enable, "ap-east-2"));
        Map<String, AccountRegionTransition> before = stored();
        presigned(signer(user), "/enableRegion", BODY, Map.of()).statusCode(403);
        account.setPolicy(user, forRegion(enable, TARGET).replace(arn, "arn:aws:account::999988887777:account"));
        presigned(signer(user), "/enableRegion", BODY, Map.of()).statusCode(403);
        assertEquals(before, stored());

        account.setPolicy(user, forRegion(enable, TARGET));
        presigned(signer(user), "/enableRegion", BODY, Map.of()).statusCode(200).body(emptyString());
        assertEquals("ENABLED", settled(admin, clock));
    }

    @Test
    void listDoesNotAcquireATargetRegionConditionFromAnInjectedBodyMember() throws Exception {
        String list = "\"account:ListRegions\"";
        AccessKey user = account.user(on(arn, allowIf("{\"Null\":{\"account:TargetRegion\":\"true\"}}", list)));
        signed(signer(user), "/listRegions", BODY, Map.of()).statusCode(200).body("Regions", hasSize(36));
        account.setPolicy(user, forRegion(list, TARGET));
        signed(signer(user), "/listRegions", BODY, Map.of()).statusCode(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "encoded", "trailing", "matrix"})
    void matchedHandlersKeepTheirActionsDespiteEncodedPathsAndOperationSpoofing(String variant) throws Exception {
        AwsRequestSigner full = signer(account.user(allow(EVERYTHING, "*")));
        AwsRequestSigner lister = signer(account.user(both(allow("\"account:ListRegions\"", arn), deny(allow("""
                ["account:GetRegionOptStatus","account:EnableRegion","account:DisableRegion"]""", arn)))));
        Map<String, AccountRegionTransition> before = stored();
        for (String operation : List.of("getRegionOptStatus", "enableRegion", "disableRegion")) {
            String path = path(operation, variant);
            String body = "{\"RegionName\":\"us-east-1\",\"Action\":\"ListRegions\"}";
            spoofed(full, path, body, false).statusCode(operation.equals("getRegionOptStatus") ? 200 : 400);
            spoofed(lister, path, body, false).statusCode(403);
        }
        assertEquals(before, stored());
    }

    @Test
    void malformedBodiesAndAValidlySignedWrongServiceCannotMutateRegionState() throws Exception {
        AccessKey user = account.user(allow("\"account:EnableRegion\"", arn));
        Map<String, AccountRegionTransition> before = stored();
        for (String body : List.of(BODY + " {}", "[]", "{\"RegionName\":3}")) {
            signed(signer(user), "/enableRegion", body, Map.of()).statusCode(400)
                    .body(containsString("SerializationException"));
        }
        signed(signer(user).withSecret("not-the-issued-secret"), "/enableRegion", BODY, Map.of()).statusCode(403);
        signed(signer(user, "s3"), "/enableRegion", BODY, Map.of()).statusCode(403);
        assertEquals(before, stored());
    }

    @Test
    void actualSignedEastAndWestRequestsShareOneAccountRegionState() throws Exception {
        AwsRequestSigner east = signer(account.user(forRegion(EVERYTHING, TARGET)));
        AwsRequestSigner west = east.inRegion("us-west-2");
        signed(west, "/getRegionOptStatus", BODY, Map.of()).statusCode(200)
                .body("RegionOptStatus", equalTo("DISABLED"));
        signed(east.inRegion("us-east-1"), "/enableRegion", BODY, Map.of()).statusCode(200);
        assertEquals("ENABLED", settled(admin, clock));
        signed(west, "/getRegionOptStatus", BODY, Map.of()).statusCode(200).body("RegionName", equalTo(TARGET))
                .body("RegionOptStatus", equalTo("ENABLED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "encoded", "trailing", "matrix"})
    void everyMatchedRegionMethodRequiresAccountScopeForHeaderAndQueryCredentials(String variant) throws Exception {
        AccessKey user = account.user(allow(EVERYTHING, arn));
        Map<String, String> regions = new HashMap<>(AccountRegionViews.of(admin));
        for (boolean presigned : List.of(false, true)) {
            for (String operation : List.of("listRegions", "getRegionOptStatus", "enableRegion", "disableRegion")) {
                String path = path(operation, variant);
                String body = operation.equals("listRegions") ? "{}" : BODY;
                Map<String, AccountRegionTransition> before = stored();
                spoofed(signer(user, "s3"), path, body, presigned).statusCode(403)
                        .body("__type", equalTo("InvalidSignatureException"))
                        .body(containsString("Credential should be scoped to correct service: 'account'"));
                assertEquals(before, stored());

                ValidatableResponse accepted = spoofed(signer(user), path, body, presigned).statusCode(200);
                if (operation.equals("enableRegion") || operation.equals("disableRegion")) {
                    accepted.body(emptyString());
                    regions.put(TARGET, operation.equals("enableRegion") ? "ENABLED" : "DISABLED");
                    assertEquals(regions.get(TARGET), settled(admin, clock));
                    assertEquals(regions, AccountRegionViews.of(admin));
                } else if (operation.equals("getRegionOptStatus")) {
                    accepted.body("RegionName", equalTo(TARGET)).body("RegionOptStatus", equalTo("DISABLED"));
                    assertEquals(before, stored());
                } else {
                    accepted.body("Regions", hasSize(36)).body("NextToken", nullValue());
                    assertEquals(before, stored());
                }
            }
        }
    }

    /** {@code actions} on the account, where the request is for {@code region}. */
    private String forRegion(String actions, String region) {
        return on(arn, allowIf(equal("account:TargetRegion", region), actions));
    }

    private void assertNothingAllowed(String policy) {
        AccountClient caller = account.userClient(AccountClient.builder(), policy);
        assertDenied(() -> AccountRegionViews.of(caller));
        assertRegionDenied(caller, TARGET);
    }

    private void assertRegionDenied(AccountClient caller, String region) {
        Map<String, AccountRegionTransition> before = stored();
        assertDenied(() -> status(caller, region));
        assertDenied(() -> caller.enableRegion(request -> request.regionName(region)));
        assertDenied(() -> caller.disableRegion(request -> request.regionName(region)));
        assertEquals(before, stored());
    }

    private static void assertDenied(Runnable call) {
        assertAwsError("AccessDeniedException", 403, call::run);
    }

    /** What is stored of the Regions of every account. */
    private Map<String, AccountRegionTransition> stored() {
        return Map.copyOf(factory.create("account", "account-region-transitions.json", TRANSITIONS)
                .scanAllAccountsWithRawKeys());
    }

    private static AwsRequestSigner signer(AccessKey user) {
        return signer(user, "account");
    }

    private static AwsRequestSigner signer(AccessKey user, String service) {
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), service);
    }

    /** The path of {@code operation} in one of the forms the same route takes. */
    private static String path(String operation, String variant) {
        return switch (variant) {
            case "encoded" -> "/%" + Integer.toHexString(operation.charAt(0)) + operation.substring(1);
            case "trailing" -> "/" + operation + "/";
            case "matrix" -> "/" + operation + ";ignored=1";
            default -> "/" + operation;
        };
    }

    private static ValidatableResponse spoofed(AwsRequestSigner signer, String path, String body, boolean presigned)
            throws Exception {
        return presigned ? presigned(signer, path, body, SPOOFED)
                : signed(signer, path + "?Action=ListRegions&Operation=ListRegions", body,
                        Map.of("x-amz-target", "Account.ListRegions"));
    }

    private static ValidatableResponse signed(AwsRequestSigner signer, String path, String body,
                                              Map<String, String> headers) throws Exception {
        return SignedRestRequests.send(AwsTestClients.endpoint(), signer, "POST", path, body, "application/json",
                headers).then();
    }

    /** Signed in the query alone, with an Authorization header that is empty. */
    private static ValidatableResponse presigned(AwsRequestSigner signer, String path, String body,
                                                 Map<String, String> query) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return given().urlEncodingEnabled(false).header("Authorization", "").contentType("application/json")
                .body(bytes).post(signer.presignedUri("POST", AwsTestClients.endpoint().resolve(path), query, bytes))
                .then();
    }
}
