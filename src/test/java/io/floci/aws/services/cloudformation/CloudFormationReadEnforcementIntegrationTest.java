package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, CloudFormation reads the {@code ssm-secure} reference a resource names, here the master
 * password of an RDS DB instance, as the stack's role, or as the caller of the stack operation without one. A StackSet
 * instance reads it in its target account as that account's {@code AWSCloudFormationStackSetExecutionRole}, never as
 * the administrator who asked for the deployment. The role needs {@code ssm:GetParameters} on the parameter and
 * {@code kms:Decrypt} on the key that encrypts it. Each request is signed as an account's root, which may do anything,
 * so a refusal is the role's own.
 */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class CloudFormationReadEnforcementIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(868600000000L);
    private static final String ADMINISTRATOR = "797979797979";
    private static final String OTHER_ADMINISTRATOR = "686868686868";
    private static final String REGION = "us-east-1";
    private static final String SSM_JSON = "application/x-amz-json-1.1";
    private static final String STACK_SET_ROLE = "AWSCloudFormationStackSetExecutionRole";

    private record Secret(String parameter, String keyArn) {
    }

    /** How a StackSet deployment into one account ended: its instance and its operation. */
    private record StackSetRun(String detailedStatus, String reason, String operationStatus) {
    }

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = Long.toString(System.nanoTime(), 36);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackRoleThatMayReadTheParameterAndDecryptItsKey_createsTheStack() {
        String account = account();
        Secret secret = secureParameter(account, "allowed");
        String role = stackRole(account, "allowed", true, secret.keyArn());

        String stack = createStack(account, "allowed", role, secret);

        assertEquals("CREATE_COMPLETE", awaitTerminal(account, stack));
    }

    /** What a grant of {@code ssm:GetParameters} alone does not cover: the key that encrypts the value. */
    @Test
    void aStackRoleThatMayNotDecryptTheSecureString_rollsTheStackBack() {
        String account = account();
        Secret secret = secureParameter(account, "no-decrypt");
        String role = stackRole(account, "no-decrypt", true, null);

        String stack = createStack(account, "no-decrypt", role, secret);

        assertEquals("ROLLBACK_COMPLETE", awaitTerminal(account, stack));
        String failure = CfnStackWaits.failedResourceReason(stack, auth(account, REGION, "cloudformation"));
        assertThat(failure, containsString("assumed-role/" + roleName("no-decrypt") + "/AWSCloudFormation"));
        assertThat(failure, containsString("kms:Decrypt"));
    }

    @Test
    void aStackRoleThatMayNotReadTheParameter_rollsTheStackBack() {
        String account = account();
        Secret secret = secureParameter(account, "no-read");
        String role = stackRole(account, "no-read", false, secret.keyArn());

        String stack = createStack(account, "no-read", role, secret);

        assertEquals("ROLLBACK_COMPLETE", awaitTerminal(account, stack));
        String failure = CfnStackWaits.failedResourceReason(stack, auth(account, REGION, "cloudformation"));
        assertThat(failure, containsString("assumed-role/" + roleName("no-read") + "/AWSCloudFormation"));
        assertThat(failure, containsString("ssm:GetParameters"));
    }

    /** Without a role the caller of the operation reads: here the account's root, which may read it. */
    @Test
    void aStackWithoutARoleReadsAsItsCaller() {
        String account = account();
        Secret secret = secureParameter(account, "caller");

        String stack = createStack(account, "caller", null, secret);

        assertEquals("CREATE_COMPLETE", awaitTerminal(account, stack));
    }

    @Test
    void aStackSetInstanceReadsInItsTargetAccountAsTheExecutionRoleThatMayDecrypt() {
        String target = account();
        Secret secret = secureParameter(target, "set-allowed");
        executionRole(target, ADMINISTRATOR, true, secret.keyArn());

        StackSetRun run = deployStackSetInstance(target, "set-allowed", secret);

        assertEquals("SUCCEEDED", run.detailedStatus());
        assertEquals("SUCCEEDED", run.operationStatus());
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleMayNotDecrypt_failsAsTheRoleAndNotAsTheAdministrator() {
        String target = account();
        Secret secret = secureParameter(target, "set-no-decrypt");
        executionRole(target, ADMINISTRATOR, true, null);

        StackSetRun run = deployStackSetInstance(target, "set-no-decrypt", secret);

        assertEquals("FAILED", run.detailedStatus());
        assertEquals("FAILED", run.operationStatus());
        assertThat(run.reason(), containsString("assumed-role/" + STACK_SET_ROLE + "/AWSCloudFormation"));
        assertThat(run.reason(), containsString("kms:Decrypt"));
    }

    @Test
    void aStackSetInstanceInAnAccountWithoutTheExecutionRole_failsAsTheAdministratorIsNoOneThere() {
        String target = account();
        Secret secret = secureParameter(target, "set-no-role");

        StackSetRun run = deployStackSetInstance(target, "set-no-role", secret);

        assertEquals("FAILED", run.detailedStatus());
        assertEquals("FAILED", run.operationStatus());
        assertThat(run.reason(), containsString(STACK_SET_ROLE));
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleDoesNotTrustTheAdministrator_failsAsTheAdministratorIsNoOneThere() {
        String target = account();
        Secret secret = secureParameter(target, "set-untrusted");
        executionRole(target, OTHER_ADMINISTRATOR, true, secret.keyArn());

        StackSetRun run = deployStackSetInstance(target, "set-untrusted", secret);

        assertEquals("FAILED", run.detailedStatus());
        assertEquals("FAILED", run.operationStatus());
        assertThat(run.reason(), containsString(STACK_SET_ROLE));
    }

    private static String account() {
        return Long.toString(ACCOUNTS.incrementAndGet());
    }

    private String name(String base) {
        return "cfn-read-" + base + "-" + suffix;
    }

    private String roleName(String base) {
        return name(base);
    }

    /** A SecureString of {@code account}, encrypted with a key of its own there. */
    private Secret secureParameter(String account, String base) {
        String keyArn = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(account, REGION, "kms"),
                "alias/" + name(base));
        String parameter = "/cfn-read/" + suffix + "/" + base;
        String authorization = auth(account, REGION, "ssm");
        given().port(baseUri.getPort()).header("Authorization", authorization)
                .header("X-Amz-Target", "AmazonSSM.PutParameter").contentType(SSM_JSON)
                .body("{\"Name\":\"" + parameter + "\",\"Value\":\"s3cret-from-ssm\",\"Type\":\"SecureString\","
                        + "\"KeyId\":\"" + keyArn + "\"}")
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> given().port(baseUri.getPort()).header("Authorization", authorization)
                .header("X-Amz-Target", "AmazonSSM.DeleteParameter").contentType(SSM_JSON)
                .body("{\"Name\":\"" + parameter + "\"}").when().post("/"));
        return new Secret(parameter, keyArn);
    }

    private static String trust(String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"sts:AssumeRole\"}]}";
    }

    /** What a role may do: manage databases, read parameters when {@code mayRead}, decrypt with {@code decryptKey}. */
    private static String rolePolicy(boolean mayRead, String decryptKey) {
        StringBuilder statements = new StringBuilder("{\"Effect\":\"Allow\",\"Action\":\"rds:*\",\"Resource\":\"*\"}");
        if (mayRead) {
            statements.append(",{\"Effect\":\"Allow\",\"Action\":\"ssm:GetParameters\",\"Resource\":\"*\"}");
        }
        if (decryptKey != null) {
            statements.append(",{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"")
                    .append(decryptKey).append("\"}");
        }
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** A role CloudFormation assumes for a stack of {@code account}. */
    private String stackRole(String account, String base, boolean mayRead, String decryptKey) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", roleName(base),
                trust("{\"Service\":\"cloudformation.amazonaws.com\"}"), rolePolicy(mayRead, decryptKey));
    }

    /** The self-managed StackSet execution role of {@code account}, which trusts the root of {@code administrator}. */
    private void executionRole(String account, String administrator, boolean mayRead, String decryptKey) {
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", STACK_SET_ROLE,
                trust("{\"AWS\":\"arn:aws:iam::" + administrator + ":root\"}"), rolePolicy(mayRead, decryptKey));
    }

    private static String databaseTemplate(String databaseId, String parameter) {
        return """
                {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "Properties": {
                  "DBInstanceIdentifier": "%s", "Engine": "postgres", "MasterUsername": "dbadmin",
                  "MasterUserPassword": "{{resolve:ssm-secure:%s}}", "DBName": "appdb",
                  "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20}}}}
                """.formatted(databaseId, parameter);
    }

    /** A stack of {@code account} holding a database whose password is the secret, made through {@code roleArn}. */
    private String createStack(String account, String base, String roleArn, Secret secret) {
        String stack = name(base);
        String authorization = auth(account, REGION, "cloudformation");
        cleanup.register(() -> CfnRequests.cfn("DeleteStack", stack).header("Authorization", authorization)
                .when().post("/"));
        RequestSpecification request = CfnRequests.cfn("CreateStack", stack).header("Authorization", authorization)
                .formParam("TemplateBody", databaseTemplate(name("db-" + base), secret.parameter()));
        if (roleArn != null) {
            request.formParam("RoleARN", roleArn);
        }
        request.when().post("/").then().statusCode(200);
        return stack;
    }

    private static String awaitTerminal(String account, String stack) {
        return CfnStackWaits.awaitTerminal(stack, auth(account, REGION, "cloudformation")).status();
    }

    /**
     * Deploys a stack set of the administrator account, whose template holds a database whose password is the secret,
     * into {@code target}, and reports how the instance and the operation ended.
     */
    private StackSetRun deployStackSetInstance(String target, String base, Secret secret) {
        String stackSet = name("set-" + base);
        EnforcementFixtures.createStackSetAdministrationRole(cleanup, baseUri.getPort(), ADMINISTRATOR);
        String authorization = auth(ADMINISTRATOR, REGION, "cloudformation");
        CfnRequests.cfn("CreateStackSet", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet)
                .formParam("TemplateBody", databaseTemplate(name("db-" + base), secret.parameter()))
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> CfnRequests.cfn("DeleteStackSet", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).when().post("/"));
        cleanup.register(() -> CfnRequests.cfn("DeleteStackInstances", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("Accounts.member.1", target)
                .formParam("Regions.member.1", REGION).formParam("RetainStacks", "false").when().post("/"));
        String operationId = CfnRequests.cfn("CreateStackInstances", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("Accounts.member.1", target)
                .formParam("Regions.member.1", REGION)
                .when().post("/").then().statusCode(200)
                .extract().path("CreateStackInstancesResponse.CreateStackInstancesResult.OperationId");
        XmlPath instance = CfnRequests.cfn("DescribeStackInstance", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("StackInstanceAccount", target)
                .formParam("StackInstanceRegion", REGION)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        XmlPath operation = CfnRequests.cfn("DescribeStackSetOperation", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("OperationId", operationId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return new StackSetRun(
                instance.getString("**.find { it.name() == 'DetailedStatus' }"),
                instance.getString("**.find { it.name() == 'StatusReason' }"),
                operation.getString("**.find { it.name() == 'Status' }"));
    }
}
