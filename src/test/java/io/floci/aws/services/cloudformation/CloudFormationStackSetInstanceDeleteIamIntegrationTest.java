package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.SecretListEntry;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, deleting a StackSet instance whose Redshift Serverless namespace has a managed password
 * needs {@code secretsmanager:DeleteSecret} of the target account's {@code AWSCloudFormationStackSetExecutionRole}: the
 * instance's stack is deleted as that role, as it was created, and not as the administrator who asked. Each request is
 * signed as an account's root, which may do anything, so a refusal is the role's own.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationStackSetInstanceDeleteIamIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(757500000000L);
    private static final String ADMINISTRATOR = "787878787878";
    private static final String REGION = "us-east-1";
    private static final String STACK_SET_ROLE = "AWSCloudFormationStackSetExecutionRole";
    private static final List<String> STORE_ACTIONS = Stream.of("CreateSecret", "TagResource", "RotateSecret",
            "DescribeSecret", "UpdateSecret", "GetRandomPassword").map("secretsmanager:"::concat).toList();
    private static final List<String> KEY_ACTIONS = Stream.of("DescribeKey", "CreateGrant", "RetireGrant",
            "GenerateDataKey", "Decrypt").map("kms:"::concat).toList();
    private static final String DELETE_SECRET = "secretsmanager:DeleteSecret";

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private SecretsManagerClient secrets;
    private String target;
    private String namespace;
    private String stackSet;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new RedshiftContainerHandle("mock", "warehouse", "localhost", 5432));
        });
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> {
            when(mock.generatePassword()).thenReturn("Generated-1");
        });
        target = Long.toString(ACCOUNTS.incrementAndGet());
        namespace = "ns-" + suffix;
        stackSet = "set-" + suffix;
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), target, Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        secrets.close();
    }

    @Test
    void anInstanceWhoseExecutionRoleMayDeleteTheSecret_isDeletedWithItsNamespace() {
        deployInstance();
        assertEquals(1, liveSecrets().size());

        String operationStatus = deleteInstance();

        assertEquals("SUCCEEDED", operationStatus);
        assertFalse(instances().contains(target), instances());
        assertEquals(List.of(), liveSecrets());
    }

    @Test
    void anInstanceWhoseExecutionRoleMayNotDeleteTheSecret_isRefusedAsTheRoleAndNotAsTheAdministrator() {
        deployInstance();
        assertEquals(1, liveSecrets().size());
        grant(false);

        String operationStatus = deleteInstance();

        assertEquals("FAILED", operationStatus);
        String listing = instances();
        assertTrue(listing.contains(target), listing);
        assertTrue(listing.contains("<Status>INOPERABLE</Status>"), listing);
        assertEquals(1, liveSecrets().size());
        String events = stackEvents();
        assertTrue(events.contains("assumed-role/" + STACK_SET_ROLE), events);
        assertTrue(events.contains(DELETE_SECRET), events);
    }

    /**
     * Creates {@code stackSet} in the administrator account and deploys its one instance into {@code target}, whose
     * execution role may do all that a managed password asks for, DeleteSecret included.
     */
    private void deployInstance() {
        key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(target, REGION, "kms"),
                "alias/" + stackSet);
        EnforcementFixtures.createStackSetAdministrationRole(cleanup, baseUri.getPort(), ADMINISTRATOR);
        executionRole();
        String authorization = auth(ADMINISTRATOR, REGION, "cloudformation");
        CfnRequests.cfn("CreateStackSet", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("TemplateBody", template())
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> CfnRequests.cfn("DeleteStackSet", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).when().post("/"));
        // Runs before the stack set is deleted, and when a refusal left the instance behind, with the role let go.
        cleanup.register(() -> {
            grant(true);
            deleteInstance();
        });
        String operation = CfnRequests.cfn("CreateStackInstances", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("Accounts.member.1", target)
                .formParam("Regions.member.1", REGION)
                .when().post("/").then().statusCode(200).extract()
                .path("CreateStackInstancesResponse.CreateStackInstancesResult.OperationId");
        assertEquals("SUCCEEDED", operationStatus(operation));
    }

    private String deleteInstance() {
        String authorization = auth(ADMINISTRATOR, REGION, "cloudformation");
        String operation = CfnRequests.cfn("DeleteStackInstances", null).header("Authorization", authorization)
                .formParam("StackSetName", stackSet).formParam("Accounts.member.1", target)
                .formParam("Regions.member.1", REGION).formParam("RetainStacks", "false")
                .when().post("/").then().statusCode(200).extract()
                .path("DeleteStackInstancesResponse.DeleteStackInstancesResult.OperationId");
        return operationStatus(operation);
    }

    private String operationStatus(String operationId) {
        XmlPath operation = CfnRequests.cfn("DescribeStackSetOperation", null)
                .header("Authorization", auth(ADMINISTRATOR, REGION, "cloudformation"))
                .formParam("StackSetName", stackSet).formParam("OperationId", operationId)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        return operation.getString("**.find { it.name() == 'Status' }");
    }

    private String instances() {
        return CfnRequests.cfn("ListStackInstances", null)
                .header("Authorization", auth(ADMINISTRATOR, REGION, "cloudformation"))
                .formParam("StackSetName", stackSet).when().post("/").then().statusCode(200).extract().asString();
    }

    /** What the instance's stack reports, as the target account sees it. */
    private String stackEvents() {
        XmlPath instance = CfnRequests.cfn("DescribeStackInstance", null)
                .header("Authorization", auth(ADMINISTRATOR, REGION, "cloudformation"))
                .formParam("StackSetName", stackSet).formParam("StackInstanceAccount", target)
                .formParam("StackInstanceRegion", REGION)
                .when().post("/").then().statusCode(200).extract().xmlPath();
        String stackId = instance.getString("**.find { it.name() == 'StackId' }");
        assertNotNull(stackId);
        return CfnRequests.cfn("DescribeStackEvents", stackId).header("Authorization",
                        auth(target, REGION, "cloudformation"))
                .when().post("/").then().statusCode(200).extract().asString();
    }

    /** The managed passwords of the namespace that are not scheduled for deletion. */
    private List<String> liveSecrets() {
        return secrets.listSecretsPaginator(request -> request.includePlannedDeletion(true)).stream()
                .flatMap(page -> page.secretList().stream())
                .filter(secret -> secret.description() != null && secret.description().endsWith(" " + namespace))
                .filter(secret -> secret.deletedDate() == null)
                .map(SecretListEntry::name).toList();
    }

    private String template() {
        return """
                {"Resources": {"Database": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {
                  "NamespaceName": "%s", "AdminUsername": "dbadmin", "ManageAdminPassword": true,
                  "AdminPasswordSecretKmsKeyId": "%s"}}}}
                """.formatted(namespace, key);
    }

    /**
     * What the role may do: make and delete a namespace, manage a password under the key, and delete its secret when
     * {@code mayDelete}.
     */
    private String rolePolicy(boolean mayDelete) {
        String store = Stream.concat(STORE_ACTIONS.stream(), mayDelete ? Stream.of(DELETE_SECRET) : Stream.of())
                .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","));
        String keys = KEY_ACTIONS.stream().map(action -> statement("Allow", action, key))
                .collect(Collectors.joining(","));
        return policyOf(statement("Allow", "redshift-serverless:*", "*") + "," + store + "," + keys);
    }

    /** The self-managed execution role of {@code target}, which trusts the root of the administrator account. */
    private void executionRole() {
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::" + ADMINISTRATOR + ":root\"},\"Action\":\"sts:AssumeRole\"}]}";
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), target, "/", STACK_SET_ROLE, trust,
                rolePolicy(true));
    }

    /** Replaces what the execution role may do. */
    private void grant(boolean mayDeleteSecret) {
        EnforcementFixtures.query(baseUri.getPort(), auth(target, "iam"), "PutRolePolicy", "RoleName", STACK_SET_ROLE,
                "PolicyName", "p", "PolicyDocument", rolePolicy(mayDeleteSecret)).statusCode(200);
    }
}
