package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackInstance;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.SecretListEntry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, a stack that has a database manage its password needs the permissions the database's own API
 * asks its caller for: of its execution role, or of whoever runs the operation when it has none. A refused resource
 * stores no secret.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationManagedPasswordIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String DATABASES = allowEach(List.of("rds:*", "redshift:*", "redshift-serverless:*"), "*");
    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + "," + DATABASES;
    private static final List<String> SECRET_ACTIONS = Stream.of("CreateSecret", "TagResource", "RotateSecret",
            "DescribeSecret", "UpdateSecret", "DeleteSecret", "GetRandomPassword")
            .map("secretsmanager:"::concat).toList();
    private static final List<String> KEY_ACTIONS = Stream.of("DescribeKey", "CreateGrant", "RetireGrant",
            "GenerateDataKey", "Decrypt").map("kms:"::concat).toList();
    private static final String STORE = allowEach(SECRET_ACTIONS, "*");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CLOUD_CONTROL_JSON = "application/x-amz-json-1.0";
    private static final String TRUST = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
             "Principal": {"Service": "cloudformation.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
            """;

    /** The resources that can have their password managed, as a template names them and the key of the secret. */
    enum Database {
        RDS_INSTANCE("""
                {"Type": "AWS::RDS::DBInstance", "Properties": {"DBInstanceIdentifier": "%s", "Engine": "postgres",
                 "DBInstanceClass": "db.t4g.small", "AllocatedStorage": "20", "MasterUsername": "dbadmin",
                 "ManageMasterUserPassword": true, "MasterUserSecret": {"KmsKeyId": {"Ref": "Key"}}}}"""),
        RDS_CLUSTER("""
                {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                 "Engine": "aurora-postgresql", "MasterUsername": "dbadmin",
                 "ManageMasterUserPassword": true, "MasterUserSecret": {"KmsKeyId": {"Ref": "Key"}}}}"""),
        REDSHIFT_CLUSTER("""
                {"Type": "AWS::Redshift::Cluster", "Properties": {"ClusterIdentifier": "%s", "NodeType": "dc2.large",
                 "ClusterType": "single-node", "DBName": "dev", "MasterUsername": "dbadmin",
                 "ManageMasterPassword": true, "MasterPasswordSecretKmsKeyId": {"Ref": "Key"}}}"""),
        SERVERLESS_NAMESPACE("""
                {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%s",
                 "AdminUsername": "dbadmin", "ManageAdminPassword": true,
                 "AdminPasswordSecretKmsKeyId": {"Ref": "Key"}}}""");

        private final String resource;

        Database(String resource) {
            this.resource = resource;
        }

        String template(String id) {
            return stack(resource.formatted(id));
        }

        /** The resource with the key itself, as Cloud Control is given it. */
        JsonNode resolved(String id, String key) {
            return MAPPER.readTree(resource.formatted(id).replace("{\"Ref\": \"Key\"}", "\"" + key + "\""));
        }
    }

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @Inject
    KmsService kms;

    @Inject
    CfnOperationCaller operationCaller;

    @Inject
    RdsService rds;

    @Inject
    RedshiftServerlessService serverless;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> stacks = new ArrayList<>();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private SecretsManagerClient secrets;
    private String user;
    private String accessKeyId;

    @BeforeEach
    void setUp() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new RedshiftContainerHandle("mock", "warehouse", "localhost", 5432));
        });
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> {
            when(mock.generatePassword()).thenReturn("Generated-1");
        });
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        accessKeyId = credentials.accessKeyId();
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        for (String stack : stacks) {
            CfnStackWaits.deleteStack(root, stack);
        }
        root.close();
        caller.close();
        secrets.close();
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void withoutAnExecutionRoleWhoCreatesTheStackNeedsThePermissions(Database database) {
        String key = key();
        String id = uniqueName("managed-");

        allow(STACKS, statement("Allow", "kms:*", "*"));
        assertRefused(create(caller, database, id, key, null), "secretsmanager:");
        for (String action : List.of("kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt")) {
            allow(STACKS, STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertRefused(create(caller, database, id, key, null), key);
        }
        assertTrue(storedSecrets(id).isEmpty());

        allow(STACKS, STORE, allowEach(KEY_ACTIONS, key));
        assertComplete(create(caller, database, id, key, null));
        assertEquals(List.of(key), keysOfSecrets(id));
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void withAnExecutionRoleTheRoleAloneNeedsThePermissions(Database database) {
        String key = key();
        String id = uniqueName("managed-");
        String refused = role(DATABASES);
        String allowed = role(DATABASES + "," + STORE + "," + allowEach(KEY_ACTIONS, key));

        allow(statement("Allow", "*", "*"));
        assertRefused(create(caller, database, id, key, refused), "secretsmanager:");
        assertTrue(storedSecrets(id).isEmpty());

        allow(STACKS, statement("Allow", "iam:PassRole", allowed));
        assertComplete(create(caller, database, id, key, allowed));
        assertEquals(List.of(key), keysOfSecrets(id));
    }

    @ParameterizedTest
    @EnumSource(names = {"RDS_CLUSTER", "SERVERLESS_NAMESPACE"})
    void movingTheSecretToAnotherKeyInAnUpdateNeedsThatKey(Database database) {
        String first = key();
        String second = key();
        String id = uniqueName("managed-");
        String stack = create(root, database, id, first, null);
        assertComplete(stack);

        allow(STACKS, STORE, statement("Allow", "kms:*", "*"), statement("Deny", "kms:CreateGrant", second));
        update(caller, stack, database.template(id), second, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons(stack).contains(second), reasons(stack));
        assertEquals(List.of(first), keysOfSecrets(id));

        allow(STACKS, STORE, allowEach(KEY_ACTIONS, second));
        update(caller, stack, database.template(id), second, "UPDATE_COMPLETE");
        assertEquals(List.of(second), keysOfSecrets(id));
    }

    @Test
    void aRollbackThatBringsAManagedPasswordBackNeedsThePermissionsToStoreItAgain() {
        String key = key();
        String id = uniqueName("managed-");
        String stack = create(root, Database.RDS_CLUSTER, id, key, null);
        assertComplete(stack);

        // The second database cannot be made, which rolls the first back to a managed password.
        String ownPassword = stack("""
                {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                 "Engine": "aurora-postgresql", "MasterUsername": "dbadmin",
                 "MasterUserPassword": "the-second-password"}}, "Other": %s""".formatted(id,
                Database.RDS_INSTANCE.resource.formatted(id + "-b")
                        .replace("\"Properties\"", "\"DependsOn\": \"Database\", \"Properties\"")));
        allow(STACKS);
        update(caller, stack, ownPassword, key, "UPDATE_ROLLBACK_FAILED");
        assertTrue(storedSecrets(id).isEmpty());

        root.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(key), keysOfSecrets(id));
    }

    /** The way to sign in that a failed update opened stays until someone who may change the cluster ends it. */
    @Test
    void aClusterIsSignedInToAsBeforeOnceWhoMayChangesItBack() {
        String id = uniqueName("signed-in-");
        String stack = uniqueName("signed-in-");
        root.createStack(request -> request.stackName(stack)
                .templateBody(cluster(id, "\"MasterUserPassword\": \"the-first-password\", "
                        + "\"EnableIAMDatabaseAuthentication\": false")));
        stacks.add(stack);
        assertComplete(stack);

        String failing = cluster(id, "\"ManageMasterUserPassword\": true, \"EnableIAMDatabaseAuthentication\": true, "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]").replace("\"Resources\": {",
                "\"Resources\": {\"Later\": {\"Type\": \"AWS::SNS::Topic\", \"DependsOn\": \"Database\"}, ");
        String untag = "rds:RemoveTagsFromResource";
        allow(STACKS, STORE, statement("Allow", "kms:*", "*"), statement("Deny", untag, "*"));
        caller.updateStack(request -> request.stackName(stack).templateBody(failing));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_FAILED");
        assertTrue(reasons(stack).contains(untag), reasons(stack));
        assertTrue(database(id).isIamDatabaseAuthenticationEnabled());
        assertNotNull(database(id).getMasterUserSecretArn());

        String modify = "rds:ModifyDBCluster";
        allow(STACKS, STORE, statement("Deny", modify, "*"));
        caller.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_FAILED");
        assertTrue(reasons(stack).contains("is not authorized to perform: " + modify), reasons(stack));
        assertTrue(database(id).isIamDatabaseAuthenticationEnabled());

        allow(STACKS);
        caller.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(database(id).isIamDatabaseAuthenticationEnabled());
        assertNull(database(id).getMasterUserSecretArn());
        assertEquals("the-first-password", database(id).getMasterPassword());
    }

    private DbCluster database(String id) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> rds.getDbCluster(id, REGION));
    }

    @ParameterizedTest
    @EnumSource(Database.class)
    void whoCreatesTheDatabaseThroughCloudControlNeedsThePermissions(Database database) {
        String key = key();
        String id = uniqueName("managed-");

        allow(STACKS, statement("Allow", "kms:*", "*"));
        assertRefusedByCloudControl(database, id, key, null);

        allow(STACKS, STORE, allowEach(KEY_ACTIONS, key));
        assertCreatedByCloudControl(database, id, key, null);
    }

    @Test
    void aRoleGivenToCloudControlAloneNeedsThePermissions() {
        String key = key();
        String id = uniqueName("managed-");
        String refused = role(DATABASES);
        String allowed = role(DATABASES + "," + STORE + "," + allowEach(KEY_ACTIONS, key));

        allow(statement("Allow", "*", "*"));
        assertRefusedByCloudControl(Database.RDS_CLUSTER, id, key, refused);
        String notAssumable = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                uniqueName("cfn-role-"), TRUST.replace("cloudformation", "lambda"), policyOf(STORE));
        JsonNode invalid = MAPPER.readTree(requestFromCloudControl(Database.RDS_CLUSTER, id, key, notAssumable).then()
                .statusCode(403).extract().asString());
        assertEquals("AccessDeniedException", invalid.path("__type").asString(), invalid::toString);
        assertTrue(storedSecrets(id).isEmpty());

        allow(STACKS, statement("Allow", "iam:PassRole", allowed));
        assertCreatedByCloudControl(Database.RDS_CLUSTER, id, key, allowed);
    }

    @Test
    void aStackSetInstanceNeedsThePermissionsOfTheExecutionRoleInItsAccount() {
        String id = uniqueName("managed-");
        String managed = cluster(id, "\"ManageMasterUserPassword\": true");
        String target = "868700000001";
        EnforcementFixtures.createStackSetAdministrationRole(cleanup, RestAssured.port, ACCOUNT);

        StackInstance withoutRole = deployInstance(target, managed);
        assertEquals("FAILED", withoutRole.stackInstanceStatus().detailedStatusAsString());
        assertTrue(withoutRole.statusReason().contains("AWSCloudFormationStackSetExecutionRole"),
                withoutRole.statusReason());

        executionRole(target, DATABASES);
        StackInstance ownPassword = deployInstance(target,
                cluster(uniqueName("own-"), "\"MasterUserPassword\": \"a-password-of-its-own\""));
        assertEquals("SUCCEEDED", ownPassword.stackInstanceStatus().detailedStatusAsString(),
                ownPassword::statusReason);
        StackInstance refused = deployInstance(target, managed);
        assertEquals("FAILED", refused.stackInstanceStatus().detailedStatusAsString());
        assertTrue(refused.statusReason().contains("AWSCloudFormationStackSetExecutionRole"), refused.statusReason());

        String permitted = "868700000002";
        executionRole(permitted, DATABASES + "," + STORE + "," + statement("Allow", "kms:*", "*"));
        StackInstance allowed = deployInstance(permitted, managed);
        assertEquals("SUCCEEDED", allowed.stackInstanceStatus().detailedStatusAsString(), allowed::statusReason);
    }

    @Test
    void aStackSetInstanceIsDeletedWithThePermissionsOfTheExecutionRoleInItsAccount() {
        String permitted = "868700000003";
        EnforcementFixtures.createStackSetAdministrationRole(cleanup, RestAssured.port, ACCOUNT);
        executionRole(permitted, DATABASES + "," + STORE + "," + statement("Allow", "kms:*", "*"));
        assertDeployedAndDeleted(permitted, namespace("\"ManageAdminPassword\": true"));

        // A password of one's own is in no secret, so the role needs nothing for one.
        executionRole("868700000004", DATABASES);
        assertDeployedAndDeleted("868700000004", namespace("\"AdminUserPassword\": \"Password-of-its-own-1\""));
    }

    @Test
    void anOperationThatNamesNoCallerIsRefusedRatherThanMadeAsTheAccountsRoot() {
        String id = uniqueName("managed-");
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            Caller unknown = operationCaller.caller(REGION);

            assertNamesNoCaller(assertThrows(AwsException.class, () -> serverless.createNamespace(id, "dbadmin", null,
                    null, null, null, List.of(), List.of(), Map.of(), true, null, REGION, unknown)));
            assertNamesNoCaller(assertThrows(AwsException.class, () -> rds.createDbCluster(id, "aurora-postgresql",
                    null, "dbadmin", null, null, false, null, null, null, false, REGION, null, null, null, true, null,
                    null, false, null, false, Map.of(), unknown)));
        });
        assertTrue(storedSecrets(id).isEmpty());
    }

    private static void assertNamesNoCaller(AwsException refused) {
        assertEquals("The request names no caller.", refused.getMessage());
        assertEquals(403, refused.getHttpStatus());
    }

    private Response requestFromCloudControl(Database database, String id, String key, String role) {
        JsonNode resource = database.resolved(id, key);
        return RestAssured.given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(CLOUD_CONTROL_JSON, TEXT)))
                .contentType(CLOUD_CONTROL_JSON)
                .header("X-Amz-Target", "CloudApiService.CreateResource")
                .header("Authorization", auth(accessKeyId, "cloudcontrolapi"))
                .body(MAPPER.createObjectNode().put("TypeName", resource.path("Type").asString())
                        .put("DesiredState", resource.path("Properties").toString()).put("RoleArn", role).toString())
                .post("/");
    }

    private JsonNode createWithCloudControl(Database database, String id, String key, String role) {
        String token = requestFromCloudControl(database, id, key, role).then().statusCode(200)
                .extract().path("ProgressEvent.RequestToken");
        return CloudControlWaits.awaitCreateProgress(token, CLOUD_CONTROL_JSON, auth(accessKeyId, "cloudcontrolapi"),
                Duration.ofSeconds(30));
    }

    private void assertRefusedByCloudControl(Database database, String id, String key, String role) {
        JsonNode refused = createWithCloudControl(database, id, key, role);
        assertEquals("FAILED", refused.path("OperationStatus").asString(), refused::toString);
        assertTrue(refused.path("StatusMessage").asString().contains("secretsmanager:"), refused::toString);
        assertTrue(storedSecrets(id).isEmpty());
    }

    private void assertCreatedByCloudControl(Database database, String id, String key, String role) {
        JsonNode created = createWithCloudControl(database, id, key, role);
        assertEquals("SUCCESS", created.path("OperationStatus").asString(), created::toString);
        assertEquals(List.of(key), keysOfSecrets(id));
    }

    private static String cluster(String id, String password) {
        return """
                {"Resources": {"Database": {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                 "Engine": "aurora-postgresql", "MasterUsername": "dbadmin", %s}}}}
                """.formatted(id, password);
    }

    private static String namespace(String password) {
        return """
                {"Resources": {"Database": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {
                 "NamespaceName": "%s", "AdminUsername": "dbadmin", %s}}}}
                """.formatted(uniqueName("managed-"), password);
    }

    private void assertDeployedAndDeleted(String target, String template) {
        StackInstance deployed = deployInstance(target, template);
        assertEquals("SUCCEEDED", deployed.stackInstanceStatus().detailedStatusAsString(), deployed::statusReason);
        // The ID is the name and a UUID.
        String stackSet = deployed.stackSetId().split(":")[0];
        root.deleteStackInstances(request -> request.stackSetName(stackSet).accounts(target).regions(REGION)
                .retainStacks(false));
        assertEquals(List.of(), root.listStackInstances(request -> request.stackSetName(stackSet)).summaries());
    }

    /** The execution role of the stack sets of this account in {@code target}. */
    private void executionRole(String target, String statements) {
        EnforcementFixtures.createRole(cleanup, RestAssured.port, target, "/", "AWSCloudFormationStackSetExecutionRole",
                """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                 "Principal": {"AWS": "arn:aws:iam::%s:root"}, "Action": "sts:AssumeRole"}]}
                """.formatted(ACCOUNT), policyOf(statements));
    }

    /** Deploys {@code template} into {@code target} as the one instance of a new stack set. */
    private StackInstance deployInstance(String target, String template) {
        String stackSet = uniqueName("managed-set-");
        root.createStackSet(request -> request.stackSetName(stackSet).templateBody(template));
        cleanup.register(() -> {
            try (CloudFormationClient admin = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                    Region.US_EAST_1)) {
                admin.deleteStackInstances(request -> request.stackSetName(stackSet).accounts(target).regions(REGION)
                        .retainStacks(false));
                admin.deleteStackSet(request -> request.stackSetName(stackSet));
            }
        });
        root.createStackInstances(request -> request.stackSetName(stackSet).accounts(target).regions(REGION));
        return root.describeStackInstance(request -> request.stackSetName(stackSet).stackInstanceAccount(target)
                .stackInstanceRegion(REGION)).stackInstance();
    }

    private static String stack(String database) {
        return """
                {"Parameters": {"Key": {"Type": "String"}}, "Resources": {"Database": %s}}
                """.formatted(database);
    }

    private String create(CloudFormationClient client, Database database, String id, String key, String role) {
        String stack = uniqueName("managed-password-");
        client.createStack(request -> request.stackName(stack).templateBody(database.template(id)).roleARN(role)
                .parameters(parameter -> parameter.parameterKey("Key").parameterValue(key)));
        stacks.add(stack);
        return stack;
    }

    private void update(CloudFormationClient client, String stack, String template, String key, String expected) {
        client.updateStack(request -> request.stackName(stack).templateBody(template)
                .parameters(parameter -> parameter.parameterKey("Key").parameterValue(key)));
        CfnStackWaits.awaitStatus(root, stack, expected);
    }

    private void assertComplete(String stack) {
        CfnStackWaits.awaitStatus(root, stack, "CREATE_COMPLETE");
    }

    private void assertRefused(String stack, String named) {
        CfnStackWaits.awaitStatus(root, stack, "ROLLBACK_COMPLETE");
        assertTrue(reasons(stack).contains(named), reasons(stack));
    }

    private String reasons(String stack) {
        return root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
    }

    private List<String> keysOfSecrets(String id) {
        return storedSecrets(id).stream().map(SecretListEntry::kmsKeyId).toList();
    }

    /** The secrets managed for the database {@code id}, those scheduled for deletion included. */
    private List<SecretListEntry> storedSecrets(String id) {
        return secrets.listSecretsPaginator(request -> request.includePlannedDeletion(true)).stream()
                .flatMap(page -> page.secretList().stream())
                .filter(secret -> secret.description() != null && secret.description().endsWith(" " + id)).toList();
    }

    private static String allowEach(List<String> actions, String resource) {
        return actions.stream().map(action -> statement("Allow", action,
                        action.endsWith("GetRandomPassword") ? "*" : resource)).collect(Collectors.joining(","));
    }

    /** Gives the user who runs the stacks {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(String.join(",", statements)));
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("cfn-role-"), TRUST,
                policyOf(statements));
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("managed", REGION).getArn());
    }
}
