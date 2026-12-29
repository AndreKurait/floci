package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * IAM User Guide, "AWS JSON policy elements: Principal": a role's ARN in a resource-based policy "transforms to the
 * role's unique principal ID when you save the policy", so once the role is deleted "The policy no longer applies, even
 * if you recreate the role", and "the principal ID appears in resource-based policies because AWS can no longer map it
 * back to a valid ARN". The policies of SQS, SNS, KMS and S3 have cases of their own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourcePolicyPrincipalIdsIntegrationTest {

    private static final String ACCOUNT = "454545454545";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/%s";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/%s/sx";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** Who makes a request: the account itself, or a role session. */
    private record Caller(int port, String accessKeyId, String sessionToken) {

        RequestSpecification signed(String service) {
            RequestSpecification request = given().port(port).header("Authorization", auth(accessKeyId, service));
            return sessionToken == null ? request : request.header("X-Amz-Security-Token", sessionToken);
        }

        /** A request of a JSON protocol, whose {@code body} is written with single quotes. */
        Response json(String service, String target, String body) {
            return signed(service).header("X-Amz-Target", target).contentType("application/x-amz-json-1.1")
                    .body(body.replace('\'', '"')).when().post("/");
        }
    }

    /** A kind of resource that has a policy, with one request a policy grants on it. */
    private enum Guarded {
        SECRET {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(owner.json("secretsmanager", "secretsmanager.CreateSecret",
                        "{'Name':'%s','SecretString':'v'}".formatted(name))).path("ARN");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "secretsmanager:GetSecretValue", "*"));
                done(owner.json("secretsmanager", "secretsmanager.PutResourcePolicy",
                        "{'SecretId':'%s','ResourcePolicy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.json("secretsmanager", "secretsmanager.GetResourcePolicy",
                        "{'SecretId':'%s'}".formatted(arn))).path("ResourcePolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.json("secretsmanager", "secretsmanager.GetSecretValue",
                        "{'SecretId':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.json("secretsmanager", "secretsmanager.DeleteSecret",
                        "{'SecretId':'%s','ForceDeleteWithoutRecovery':true}".formatted(arn)));
            }
        },
        FUNCTION {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                String role = EnforcementFixtures.createLambdaRole(cleanup, owner.port(), owner.accessKeyId());
                return done(owner.signed("lambda").contentType("application/json").body("""
                        {"FunctionName":"%s","Runtime":"nodejs22.x","Handler":"index.handler","Role":"%s",
                         "Code":{"ZipFile":"%s"}}""".formatted(name, role,
                        LambdaCodeFixtures.nodeJsZipBase64(LambdaFunctionFixtures.OK_HANDLER)))
                        .when().post("/2015-03-31/functions")).path("FunctionArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                owner.signed("lambda").when().delete("/2015-03-31/functions/{function}/policy/read", arn);
                done(owner.signed("lambda").contentType("application/json").body("""
                        {"StatementId":"read","Action":"lambda:GetFunctionConfiguration","Principal":"%s"}"""
                        .formatted(principal)).when().post("/2015-03-31/functions/{function}/policy", arn));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.signed("lambda").when().get("/2015-03-31/functions/{function}/policy", arn))
                        .path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.signed("lambda").when()
                        .get("/2015-03-31/functions/{function}/configuration", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.signed("lambda").when().delete("/2015-03-31/functions/{function}", arn));
            }
        };

        /**
         * Creates the resource, with no policy of its own, and returns its ARN. {@code cleanup} takes what the resource
         * needs beside itself.
         */
        abstract String create(Caller owner, String name, PartitionCleanup cleanup);

        /** Gives the resource a policy whose one statement allows {@code principal} the request {@link #use} makes. */
        abstract void grant(Caller owner, String arn, String principal);

        abstract String policy(Caller owner, String arn);

        abstract Response use(Caller caller, String arn);

        abstract void delete(Caller owner, String arn);

        private static Response done(Response response) {
            assertEquals(2, response.statusCode() / 100, response.asString());
            return response;
        }

        private static String granting(String principal, String action, String resource) {
            return """
                    {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s","Resource":"%s"}"""
                    .formatted(principal, action, resource);
        }

        /** A policy as a JSON text, for a body that {@link Caller#json} writes. */
        private static String quoted(String policy) {
            return JacksonConfig.jsonMapper().writeValueAsString(policy);
        }
    }

    @ParameterizedTest
    @EnumSource(Guarded.class)
    void aRoleMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore(Guarded guarded) {
        assertBoundToTheRoleOfBefore(guarded, ROLE, "");
    }

    @ParameterizedTest
    @EnumSource(Guarded.class)
    void aSessionOfARoleMadeAgainIsNotGrantedWhatThePolicyGrantedTheOneBefore(Guarded guarded) {
        assertBoundToTheRoleOfBefore(guarded, SESSION, ":sx");
    }

    private void assertBoundToTheRoleOfBefore(Guarded guarded, String principalForm, String session) {
        Caller owner = owner();
        String name = EnforcementFixtures.uniqueName("kept-");
        String principal = principalForm.formatted(name);
        String arn = guarded.create(owner, name, cleanup);
        cleanup.register(() -> guarded.delete(owner, arn));
        Caller before = roleSession(name);
        String id = roleId(name);
        guarded.grant(owner, arn, principal);
        assertEquals(200, guarded.use(before, arn).statusCode());
        assertEquals(principal, principal(guarded, owner, arn));

        EnforcementFixtures.removeRole(baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        assertEquals(id + session, principal(guarded, owner, arn));
        Caller again = roleSession(name);

        assertNotEquals(200, guarded.use(again, arn).statusCode());
        assertEquals(id + session, principal(guarded, owner, arn));
        guarded.grant(owner, arn, principal);
        assertEquals(200, guarded.use(again, arn).statusCode());
    }

    /** The policy a stack's rollback puts back is the one that was shown, which names the role of before. */
    @Test
    void aStacksRollbackPutsBackAPolicyThatNamesTheRoleOfBefore() {
        Caller owner = owner();
        String name = EnforcementFixtures.uniqueName("kept-");
        String arn = Guarded.SECRET.create(owner, name, cleanup);
        cleanup.register(() -> Guarded.SECRET.delete(owner, arn));
        roleSession(name);
        String id = roleId(name);
        String authorization = auth(ACCOUNT, "cloudformation");
        CfnRequests.deploy("CreateStack", name, stack(arn, ROLE.formatted(name), ""), authorization, "CREATE_COMPLETE");
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), authorization, "DeleteStack",
                "StackName", name).statusCode(200));
        EnforcementFixtures.removeRole(baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        Caller again = roleSession(name);

        CfnRequests.deploy("UpdateStack", name, stack(arn, ACCOUNT, """
                ,"Fails":{"Type":"AWS::SecretsManager::Secret","DependsOn":"Policy","Properties":{
                  "SecretString":"x","GenerateSecretString":{"PasswordLength":8}}}"""), authorization,
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(id, principal(Guarded.SECRET, owner, arn));
        assertNotEquals(200, Guarded.SECRET.use(again, arn).statusCode());
    }

    private static String stack(String secret, String principal, String more) {
        return """
                {"Resources":{"Policy":{"Type":"AWS::SecretsManager::ResourcePolicy","Properties":{"SecretId":"%s",
                  "ResourcePolicy":%s}}%s}}""".formatted(secret, EnforcementFixtures.policyOf(
                Guarded.granting(principal, "secretsmanager:GetSecretValue", "*")), more);
    }

    private Caller owner() {
        return new Caller(baseUri.getPort(), ACCOUNT, null);
    }

    /** A session named {@code sx} of a new role {@code name}, whose own policy allows none of the requests. */
    private Caller roleSession(String name) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name,
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:GetCallerIdentity", "*")));
        Session session = EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, roleArn);
        return new Caller(baseUri.getPort(), session.accessKeyId(), session.sessionToken());
    }

    private String roleId(String name) {
        return EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "GetRole", "RoleName", name)
                .statusCode(200).extract().xmlPath().getString("GetRoleResponse.GetRoleResult.Role.RoleId");
    }

    private static String principal(Guarded guarded, Caller owner, String arn) {
        return JsonPath.from(guarded.policy(owner, arn)).getString("Statement[0].Principal.AWS");
    }
}
