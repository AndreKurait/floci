package io.floci.aws.services.sns;

import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.Map;

import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SNS topic policies under IAM enforcement: they decide the calls AWS services make to a topic,
 * through {@link ServiceCallAuthorizer}, and take part in IAM callers' requests the way any resource
 * policy does.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnsTopicPolicyEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "121212121212";
    private static final String OTHER = "343434343434";
    private static final String BUCKETS_ONLY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""";

    @Inject
    ServiceCallAuthorizer authorizer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theDefaultTopicPolicyAdmitsAServiceActingForTheOwnersAccount() {
        String topicArn = createTopic(OWNER, "default-" + suffix());

        assertEquals(Decision.ALLOW, sesPublish(topicArn, configurationSet(OWNER, "my-set"), OWNER));
        assertEquals(Decision.DENY, sesPublish(topicArn, configurationSet(OTHER, "my-set"), OTHER));
    }

    @Test
    void aTopicPolicyGrantingSesAdmitsTheConfigurationSetItNames() {
        String topicArn = createTopic(OWNER, "granted-" + suffix());
        setTopicPolicy(OWNER, topicArn, """
                {"Version":"2012-10-17","Id":"notification-policy","Statement":[{
                  "Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},"Action":"sns:Publish",
                  "Resource":"%s",
                  "Condition":{"StringEquals":{"AWS:SourceAccount":"%s","AWS:SourceArn":"%s"}}}]}"""
                .formatted(topicArn, OWNER, configurationSet(OWNER, "my-set")));

        assertEquals(Decision.ALLOW, sesPublish(topicArn, configurationSet(OWNER, "my-set"), OWNER));
        assertEquals(Decision.DENY, sesPublish(topicArn, configurationSet(OWNER, "other-set"), OWNER));
        assertEquals(Decision.DENY, sesPublish(topicArn, configurationSet(OTHER, "my-set"), OTHER));
    }

    @Test
    void aTopicWhosePolicyNoLongerAdmitsSesRefusesIt() {
        String topicArn = createTopic(OWNER, "replaced-" + suffix());
        setTopicPolicy(OWNER, topicArn, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sns:Publish",
                  "Resource":"%s"}]}""".formatted(OWNER, topicArn));

        assertEquals(Decision.DENY, sesPublish(topicArn, configurationSet(OWNER, "my-set"), OWNER));
    }

    @Test
    void aTopicThatDoesNotExistRefusesEveryService() {
        String topicArn = "arn:aws:sns:" + REGION + ":" + OWNER + ":missing-" + suffix();

        assertEquals(Decision.DENY, sesPublish(topicArn, configurationSet(OWNER, "my-set"), OWNER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "query"})
    void aPublishToAnotherAccountsTopicNeedsItsTopicPolicy(String protocol) {
        String topicArn = createTopic(OWNER, "foreign-" + suffix());
        String publisher = createUser(OTHER, "publisher-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:Publish","Resource":"*"}]}""");

        publish(protocol, publisher, topicArn)
                .statusCode(allOf(greaterThanOrEqualTo(400), lessThan(500)));
    }

    /**
     * SNS developer guide, "Grant AWS account access to a topic": once the owner's topic policy grants another account
     * {@code sns:Publish}, "the AWS account 1111-2222-3333 will have permission to publish messages to the topic". The
     * request acts on the owner's topic alone, so a caller whose own policy names only that topic is let through: the
     * caller's own topic of that name, which its policy does not name, is not checked.
     */
    @ParameterizedTest
    @ValueSource(strings = {"json", "query"})
    void aPublishToAnotherAccountsTopicItsPolicyGrantsActsOnThatTopicAlone(String protocol) {
        String name = "granted-foreign-" + suffix();
        String topicArn = createTopic(OWNER, name);
        createTopic(OTHER, name);
        String userName = "foreign-publisher-" + suffix();
        String publisher = createUser(OTHER, userName, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:Publish","Resource":"%s"}]}""".formatted(topicArn));
        setTopicPolicy(OWNER, topicArn, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"sns:Publish",
                  "Resource":"%s"}]}""".formatted(OTHER, userName, topicArn));

        publish(protocol, publisher, topicArn).statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "query"})
    void aSameAccountTopicPolicyGrantsOnItsOwn(String protocol) {
        String topicArn = createTopic(OWNER, "own-grant-" + suffix());
        String userName = "granted-" + suffix();
        String publisher = createUser(OWNER, userName, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""");
        setTopicPolicy(OWNER, topicArn, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"sns:Publish",
                  "Resource":"%s"}]}""".formatted(OWNER, userName, topicArn));

        publish(protocol, publisher, topicArn).statusCode(200);
    }

    /** SNS keeps a subscription's protocol in lower case, so a policy is asked about that one, however it is written. */
    @ParameterizedTest
    @ValueSource(strings = {"sqs", "SQS", "Sqs"})
    void aPolicyOnTheProtocolCountsHoweverTheRequestWritesIt(String protocol) {
        String topicArn = createTopic(OWNER, "protocol-" + suffix());
        String queueArn = "arn:aws:sqs:" + REGION + ":" + OWNER + ":orders";
        String refused = createUser(OWNER, "refused-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:Subscribe","Resource":"*"},
                  {"Effect":"Deny","Action":"sns:Subscribe","Resource":"*",
                   "Condition":{"StringEquals":{"sns:Protocol":"sqs"}}}]}""");
        String admitted = createUser(OWNER, "admitted-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:Subscribe","Resource":"*",
                   "Condition":{"StringEquals":{"sns:Protocol":"sqs"}}}]}""");

        sns(refused, "Subscribe", "TopicArn", topicArn, "Protocol", protocol, "Endpoint", queueArn).statusCode(403);
        sns(admitted, "Subscribe", "TopicArn", topicArn, "Protocol", protocol, "Endpoint", queueArn).statusCode(200);
    }

    /**
     * IAM User Guide, "AWS JSON policy elements: Principal": a role's ARN "transforms to the role's unique principal ID
     * when you save the policy", so once the role is deleted "The policy no longer applies, even if you recreate the
     * role".
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::%s:role/%s", "arn:aws:sts::%s:assumed-role/%s/sx"})
    void aRoleMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore(String principalForm) {
        String topicArn = createTopic(OWNER, "again-" + suffix());
        String name = "sns-again-" + suffix();
        String principal = principalForm.formatted(OWNER, name);
        String session = principal.endsWith("/sx") ? ":sx" : "";
        Session before = roleSession(name);
        String id = roleId(name);
        setTopicPolicy(OWNER, topicArn, policy(granting(principal, topicArn)));
        publish(before, topicArn).statusCode(200);
        assertEquals(principal, shownPrincipal(topicArn));

        EnforcementFixtures.removeRole(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "iam"), name);
        assertEquals(id + session, shownPrincipal(topicArn));
        Session again = roleSession(name);

        publish(again, topicArn).statusCode(403);
        assertEquals(id + session, shownPrincipal(topicArn));
        setTopicPolicy(OWNER, topicArn, policy(granting(principal, topicArn)));
        publish(again, topicArn).statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "query"})
    void aUserMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore(String protocol) {
        String topicArn = createTopic(OWNER, "again-" + suffix());
        String name = "sns-again-" + suffix();
        String before = createUser(OWNER, name, BUCKETS_ONLY);
        setTopicPolicy(OWNER, topicArn, policy(granting("arn:aws:iam::" + OWNER + ":user/" + name, topicArn)));
        publish(protocol, before, topicArn).statusCode(200);

        EnforcementFixtures.removeUser(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "iam"), name);
        String again = createUser(OWNER, name, BUCKETS_ONLY);

        publish(protocol, again, topicArn).statusCode(allOf(greaterThanOrEqualTo(400), lessThan(500)));
        assertTrue(shownPrincipal(topicArn).startsWith("AIDA"), shownPrincipal(topicArn));
    }

    /**
     * IAM User Guide, "AWS JSON policy elements: NotPrincipal": a Deny's NotPrincipal naming a user
     * without its account "might deny access to the entire account", and it "will always deny any IAM
     * principal that has a permissions boundary policy attached".
     */
    @ParameterizedTest
    @ValueSource(strings = {"json", "query"})
    void aDenysNotPrincipalSparesAUserNamedWithItsAccountAndNoBoundary(String protocol) {
        String topicArn = createTopic(OWNER, "not-principal-" + suffix());
        String userName = "spared-" + suffix();
        String publisher = createUser(OWNER, userName, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:Publish","Resource":"*"}]}""");
        String userArn = "arn:aws:iam::" + OWNER + ":user/" + userName;

        setTopicPolicy(OWNER, topicArn, denyAllBut(topicArn, userArn));
        publish(protocol, publisher, topicArn).statusCode(allOf(greaterThanOrEqualTo(400), lessThan(500)));

        setTopicPolicy(OWNER, topicArn, denyAllBut(topicArn, userArn, "arn:aws:iam::" + OWNER + ":root"));
        publish(protocol, publisher, topicArn).statusCode(200);

        String boundaryArn = "arn:aws:iam::" + OWNER + ":policy/boundary-" + suffix();
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "iam"), boundaryArn));
        iam(OWNER, "CreatePolicy", Map.of("PolicyName", boundaryArn.substring(boundaryArn.lastIndexOf('/') + 1),
                "PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"sns:*","Resource":"*"}]}"""));
        iam(OWNER, "PutUserPermissionsBoundary", Map.of("UserName", userName, "PermissionsBoundary", boundaryArn));
        publish(protocol, publisher, topicArn).statusCode(allOf(greaterThanOrEqualTo(400), lessThan(500)));
    }

    /**
     * A topic ARN of another account names that account's topic, and that topic's policy decides the call: refused
     * while it grants the caller nothing, then acting on that topic, never on the caller's topic of the same name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"GetTopicAttributes", "SetTopicAttributes", "AddPermission", "RemovePermission",
            "DeleteTopic"})
    void anotherAccountsTopicArnActsOnThatTopicAsItsPolicyAllows(String action) {
        String name = "managed-" + suffix();
        String topicArn = createTopic(OWNER, name);
        String ownArn = createTopic(OTHER, name);
        String userName = "manager-" + suffix();
        String caller = createUser(OTHER, userName, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sns:*","Resource":"*"}]}""");
        setTopicPolicy(OTHER, ownArn, policy(removable(OTHER, ownArn)));
        setTopicPolicy(OWNER, topicArn, policy(removable(OWNER, topicArn)));

        topicAction(caller, action, topicArn).statusCode(allOf(greaterThanOrEqualTo(400), lessThan(500)));
        assertUnchanged(OWNER, topicArn);
        assertUnchanged(OTHER, ownArn);

        setTopicPolicy(OWNER, topicArn, policy(removable(OWNER, topicArn), """
                {"Sid":"granted","Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},
                 "Action":"sns:%s","Resource":"%s"}""".formatted(OTHER, userName, action, topicArn)));
        String answer = topicAction(caller, action, topicArn).statusCode(200).extract().asString();

        switch (action) {
            case "GetTopicAttributes" -> {
                assertTrue(answer.contains("<value>" + topicArn + "</value>"), answer);
                assertTrue(answer.contains("<value>" + OWNER + "</value>"), answer);
            }
            case "SetTopicAttributes" -> assertTrue(attributes(OWNER, topicArn).contains("renamed-by-caller"));
            case "AddPermission" -> assertTrue(attributes(OWNER, topicArn).contains("added-by-caller"));
            case "RemovePermission" -> assertFalse(attributes(OWNER, topicArn).contains("removable"));
            case "DeleteTopic" -> sns(OWNER, "GetTopicAttributes", "TopicArn", topicArn).statusCode(404);
            default -> throw new IllegalArgumentException(action);
        }
        assertUnchanged(OTHER, ownArn);
    }

    /** The call {@code action} makes on {@code topicArn}, signed with {@code accessKeyId}, through the Query protocol. */
    private ValidatableResponse topicAction(String accessKeyId, String action, String topicArn) {
        return switch (action) {
            case "SetTopicAttributes" -> sns(accessKeyId, action, "TopicArn", topicArn,
                    "AttributeName", "DisplayName", "AttributeValue", "renamed-by-caller");
            case "AddPermission" -> sns(accessKeyId, action, "TopicArn", topicArn, "Label", "added-by-caller",
                    "AWSAccountId.member.1", OTHER, "ActionName.member.1", "Publish");
            case "RemovePermission" -> sns(accessKeyId, action, "TopicArn", topicArn, "Label", "removable");
            default -> sns(accessKeyId, action, "TopicArn", topicArn);
        };
    }

    /** A topic as {@link #anotherAccountsTopicArnActsOnThatTopicAsItsPolicyAllows} set it up, read by its owner. */
    private void assertUnchanged(String account, String topicArn) {
        String attributes = attributes(account, topicArn);
        assertTrue(attributes.contains("removable"), attributes);
        assertFalse(attributes.contains("renamed-by-caller"), attributes);
        assertFalse(attributes.contains("added-by-caller"), attributes);
    }

    private String attributes(String account, String topicArn) {
        return sns(account, "GetTopicAttributes", "TopicArn", topicArn).statusCode(200).extract().asString();
    }

    private ValidatableResponse sns(String accessKeyId, String action, String... params) {
        return EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(accessKeyId, "sns"), action,
                params);
    }

    private static String removable(String account, String topicArn) {
        return """
                {"Sid":"removable","Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sns:Publish",
                 "Resource":"%s"}""".formatted(account, topicArn);
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String granting(String principal, String topicArn) {
        return """
                {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sns:Publish","Resource":"%s"}"""
                .formatted(principal, topicArn);
    }

    /** The principal the first statement of the topic's policy names, as GetTopicAttributes shows it. */
    private String shownPrincipal(String topicArn) {
        String policy = sns(OWNER, "GetTopicAttributes", "TopicArn", topicArn).statusCode(200).extract().xmlPath()
                .getString("GetTopicAttributesResponse.GetTopicAttributesResult.Attributes.entry"
                        + ".find { it.key == 'Policy' }.value");
        return JsonPath.from(policy).getString("Statement[0].Principal.AWS");
    }

    /** A session named {@code sx} of a new role {@code name}, whose own policy doesn't allow a publish. */
    private Session roleSession(String name) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), OWNER, "/", name, BUCKETS_ONLY);
        return EnforcementFixtures.assumeRole(baseUri.getPort(), OWNER, roleArn);
    }

    private String roleId(String name) {
        return EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "iam"), "GetRole",
                "RoleName", name).statusCode(200).extract().xmlPath()
                .getString("GetRoleResponse.GetRoleResult.Role.RoleId");
    }

    private static String denyAllBut(String topicArn, String... spared) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"*"},"Action":"sns:Publish","Resource":"%1$s"},
                  {"Effect":"Deny","NotPrincipal":{"AWS":["%2$s"]},"Action":"sns:Publish","Resource":"%1$s"}]}"""
                .formatted(topicArn, String.join("\",\"", spared));
    }

    private Decision sesPublish(String topicArn, String sourceArn, String sourceAccount) {
        return authorizer.authorize("ses", "sns:Publish", topicArn, sourceArn, sourceAccount);
    }

    private static String configurationSet(String account, String name) {
        return "arn:aws:ses:" + REGION + ":" + account + ":configuration-set/" + name;
    }

    private String createTopic(String account, String name) {
        return EnforcementFixtures.createTopic(cleanup, baseUri.getPort(), EnforcementFixtures.auth(account, "sns"), name);
    }

    private void setTopicPolicy(String account, String topicArn, String policy) {
        EnforcementFixtures.setTopicPolicy(baseUri.getPort(), EnforcementFixtures.auth(account, "sns"), topicArn, policy);
    }

    private static ValidatableResponse publish(Session session, String topicArn) {
        return publish(given().header("X-Amz-Security-Token", session.sessionToken()), "query", session.accessKeyId(),
                topicArn);
    }

    private static ValidatableResponse publish(String protocol, String accessKeyId, String topicArn) {
        return publish(given(), protocol, accessKeyId, topicArn);
    }

    /** Publishes through SNS's JSON protocol, or its Query protocol, which carries the topic in a form body. */
    private static ValidatableResponse publish(RequestSpecification unsigned, String protocol, String accessKeyId,
                                               String topicArn) {
        RequestSpecification request = unsigned.header("Authorization", EnforcementFixtures.auth(accessKeyId, "sns"));
        if ("query".equals(protocol)) {
            request = request.contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "Publish").formParam("Version", "2010-03-31")
                    .formParam("TopicArn", topicArn).formParam("Message", "hello");
        } else {
            request = request.header("X-Amz-Target", "SNS_20100331.Publish")
                    .contentType("application/x-amz-json-1.0")
                    .body("{\"TopicArn\":\"" + topicArn + "\",\"Message\":\"hello\"}");
        }
        return request.when().post("/").then();
    }

    /** An IAM user of {@code account} holding {@code policyDocument} inline; returns its access key ID. */
    private String createUser(String account, String userName, String policyDocument) {
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth(account, "iam"), userName).accessKeyId();
        iam(account, "PutUserPolicy", Map.of("UserName", userName, "PolicyName", "inline",
                "PolicyDocument", policyDocument));
        return accessKeyId;
    }

    private static void iam(String account, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", EnforcementFixtures.auth(account, "iam"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
        params.forEach(spec::formParam);
        spec.when().post("/").then().statusCode(200);
    }
}
