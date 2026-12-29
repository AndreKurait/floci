package io.floci.aws.services.bedrock;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KeyCaller;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.BedrockApiKeyTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * The Bedrock user guide (https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-kms.html) has
 * whoever creates and manages a guardrail with a customer managed key need kms:Decrypt, kms:DescribeKey,
 * kms:GenerateDataKey and kms:CreateGrant on it, and whoever invokes one kms:Decrypt. With IAM enforcement on each of
 * them is needed, directly, with an API key or by a stack, and a refused request changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class GuardrailKeyIamIntegrationTest {

    private static final String DECRYPT = "kms:Decrypt";
    private static final String GRANT = "kms:CreateGrant";
    private static final List<String> MANAGE = List.of(DECRYPT, "kms:DescribeKey", "kms:GenerateDataKey", GRANT);
    private static final String VIA = "kms:ViaService";
    private static final String NOT_PERMITTED = "You don't have sufficient permissions for this KMS key.";
    private static final String MODEL = "/model/anthropic.claude-3-haiku-20240307-v1:0/converse";

    /** A request that reads what a guardrail holds. */
    enum Use {
        GET, APPLY, CONVERSE;

        private ValidatableResponse send(RequestSpecification caller, String guardrail) {
            return switch (this) {
                case GET -> caller.get("/guardrails/" + guardrail).then();
                case APPLY -> caller.body("{\"source\":\"INPUT\",\"content\":[{\"text\":{\"text\":\"hi\"}}]}")
                        .post("/guardrail/" + guardrail + "/version/DRAFT/apply").then();
                case CONVERSE -> caller.body("""
                        {"messages":[{"role":"user","content":[{"text":"hi"}]}],
                         "guardrailConfig":{"guardrailIdentifier":"%s","guardrailVersion":"DRAFT"}}"""
                        .formatted(guardrail)).post(MODEL).then();
            };
        }
    }

    @RegisterExtension
    final KeyCaller caller = new KeyCaller("bedrock:*", "cloudformation:*");
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("keyed");
    private String key;

    @BeforeEach
    void open() {
        cleanup.register(() -> guardrails().extract().<List<String>>path("guardrails.id")
                .forEach(id -> asRoot().delete("/guardrails/" + id)));
        key = caller.key();
    }

    // Catches: a guardrail made for a caller who lacks one of the four permissions, or one asked for as another
    // service's request.
    @Test
    void aGuardrailUnderAKeyNeedsWhatTheGuideListsForThoseWhoManageIt() {
        for (String missing : MANAGE) {
            caller.allow(statement("Allow", MANAGE.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertNotPermitted(create(key));
            guardrails().body("guardrails", empty());
        }
        caller.allow(onlyWith(MANAGE, VIA, "bedrock.us-west-2.amazonaws.com"));
        assertNotPermitted(create(key));

        caller.allow(onlyWith(MANAGE, VIA, "bedrock.us-east-1.amazonaws.com"));
        String made = create(key).statusCode(202).extract().path("guardrailId");
        guardrail(made).body("kmsKeyArn", equalTo(key));
    }

    // Catches: a guardrail given a key its caller may not use, or changed by the refused request.
    @Test
    void anUpdateThatNamesAKeyNeedsTheSame() {
        String plain = make(null);
        for (String missing : MANAGE) {
            caller.allow(statement("Allow", MANAGE.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertNotPermitted(update(plain, "changed", key));
            guardrail(plain).body("kmsKeyArn", nullValue()).body("blockedInputMessaging", equalTo("in"));
        }
        caller.allow();
        update(plain, "changed", null).statusCode(202);
        caller.allow(statement("Allow", MANAGE, key));
        update(plain, "again", key).statusCode(202);
        guardrail(plain).body("kmsKeyArn", equalTo(key)).body("blockedInputMessaging", equalTo("again"));
    }

    // Catches: a version made of a guardrail whose key the caller may not use.
    @Test
    void aVersionOfAGuardrailUnderAKeyNeedsAGrantAndDecrypt() {
        String keyed = make(key);
        caller.allow(statement("Allow", GRANT, key));
        assertNotPermitted(version(keyed));
        caller.allow(statement("Allow", DECRYPT, key));
        assertNotPermitted(version(keyed));

        caller.allow(statement("Allow", List.of(GRANT, DECRYPT), key));
        version(keyed).statusCode(202).body("version", equalTo("1"));
        caller.allow();
        version(make(null)).statusCode(202);
    }

    // Catches: what a guardrail holds read for a caller who may not decrypt it, or the permission asked for where a
    // guardrail has no key.
    @ParameterizedTest
    @EnumSource
    void whoUsesAGuardrailUnderAKeyNeedsDecryptOnIt(Use use) {
        String keyed = make(key);
        caller.allow(statement("Allow", List.of("kms:DescribeKey", "kms:GenerateDataKey", GRANT), key));
        assertNotPermitted(use.send(asCaller(), keyed));
        use.send(asCaller(), make(null)).statusCode(200);

        caller.allow(statement("Allow", DECRYPT, key));
        use.send(asCaller(), keyed).statusCode(200);
    }

    // Catches: a condition on what no page says of the request taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheRequestRefuses() {
        String keyed = make(key);
        caller.allow(onlyWith(List.of(DECRYPT), VIA, "bedrock.us-east-1.amazonaws.com"));
        Use.GET.send(asCaller(), keyed).statusCode(200);
        assertNotPermitted(Use.APPLY.send(asCaller(), keyed));
        caller.allow(onlyWith(List.of(DECRYPT), "kms:EncryptionContextKeys", "*"));
        assertNotPermitted(Use.GET.send(asCaller(), keyed));
    }

    // Catches: a guardrail under a key that isn't there, is one of another Region, is asymmetric or is disabled, for
    // a caller allowed everything, and the use of one whose key was disabled later.
    @Test
    void aKeyThatCannotEncryptAGuardrailIsRefused() {
        caller.allow(statement("Allow", "kms:*", "*"));
        String keyed = make(key);
        for (String unusable : caller.unusableKeys(Region.US_EAST_1)) {
            create(unusable).statusCode(400).header("X-Amzn-Errortype", equalTo("ValidationException"))
                    .body("message", equalTo("The kmsKeyId provided is invalid."));
        }
        guardrails().body("guardrails.id", equalTo(List.of(keyed)));
        caller.admin(KmsClient.builder()).disableKey(disable -> disable.keyId(key));
        assertNotPermitted(Use.APPLY.send(asCaller(), keyed));
    }

    // Catches: an API key's user refused as nobody known, or let use a key they may not.
    @ParameterizedTest
    @EnumSource
    void anApiKeyUsesTheKeyAsItsUser(Use use) {
        String keyed = make(key);
        XmlPath created = given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", caller.rootAuth("iam")).formParam("Action", "CreateServiceSpecificCredential")
                .formParam("UserName", caller.userName()).formParam("ServiceName", "bedrock.amazonaws.com")
                .post("/").then().statusCode(200).extract().xmlPath();
        cleanup.register(() -> given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", caller.rootAuth("iam")).formParam("Action", "DeleteServiceSpecificCredential")
                .formParam("UserName", caller.userName()).formParam("ServiceSpecificCredentialId",
                        created.getString("**.find { it.name() == 'ServiceSpecificCredentialId' }")).post("/"));
        String longTerm = created.getString("**.find { it.name() == 'ServiceCredentialSecret' }");
        String shortTerm = BedrockApiKeyTokens.shortTermKey(
                AwsCredentialsIdentity.create(caller.accessKeyId(), caller.secretAccessKey()), "us-east-1");

        for (String apiKey : List.of(longTerm, shortTerm)) {
            caller.allow();
            assertNotPermitted(use.send(bearer(apiKey), keyed));
            caller.allow(statement("Allow", DECRYPT, key));
            use.send(bearer(apiKey), keyed).statusCode(200);
        }
    }

    // Catches: a stack that makes, changes or versions a guardrail under a key its caller may not use, or the
    // permissions asked for by an update that changes only tags.
    @Test
    void aStacksGuardrailNeedsThemOfTheStacksCaller() {
        String stacks = caller.rootAuth("cloudformation");
        cleanup.register(() -> stack(caller.account(), "DeleteStack", null, null));
        caller.allow(statement("Allow", List.of(DECRYPT, "kms:DescribeKey", "kms:GenerateDataKey"), key));
        stack(caller.accessKeyId(), "CreateStack", "in", "one");
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(name, stacks), containsString(NOT_PERMITTED));
        guardrails().body("guardrails", empty());
        stack(caller.account(), "DeleteStack", null, null);
        CfnStackWaits.awaitStackDeleted(name, stacks);

        caller.allow(statement("Allow", MANAGE, key));
        stack(caller.accessKeyId(), "CreateStack", "in", "one");
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("CREATE_COMPLETE"));
        String made = guardrails().body("guardrails.size()", equalTo(1)).extract().path("guardrails[0].id");
        guardrail(made).body("kmsKeyArn", equalTo(key));

        caller.allow();
        stack(caller.accessKeyId(), "UpdateStack", "in", "two");
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("UPDATE_COMPLETE"));
        stack(caller.accessKeyId(), "UpdateStack", "changed", "two");
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("UPDATE_ROLLBACK_COMPLETE"));
        guardrail(made).body("blockedInputMessaging", equalTo("in"));
        stack(caller.account(), "DeleteStack", null, null);
        CfnStackWaits.awaitStackDeleted(name, stacks);
    }

    private static void assertNotPermitted(ValidatableResponse answer) {
        answer.statusCode(403).header("X-Amzn-Errortype", equalTo("AccessDeniedException"))
                .body("message", equalTo(NOT_PERMITTED));
    }

    private ValidatableResponse create(String kmsKeyId) {
        return asCaller().body(settings(uniqueName("guard"), "in", kmsKeyId)).post("/guardrails")
                .then();
    }

    /** The ID of a guardrail the account itself makes, with the key {@code kmsKeyId} names or without one. */
    private String make(String kmsKeyId) {
        return asRoot().body(settings(uniqueName("guard"), "in", kmsKeyId)).post("/guardrails").then()
                .statusCode(202).extract().path("guardrailId");
    }

    private ValidatableResponse update(String id, String input, String kmsKeyId) {
        return asCaller().body(settings(uniqueName("guard"), input, kmsKeyId))
                .put("/guardrails/" + id).then();
    }

    private ValidatableResponse version(String id) {
        return asCaller().body("{}").post("/guardrails/" + id).then();
    }

    private static String settings(String name, String input, String kmsKeyId) {
        return """
                {"name":"%s","blockedInputMessaging":"%s","blockedOutputsMessaging":"out",
                 "wordPolicyConfig":{"wordsConfig":[{"text":"blocked"}]}%s}""".formatted(name, input,
                kmsKeyId == null ? "" : ",\"kmsKeyId\":\"" + kmsKeyId + "\"");
    }

    private ValidatableResponse guardrail(String id) {
        return asRoot().get("/guardrails/" + id).then().statusCode(200);
    }

    private ValidatableResponse guardrails() {
        return asRoot().get("/guardrails").then().statusCode(200);
    }

    private RequestSpecification asCaller() {
        return given().header("Authorization", caller.auth("bedrock")).contentType("application/json");
    }

    private RequestSpecification asRoot() {
        return given().header("Authorization", caller.rootAuth("bedrock")).contentType("application/json");
    }

    private static RequestSpecification bearer(String apiKey) {
        return given().header("Authorization", "Bearer " + apiKey).contentType("application/json");
    }

    private void stack(String accessKeyId, String action, String input, String tag) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "cloudformation"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", action)
                .formParam("StackName", name);
        if (input != null) {
            request.formParam("TemplateBody", """
                    {"Resources": {
                        "Guard": {"Type": "AWS::Bedrock::Guardrail", "Properties": {"Name": "%s",
                            "BlockedInputMessaging": "%s", "BlockedOutputsMessaging": "out", "KmsKeyArn": "%s",
                            "WordPolicyConfig": {"WordsConfig": [{"Text": "blocked"}]},
                            "Tags": [{"Key": "stage", "Value": "%s"}]}},
                        "One": {"Type": "AWS::Bedrock::GuardrailVersion", "Properties": {
                            "GuardrailIdentifier": {"Fn::GetAtt": ["Guard", "GuardrailId"]}}}}}"""
                    .formatted(name, input, key, tag));
        }
        request.post("/").then().statusCode(200);
    }
}
