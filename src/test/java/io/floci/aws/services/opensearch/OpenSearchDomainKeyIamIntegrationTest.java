package io.floci.aws.services.opensearch;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * "If you want to use a key other than the AWS owned key, you must also have permissions to create grants for the key"
 * (https://docs.aws.amazon.com/opensearch-service/latest/developerguide/encryption-at-rest.html#permissions-ear). With
 * IAM enforcement on, whoever has a domain encrypted with a customer managed key needs them, by either name of the API
 * or by a stack, and a request refused for them changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OpenSearchDomainKeyIamIntegrationTest {

    private static final String GRANT = "kms:CreateGrant";

    /** The requests that have a domain encrypted with a key. */
    enum Request {
        CREATE("/2021-01-01/opensearch/domain"),
        UPDATE("/2021-01-01/opensearch/domain/%s/config"),
        CREATE_ELASTICSEARCH("/2015-01-01/es/domain"),
        UPDATE_ELASTICSEARCH("/2015-01-01/es/domain/%s/config");

        private final String path;

        Request(String path) {
            this.path = path;
        }

        private boolean creates() {
            return !path.endsWith("/config");
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(760000000000L, 769999999999L));
    private final String user = uniqueName("search-");
    private final String domain = uniqueName("keyed-");
    private String caller;
    private String key;

    @BeforeEach
    void open() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        cleanup.register(() -> search(account).delete("/2021-01-01/opensearch/domain/" + domain));
        key = key(Region.US_EAST_1);
    }

    // Catches: a domain encrypted for a caller who may not create a grant for the key, or a grant asked for that is
    // through another service or not for an AWS resource.
    @ParameterizedTest
    @EnumSource
    void aDomainUnderAKeyNeedsTheRightToCreateAGrantForIt(Request request) {
        prepare(request);
        allow(statement("Allow", List.of("kms:Encrypt", "kms:Decrypt", "kms:DescribeKey", "kms:GenerateDataKey"), key));
        assertRefused(request);
        allow(onlyWith("kms:ViaService", "es.us-west-2.amazonaws.com"));
        assertRefused(request);
        allow(onlyWith("kms:GrantIsForAWSResource", "false"));
        assertRefused(request);

        allow(onlyWith("kms:ViaService", "es.us-east-1.amazonaws.com"),
                onlyWith("kms:GrantIsForAWSResource", "true"));
        send(request, key).statusCode(200);
        encryption().body("DomainStatus.EncryptionAtRestOptions.KmsKeyId", equalTo(key));
    }

    // Catches: a condition on what the guide doesn't say of the grant taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses() {
        allow(onlyWith("kms:GranteePrincipal", "*"));
        assertRefused(Request.CREATE);
        allow(onlyWith("kms:GrantOperations", "*"));
        assertRefused(Request.CREATE);
    }

    // Catches: a domain under a key that isn't there, is one of another Region or is disabled, for a caller allowed
    // everything.
    @ParameterizedTest
    @EnumSource(value = Request.class, names = {"CREATE", "UPDATE"})
    void aKeyThatCannotEncryptADomainIsRefused(Request request) {
        prepare(request);
        allow(statement("Allow", "kms:*", "*"));
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        for (String unusable : List.of("alias/none", key(Region.US_WEST_2), key)) {
            send(request, unusable).statusCode(400).body("__type", equalTo("ValidationException"));
            assertNothingChanged(request);
        }
    }

    // Catches: the permission asked for where nothing is encrypted with a customer managed key.
    @Test
    void aDomainUnderTheKeyAwsOwnsAndAnUpdateOfSomethingElseNeedNoPermission() {
        allow();
        send(caller, Request.CREATE, "\"EncryptionAtRestOptions\": {\"Enabled\": true}").statusCode(200);
        send(account, Request.UPDATE, atRest(key)).statusCode(200);
        send(caller, Request.UPDATE, "\"UseCase\": \"SEARCH\"").statusCode(200);
        send(caller, Request.UPDATE, atRest(key)).statusCode(200);
        encryption().body("DomainStatus.EncryptionAtRestOptions.KmsKeyId", equalTo(key));
    }

    // Catches: a stack that has a domain encrypted with a key its caller may not use, or an update of one that does.
    @Test
    void aStacksDomainNeedsItOfTheStacksCaller() {
        String stacks = auth(account, "cloudformation");
        cleanup.register(() -> stack(account, "DeleteStack", null));
        allow();
        stack(caller, "CreateStack", atRest(key));
        assertThat(CfnStackWaits.awaitTerminal(domain, stacks).status(), equalTo("ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(domain, stacks), containsString(refusal(key)));
        assertNothingChanged(Request.CREATE);
        stack(account, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(domain, stacks);

        allow(statement("Allow", GRANT, key));
        stack(caller, "CreateStack", atRest(key));
        assertThat(CfnStackWaits.awaitTerminal(domain, stacks).status(), equalTo("CREATE_COMPLETE"));

        String other = key(Region.US_EAST_1);
        stack(caller, "UpdateStack", atRest(other));
        assertThat(CfnStackWaits.awaitTerminal(domain, stacks).status(), equalTo("UPDATE_ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(domain, stacks), containsString(refusal(other)));
        encryption().body("DomainStatus.EncryptionAtRestOptions.KmsKeyId", equalTo(key));

        allow();
        stack(caller, "UpdateStack", atRest(key) + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"search\"}]");
        assertThat(CfnStackWaits.awaitTerminal(domain, stacks).status(), equalTo("UPDATE_COMPLETE"));
        stack(account, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(domain, stacks);
    }

    /** Makes the domain {@code request} updates, encrypted with the key AWS owns. */
    private void prepare(Request request) {
        if (!request.creates()) {
            send(account, Request.CREATE, "\"EncryptionAtRestOptions\": {\"Enabled\": true}").statusCode(200);
        }
    }

    private void assertRefused(Request request) {
        send(request, key).statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString(refusal(key)));
        assertNothingChanged(request);
    }

    private String refusal(String named) {
        return "user/" + user + " is not authorized to perform: " + GRANT + " on resource: " + named;
    }

    private void assertNothingChanged(Request request) {
        if (request.creates()) {
            search(account).get("/2021-01-01/opensearch/domain/" + domain).then().statusCode(409);
        } else {
            encryption().body("DomainStatus.EncryptionAtRestOptions.KmsKeyId", nullValue());
        }
    }

    private ValidatableResponse encryption() {
        return search(account).get("/2021-01-01/opensearch/domain/" + domain).then().statusCode(200);
    }

    private ValidatableResponse send(Request request, String named) {
        return send(caller, request, atRest(named));
    }

    private ValidatableResponse send(String accessKeyId, Request request, String members) {
        String body = request.creates() ? "\"DomainName\": \"" + domain + "\", " + members : members;
        return search(accessKeyId).body("{" + body + "}").post(request.path.formatted(domain)).then();
    }

    private static String atRest(String named) {
        return "\"EncryptionAtRestOptions\": {\"Enabled\": true, \"KmsKeyId\": \"" + named + "\"}";
    }

    private static RequestSpecification search(String accessKeyId) {
        return given().header("Authorization", auth(accessKeyId, "es")).contentType("application/json");
    }

    private void stack(String accessKeyId, String action, String members) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "cloudformation"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", action)
                .formParam("StackName", domain);
        if (members != null) {
            request.formParam("TemplateBody", "{\"Resources\": {\"Search\": {\"Type\":"
                    + " \"AWS::OpenSearchService::Domain\", \"Properties\": {\"DomainName\": \"" + domain + "\", "
                    + members + "}}}}");
        }
        request.post("/").then().statusCode(200);
    }

    private String key(Region region) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private static String onlyWith(String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"*","Condition":{"ForAnyValue:StringLike":{"%s":"%s"}}}"""
                .formatted(GRANT, conditionKey, value);
    }

    /** Gives the calling user OpenSearch's and CloudFormation's permissions and {@code statements} alone. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("es:*", "cloudformation:*"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
