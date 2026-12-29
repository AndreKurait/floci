package io.floci.aws.services.iot;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.oneOf;

/**
 * An IoT request that attaches a policy or a certificate, or lists what a certificate is attached to, is decided on the
 * certificate or thing group it names: in the body's {@code target} for a policy, in the {@code x-amzn-principal} header
 * for a thing, the one place AWS documents for each and the one the operation reads.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IotPrincipalIamIntegrationTest {

    private static final String ADMIN = "test";
    private static final String PRINCIPAL = "x-amzn-principal";

    /** What a policy is attached to. */
    enum Target { CERTIFICATE, THING_GROUP }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String user;
    private String accessKeyId;

    @BeforeEach
    void createCaller() {
        user = uniqueName("iot-principal-");
        accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ADMIN, "iam"), user).accessKeyId();
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void aPolicyIsAttachedAndDetachedOnlyWhereTheTargetIsAllowed(Target kind) {
        String one = target(kind);
        String other = target(kind);
        String policy = policy(one, other);

        may(statement("Allow", "iot:AttachPolicy", one));
        refused(target(Method.PUT, policy, other), "iot:AttachPolicy", other);
        assertTargets(policy, one, false);
        target(Method.PUT, policy, one).statusCode(200);
        assertTargets(policy, one, true);

        may(statement("Allow", "iot:DetachPolicy", other));
        refused(target(Method.POST, policy, one), "iot:DetachPolicy", one);
        assertTargets(policy, one, true);
        may(statement("Allow", "iot:DetachPolicy", one));
        target(Method.POST, policy, one).statusCode(200);
        assertTargets(policy, one, false);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void aDenyOnOneTargetKeepsAPolicyFromItAlone(Target kind) {
        String one = target(kind);
        String other = target(kind);
        String policy = policy(one, other);

        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:AttachPolicy", one));
        refused(target(Method.PUT, policy, one), "iot:AttachPolicy", one);
        assertTargets(policy, one, false);
        target(Method.PUT, policy, other).statusCode(200);

        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:DetachPolicy", other));
        refused(target(Method.POST, policy, other), "iot:DetachPolicy", other);
        assertTargets(policy, other, true);
        target(Method.POST, policy, one).statusCode(200);
    }

    @Test
    void aCertificateIsAttachedToAThingAndDetachedOnlyWhereItIsAllowed() {
        String one = certificate();
        String other = certificate();
        String thing = thing(one, other);

        may(statement("Allow", "iot:AttachThingPrincipal", one));
        refused(principal(Method.PUT, thing, other), "iot:AttachThingPrincipal", other);
        principal(Method.PUT, thing, one).statusCode(200);
        assertPrincipals(thing, one, true);
        assertPrincipals(thing, other, false);

        may(statement("Allow", "iot:DetachThingPrincipal", other));
        refused(principal(Method.DELETE, thing, one), "iot:DetachThingPrincipal", one);
        assertPrincipals(thing, one, true);
        may(statement("Allow", "iot:DetachThingPrincipal", one));
        principal(Method.DELETE, thing, one).statusCode(200);
        assertPrincipals(thing, one, false);
    }

    @Test
    void aDenyOnOneCertificateKeepsThingsFromItAlone() {
        String one = certificate();
        String other = certificate();
        String thing = thing(one, other);

        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:AttachThingPrincipal", one));
        refused(principal(Method.PUT, thing, one), "iot:AttachThingPrincipal", one);
        assertPrincipals(thing, one, false);
        principal(Method.PUT, thing, other).statusCode(200);

        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:DetachThingPrincipal", other));
        refused(principal(Method.DELETE, thing, other), "iot:DetachThingPrincipal", other);
        assertPrincipals(thing, other, true);
        principal(Method.DELETE, thing, one).statusCode(200);
    }

    /**
     * AWS gives both operations {@code iot:thingArn}, the ARN of the thing, beside the certificate as their resource.
     * A thing's name may hold colons, so one that starts as an ARN does is a name all the same.
     */
    @ParameterizedTest
    @ValueSource(strings = {"thing-", "arn:aws:iot:us-east-1:000000000000:thing-"})
    void aCertificateIsAttachedAndDetachedOnlyForTheThingAPolicyNames(String named) {
        String certificate = certificate();
        String one = thingNamed(named, certificate);
        String other = thingNamed(named, certificate);

        may(forThing("Allow", "iot:AttachThingPrincipal", certificate, "ArnEquals", one));
        refused(principal(Method.PUT, other, certificate), "iot:AttachThingPrincipal", certificate);
        principal(Method.PUT, one, certificate).statusCode(200);
        assertPrincipals(one, certificate, true);
        assertPrincipals(other, certificate, false);

        may(forThing("Allow", "iot:DetachThingPrincipal", certificate, "ArnEquals", other));
        refused(principal(Method.DELETE, one, certificate), "iot:DetachThingPrincipal", certificate);
        assertPrincipals(one, certificate, true);
        may(forThing("Allow", "iot:DetachThingPrincipal", certificate, "ArnEquals", one));
        principal(Method.DELETE, one, certificate).statusCode(200);
        assertPrincipals(one, certificate, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"thing-", "arn:aws:iot:us-east-1:000000000000:thing-"})
    void aDenyOnOneThingKeepsCertificatesFromItAlone(String named) {
        String certificate = certificate();
        String one = thingNamed(named, certificate);
        String other = thingNamed(named, certificate);

        may(statement("Allow", "iot:*", "*"),
                forThing("Deny", "iot:AttachThingPrincipal", certificate, "StringEquals", one));
        refused(principal(Method.PUT, one, certificate), "iot:AttachThingPrincipal", certificate);
        assertPrincipals(one, certificate, false);
        principal(Method.PUT, other, certificate).statusCode(200);

        may(statement("Allow", "iot:*", "*"),
                forThing("Deny", "iot:DetachThingPrincipal", certificate, "StringEquals", other));
        refused(principal(Method.DELETE, other, certificate), "iot:DetachThingPrincipal", certificate);
        assertPrincipals(other, certificate, true);
        may(statement("Allow", "iot:*", "*"),
                forThing("Deny", "iot:DetachThingPrincipal", certificate, "StringEquals", one));
        principal(Method.DELETE, other, certificate).statusCode(200);
        assertPrincipals(other, certificate, false);
    }

    /** The V2 list is an operation of its own name, and AWS gives both the certificate as their resource. */
    @ParameterizedTest
    @CsvSource({"/principals/things, iot:ListPrincipalThings", "/principals/things-v2, iot:ListPrincipalThingsV2"})
    void theThingsOfACertificateAreListedOnlyWhereItIsAllowed(String path, String action) {
        String one = certificate();
        String other = certificate();

        may(statement("Allow", action, one));
        caller().header(PRINCIPAL, one).when().get(path).then().statusCode(200);
        refused(caller().header(PRINCIPAL, other).when().get(path).then(), action, other);

        may(statement("Allow", "iot:*", "*"), statement("Deny", action, one));
        refused(caller().header(PRINCIPAL, one).when().get(path).then(), action, one);
        caller().header(PRINCIPAL, other).when().get(path).then().statusCode(200);
    }

    /** The Service Authorization Reference gives ListAttachedPolicies no resource type, so only {@code *} allows it. */
    @Test
    void theAttachedPoliciesAreListedOnEveryResourceOrNone() {
        String certificate = certificate();

        may(statement("Allow", "iot:ListAttachedPolicies", certificate));
        caller().when().post("/attached-policies/{target}", certificate).then().statusCode(403)
                .body(containsString("iot:ListAttachedPolicies"));
        may(statement("Allow", "iot:ListAttachedPolicies", "*"));
        caller().when().post("/attached-policies/{target}", certificate).then().statusCode(200)
                .body("policies", empty());
    }

    /** The operation reads the body as JSON whatever its content type says, and so does the check. */
    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/x-amz-json-1.1", "text/plain", "application/xml",
            "application/x-www-form-urlencoded", "application/cbor", "application/json; charset=UTF-16",
            "application/json; charset=IBM037"})
    void aTargetIsCheckedWhateverContentTypeItsBodyIsSentAs(String contentType) {
        String certificate = certificate();
        String policy = policy(certificate);
        boolean encoded = contentType.contains("charset=");
        Charset charset = encoded ? Charset.forName(contentType.split("charset=")[1]) : StandardCharsets.UTF_8;

        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:AttachPolicy", certificate));
        // The client would encode a form body itself; every body goes out as the bytes given. One in another charset
        // is refused by the check or, where the operation can't parse it, by the operation.
        caller().config(config().encoderConfig(encoderConfig()
                        .encodeContentTypeAs("application/x-www-form-urlencoded", ContentType.TEXT)))
                .contentType(contentType).body(" {\"target\":\"%s\"}".formatted(certificate).getBytes(charset))
                .when().put("/target-policies/" + policy).then().statusCode(encoded ? oneOf(400, 403) : is(403));
        assertTargets(policy, certificate, false);
    }

    /** Which of two principals is meant is unknown, so neither is acted on. */
    @Test
    void aRepeatedPrincipalHeaderIsRefused() {
        String one = certificate();
        String other = certificate();
        String thing = thing(one, other);
        String principals = "/things/" + thing + "/principals";
        may(statement("Allow", "iot:*", "*"), statement("Deny", "iot:*", one));

        for (String first : new String[] {one, other}) {
            RequestSpecification both = caller().header(PRINCIPAL, first, first.equals(one) ? other : one);
            for (ValidatableResponse refused : List.of(both.when().put(principals).then(),
                    both.when().delete(principals).then(), both.when().get("/principals/things").then(),
                    both.when().get("/principals/things-v2").then())) {
                refused.statusCode(400).body("message", equalTo("The header " + PRINCIPAL + " must be sent once."));
            }
        }
        assertPrincipals(thing, one, false);
        assertPrincipals(thing, other, false);
    }

    @Test
    void aTargetOrPrincipalSentAnywhereElseIsMissing() {
        String certificate = certificate();
        String policy = policy(certificate);
        String thing = thing(certificate);
        may(statement("Allow", "iot:*", "*"));

        for (Method method : new Method[] {Method.PUT, Method.POST}) {
            invalid(caller().queryParam("target", certificate).contentType("application/json").body("{}")
                    .when().request(method, "/target-policies/" + policy).then(), "Target is required");
        }
        for (Method method : new Method[] {Method.PUT, Method.DELETE}) {
            invalid(caller().queryParam("principal", certificate).when()
                    .request(method, "/things/" + thing + "/principals").then(), "Principal is required");
        }
        invalid(caller().queryParam("principal", certificate).when().get("/principals/things").then(),
                "Principal is required");
        assertTargets(policy, certificate, false);
        assertPrincipals(thing, certificate, false);
    }

    private void may(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ADMIN, "iam"), user, "p",
                policyOf(String.join(",", statements)));
    }

    /** A statement for {@code certificate} alone, where the request's thing is {@code thing}. */
    private static String forThing(String effect, String action, String certificate, String operator, String thing) {
        return """
                {"Effect": "%s", "Action": "%s", "Resource": "%s",
                 "Condition": {"%s": {"iot:thingArn": "arn:aws:iot:us-east-1:000000000000:thing/%s"}}}"""
                .formatted(effect, action, certificate, operator, thing);
    }

    private static void refused(ValidatableResponse response, String action, String resource) {
        response.statusCode(403).body(containsString(action + " on resource: " + resource));
    }

    private static void invalid(ValidatableResponse response, String message) {
        response.statusCode(400).body("__type", equalTo("InvalidRequestException")).body("message", equalTo(message));
    }

    private ValidatableResponse target(Method method, String policy, String target) {
        return target(caller(), method, policy, target);
    }

    private static ValidatableResponse target(RequestSpecification request, Method method, String policy, String target) {
        return request.contentType("application/json").body("{\"target\":\"" + target + "\"}")
                .when().request(method, "/target-policies/" + policy).then();
    }

    private ValidatableResponse principal(Method method, String thing, String principal) {
        return caller().header(PRINCIPAL, principal).when().request(method, "/things/" + thing + "/principals").then();
    }

    private static void assertTargets(String policy, String target, boolean attached) {
        admin().when().post("/policy-targets/" + policy).then().statusCode(200)
                .body("targets", attached ? hasItem(target) : not(hasItem(target)));
    }

    private static void assertPrincipals(String thing, String principal, boolean attached) {
        admin().when().get("/things/" + thing + "/principals").then().statusCode(200)
                .body("principals", attached ? hasItem(principal) : not(hasItem(principal)));
    }

    private String target(Target kind) {
        return kind == Target.CERTIFICATE ? certificate() : thingGroup();
    }

    private String certificate() {
        return IotDeviceIdentity.provision("us-east-1", false, cleanup).certificateArn;
    }

    private String thingGroup() {
        String group = uniqueName("group-");
        String arn = admin().contentType("application/json").body("{}").when().post("/thing-groups/" + group)
                .then().statusCode(200).extract().path("thingGroupArn");
        cleanup.register(() -> admin().when().delete("/thing-groups/" + group).then().statusCode(200));
        return arn;
    }

    /** A policy that is detached from {@code targets} and deleted after the test. */
    private String policy(String... targets) {
        String policy = uniqueName("policy-");
        admin().contentType("application/json")
                .body("{\"policyDocument\":\"{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[]}\"}")
                .when().post("/policies/" + policy).then().statusCode(200);
        cleanup.register(() -> {
            for (String target : targets) {
                target(admin(), Method.POST, policy, target).statusCode(200);
            }
            admin().when().delete("/policies/" + policy).then().statusCode(200);
        });
        return policy;
    }

    /** A thing that is detached from {@code principals} and deleted after the test. */
    private String thing(String... principals) {
        return thingNamed("thing-", principals);
    }

    private String thingNamed(String prefix, String... principals) {
        String thing = uniqueName(prefix);
        admin().contentType("application/json").body("{}").when().post("/things/" + thing).then().statusCode(200);
        cleanup.register(() -> {
            for (String principal : principals) {
                admin().header(PRINCIPAL, principal).when().delete("/things/" + thing + "/principals")
                        .then().statusCode(200);
            }
            admin().when().delete("/things/" + thing).then().statusCode(200);
        });
        return thing;
    }

    private RequestSpecification caller() {
        return given().header("Authorization", auth(accessKeyId, "iot"));
    }

    private static RequestSpecification admin() {
        return given().header("Authorization", auth(ADMIN, "iot"));
    }
}
