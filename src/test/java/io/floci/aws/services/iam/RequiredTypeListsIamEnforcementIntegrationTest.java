package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Arrays;
import java.util.UUID;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.oneOf;

/**
 * A list of everything of a type is checked on every resource of that type where the Service Authorization Reference
 * requires the type for its action, so a statement on {@code <type>/*} decides it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RequiredTypeListsIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000226";
    private static final String BEDROCK = "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":";
    private static final String AGENTCORE = "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":";

    enum Listing {
        GLUE_RULESETS("glue", "ListDataQualityRulesets", json("AWSGlue.ListDataQualityRulesets"),
                "arn:aws:glue:us-east-1:" + ACCOUNT + ":dataQualityRuleset/*"),
        SSO_APPLICATION_PROVIDERS("sso", "ListApplicationProviders",
                json("SWBExternalService.ListApplicationProviders"), "arn:aws:sso::aws:applicationProvider/*"),
        CONTROLS("controlcatalog", "ListControls",
                request -> request.contentType("application/json").body("{}").post("/list-controls"),
                "arn:aws:controlcatalog:::control/*"),
        INFERENCE_PROFILES("bedrock", "ListInferenceProfiles", request -> request.get("/inference-profiles"),
                BEDROCK + "application-inference-profile/*", BEDROCK + "inference-profile/*"),
        API_KEY_PROVIDERS("bedrock-agentcore", "ListApiKeyCredentialProviders",
                request -> request.contentType("application/json").body("{}")
                        .post("/identities/ListApiKeyCredentialProviders"),
                AGENTCORE + "token-vault/default/apikeycredentialprovider/*", AGENTCORE + "token-vault/default"),
        OAUTH2_PROVIDERS("bedrock-agentcore", "ListOauth2CredentialProviders",
                request -> request.contentType("application/json").body("{}")
                        .post("/identities/ListOauth2CredentialProviders"),
                AGENTCORE + "token-vault/default/oauth2credentialprovider/*", AGENTCORE + "token-vault/default"),
        WORKLOAD_IDENTITIES("bedrock-agentcore", "ListWorkloadIdentities",
                request -> request.contentType("application/json").body("{}")
                        .post("/identities/ListWorkloadIdentities"),
                AGENTCORE + "workload-identity-directory/default/workload-identity/*",
                AGENTCORE + "workload-identity-directory/default"),
        SERVERLESS_SNAPSHOTS("redshift-serverless", "ListSnapshots", json("RedshiftServerless.ListSnapshots"),
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":snapshot/*"),
        SERVERLESS_ENDPOINTS("redshift-serverless", "ListEndpointAccess",
                json("RedshiftServerless.ListEndpointAccess"),
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":managedvpcendpoint/*"),
        RESOLVER_CONFIGS("route53resolver", "ListResolverConfigs", json("Route53Resolver.ListResolverConfigs"),
                "arn:aws:route53resolver:us-east-1:" + ACCOUNT + ":resolver-config/*"),
        RESOLVER_DNSSEC_CONFIGS("route53resolver", "ListResolverDnssecConfigs",
                json("Route53Resolver.ListResolverDnssecConfigs"),
                "arn:aws:route53resolver:us-east-1:" + ACCOUNT + ":resolver-dnssec-config/*");

        private final String service;
        private final String action;
        private final Function<RequestSpecification, Response> call;
        private final String[] every;

        Listing(String service, String operation, Function<RequestSpecification, Response> call, String... every) {
            this.service = service;
            this.action = service + ":" + operation;
            this.call = call;
            this.every = every;
        }

        Response send(String accessKey) {
            return call.apply(given().header("Authorization", auth(accessKey, service)));
        }

        private static Function<RequestSpecification, Response> json(String target) {
            return request -> request.contentType("application/x-amz-json-1.1").header("X-Amz-Target", target)
                    .body("{}").post("/");
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @EnumSource
    void aGrantOnEveryResourceOfTheTypeListsThem(Listing listing) {
        listing.send(userWith(IamTestPolicies.allow("\"" + listing.action + "\"", listing.every)))
                .then().statusCode(200);
    }

    @ParameterizedTest
    @EnumSource
    void aGrantOnOneResourceOfTheTypeIsRefused(Listing listing) {
        String[] one = Arrays.stream(listing.every).map(every -> every.replace("*", "one")).toArray(String[]::new);
        assertRefusedOn(listing.every[0], listing,
                userWith(IamTestPolicies.allow("\"" + listing.action + "\"", one)));
    }

    @ParameterizedTest
    @EnumSource
    void aDenyOnEveryResourceOfATypeRefusesTheList(Listing listing) {
        for (String every : listing.every) {
            assertRefusedOn(every, listing, userWith(IamTestPolicies.allowAllBut(listing.action, every)));
        }
    }

    private static void assertRefusedOn(String resource, Listing listing, String accessKey) {
        listing.send(accessKey).then().statusCode(oneOf(400, 403))
                .body(containsString("is not authorized to perform: " + listing.action + " on resource: " + resource));
    }

    private String userWith(String policy) {
        String userName = "required-lists-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return credentials.accessKeyId();
    }
}
