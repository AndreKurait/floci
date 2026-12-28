package io.floci.aws.services.opensearch;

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

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a domain publishes logs only to a log group whose resource policies let OpenSearch Service
 * write there, and authenticates with Cognito only through a role that trusts OpenSearch Service and that the caller,
 * of the API or of a stack, may pass to it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OpenSearchDomainSettingsIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String STACKS = auth(ACCOUNT, "cloudformation");
    private static final String DOMAINS = "/2021-01-01/opensearch/domain";
    private static final String ALL_BUT_PASSING = """
            {"Effect": "Allow", "NotAction": "iam:PassRole", "Resource": "*"}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String domain = uniqueName("sec-");
    private final String logGroup = "/aws/opensearch/" + domain;

    @BeforeEach
    void setUp() {
        cleanup.register(() -> openSearch(ACCOUNT).delete(DOMAINS + "/" + domain));
    }

    @Test
    void aDomainPublishesLogsOnlyWhereTheLogGroupsPolicyLetsIt() {
        String group = "{\"logGroupName\": \"" + logGroup + "\"}";
        json("Logs_20140328.CreateLogGroup", "logs", group).statusCode(200);
        cleanup.register(() -> json("Logs_20140328.DeleteLogGroup", "logs", group));
        String logs = "\"LogPublishingOptions\": {\"INDEX_SLOW_LOGS\": {\"Enabled\": true,"
                + " \"CloudWatchLogsLogGroupArn\": \"" + logGroupArn() + "\"}}";
        String both = "\"logs:PutLogEvents\", \"logs:CreateLogStream\"";
        String thisDomain = ", \"Condition\": {\"ArnLike\": {\"aws:SourceArn\": \"" + domainArn(domain) + "\"},"
                + " \"StringEquals\": {\"aws:SourceAccount\": \"" + ACCOUNT + "\"}}";

        refusedLogs(logs);
        for (String policy : List.of(
                statement("route53.amazonaws.com", both, logGroupArn() + ":*", ""),
                statement("es.amazonaws.com", "\"logs:PutLogEvents\"", logGroupArn() + ":*", ""),
                statement("es.amazonaws.com", both, logGroupArn() + "-other:*", ""),
                statement("es.amazonaws.com", both, logGroupArn() + ":*", thisDomain.replace(domain, "another")))) {
            logPolicy(policy);
            refusedLogs(logs);
        }
        openSearch(ACCOUNT).get(DOMAINS + "/" + domain).then().statusCode(409);

        logPolicy(statement("es.amazonaws.com", both, logGroupArn() + ":*", thisDomain));
        create(ACCOUNT, logs).statusCode(200);

        // Another setting is changed without the log group being asked again, as nothing is turned on.
        json("Logs_20140328.DeleteResourcePolicy", "logs", "{\"policyName\": \"" + domain + "\"}").statusCode(200);
        openSearch(ACCOUNT).body("{\"UseCase\": \"SEARCH\"}").post(DOMAINS + "/" + domain + "/config").then()
                .statusCode(200);
        openSearch(ACCOUNT).body("{" + logs.replace("INDEX_SLOW_LOGS", "SEARCH_SLOW_LOGS") + "}")
                .post(DOMAINS + "/" + domain + "/config").then().statusCode(400);
    }

    @Test
    void cognitoAuthenticationNeedsARoleThatTrustsTheServiceAndThatTheCallerPasses() {
        CognitoPools pools = pools();
        String trusted = role(serviceTrust("opensearchservice.amazonaws.com"));
        String untrusted = role(serviceTrust("ec2.amazonaws.com"));
        String user = uniqueName("os-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();

        create(ACCOUNT, pools.options(untrusted)).statusCode(400)
                .body(containsString("Amazon OpenSearch Service must be allowed to use the passed role"));
        create(ACCOUNT, pools.options("arn:aws:iam::" + ACCOUNT + ":role/absent")).statusCode(400)
                .body(containsString("Amazon OpenSearch Service must be allowed to use the passed role"));

        allow(user, ALL_BUT_PASSING);
        create(caller, pools.options(trusted)).statusCode(403);
        allow(user, ALL_BUT_PASSING + "," + pass(trusted, "ec2"));
        create(caller, pools.options(trusted)).statusCode(403);
        allow(user, ALL_BUT_PASSING + "," + pass(trusted, "es"));
        create(caller, pools.options(trusted)).statusCode(200);

        // An update passes the role it gives.
        String other = role(serviceTrust("opensearchservice.amazonaws.com"));
        String moved = "{\"CognitoOptions\": {\"RoleArn\": \"" + other + "\"}}";
        openSearch(caller).body(moved).post(DOMAINS + "/" + domain + "/config").then().statusCode(403);
        allow(user, ALL_BUT_PASSING + "," + pass(other, "es"));
        openSearch(caller).body(moved).post(DOMAINS + "/" + domain + "/config").then().statusCode(200)
                .body("DomainConfig.CognitoOptions.Options.RoleArn", equalTo(other));
    }

    @Test
    void theCallerOfAStackPassesTheRoleOfItsDomain() {
        CognitoPools pools = pools();
        String first = role(serviceTrust("opensearchservice.amazonaws.com"));
        String second = role(serviceTrust("opensearchservice.amazonaws.com"));
        String user = uniqueName("os-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        cleanup.register(() -> stack(ACCOUNT, "DeleteStack", null));

        allow(user, ALL_BUT_PASSING);
        stack(caller, "CreateStack", template(pools.options(first)));
        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(domain, STACKS).status());
        openSearch(ACCOUNT).get(DOMAINS + "/" + domain).then().statusCode(409);
        stack(ACCOUNT, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(domain, STACKS);

        allow(user, ALL_BUT_PASSING + "," + pass(first, "es"));
        stack(caller, "CreateStack", template(pools.options(first)));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(domain, STACKS).status());

        stack(caller, "UpdateStack", template(pools.options(second)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(domain, STACKS).status());
        openSearch(ACCOUNT).get(DOMAINS + "/" + domain).then().statusCode(200)
                .body("DomainStatus.CognitoOptions.RoleArn", equalTo(first));
    }

    /** A user pool with a domain and an identity pool, as the options of a domain name them. */
    private record CognitoPools(String userPool, String identityPool) {

        String options(String role) {
            return "\"CognitoOptions\": {\"Enabled\": true, \"UserPoolId\": \"" + userPool
                    + "\", \"IdentityPoolId\": \"" + identityPool + "\", \"RoleArn\": \"" + role + "\"}";
        }
    }

    private CognitoPools pools() {
        String userPools = "AWSCognitoIdentityProviderService.";
        String userPool = json(userPools + "CreateUserPool", "cognito-idp", "{\"PoolName\": \"" + domain + "\"}")
                .statusCode(200).extract().path("UserPool.Id");
        cleanup.register(() -> json(userPools + "DeleteUserPool", "cognito-idp",
                "{\"UserPoolId\": \"" + userPool + "\"}"));
        String userPoolDomain = "{\"UserPoolId\": \"" + userPool + "\", \"Domain\": \"" + domain + "\"}";
        json(userPools + "CreateUserPoolDomain", "cognito-idp", userPoolDomain).statusCode(200);
        cleanup.register(() -> json(userPools + "DeleteUserPoolDomain", "cognito-idp", userPoolDomain));
        String identityPool = json("AWSCognitoIdentityService.CreateIdentityPool", "cognito-identity",
                "{\"IdentityPoolName\": \"" + domain + "\", \"AllowUnauthenticatedIdentities\": false}")
                .statusCode(200).extract().path("IdentityPoolId");
        cleanup.register(() -> json("AWSCognitoIdentityService.DeleteIdentityPool", "cognito-identity",
                "{\"IdentityPoolId\": \"" + identityPool + "\"}"));
        return new CognitoPools(userPool, identityPool);
    }

    private String role(String trust) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("cognito-"), trust,
                policyOf("{\"Effect\": \"Allow\", \"Action\": \"cognito-idp:*\", \"Resource\": \"*\"}"));
    }

    private static void allow(String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "only", policyOf(statements));
    }

    private static String pass(String role, String service) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "%s.amazonaws.com"}}}"""
                .formatted(role, service);
    }

    private void refusedLogs(String logs) {
        create(ACCOUNT, logs).statusCode(400).body(containsString("does not grant sufficient permissions"));
    }

    private void logPolicy(String statement) {
        json("Logs_20140328.PutResourcePolicy", "logs", "{\"policyName\": \"" + domain + "\", \"policyDocument\": \""
                + policyOf(statement).replace("\"", "\\\"") + "\"}").statusCode(200);
        cleanup.register(() -> json("Logs_20140328.DeleteResourcePolicy", "logs",
                "{\"policyName\": \"" + domain + "\"}"));
    }

    private static String statement(String service, String actions, String resource, String condition) {
        return "{\"Effect\": \"Allow\", \"Principal\": {\"Service\": \"" + service + "\"}, \"Action\": [" + actions
                + "], \"Resource\": \"" + resource + "\"" + condition + "}";
    }

    private String logGroupArn() {
        return "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + logGroup;
    }

    private static String domainArn(String name) {
        return "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + name;
    }

    private String template(String members) {
        return "{\"Resources\": {\"Search\": {\"Type\": \"AWS::OpenSearchService::Domain\", \"Properties\": {"
                + "\"DomainName\": \"" + domain + "\", " + members + "}}}}";
    }

    private void stack(String accessKeyId, String action, String template) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "cloudformation"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", action)
                .formParam("StackName", domain);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.post("/").then().statusCode(200);
    }

    private ValidatableResponse create(String accessKeyId, String members) {
        return openSearch(accessKeyId).body("{\"DomainName\": \"" + domain + "\", " + members + "}").post(DOMAINS)
                .then();
    }

    private static RequestSpecification openSearch(String accessKeyId) {
        return given().header("Authorization", auth(accessKeyId, "es")).contentType("application/json");
    }

    private static ValidatableResponse json(String target, String service, String body) {
        return given().header("Authorization", auth(ACCOUNT, service)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
