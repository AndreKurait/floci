package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.JsonNodeFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A VPC flow log is created, and its files are written, only where the policy of its S3 bucket lets log delivery write
 * them, which AWS adds to that policy for a creator who may change it (Amazon VPC user guide, "Amazon S3 bucket
 * permissions for flow logs").
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class FlowLogBucketPolicyIntegrationTest {

    private static final String ACCOUNT = "661100000618";
    private static final String BUCKET_OWNER = "661100000619";
    private static final String EC2 = auth(ACCOUNT, "ec2");
    private static final String REFUSED = "CreateFlowLogsResponse.unsuccessful.item.";
    private static final String CREATED = "CreateFlowLogsResponse.flowLogIdSet.item";
    private static final List<String> ADDED = List.of("AWSLogDeliveryAclCheck", "AWSLogDeliveryWrite");

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    FlowLogBucketAccess bucketAccess;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = EnforcementFixtures.uniqueName("flow-logs-");
    private int port;
    private String vpc;

    @BeforeEach
    void createVpc() {
        port = baseUri.getPort();
        vpc = query(port, EC2, "CreateVpc", "CidrBlock", "10.0.0.0/16").statusCode(200)
                .extract().xmlPath().getString("CreateVpcResponse.vpc.vpcId");
        cleanup.register(() -> query(port, EC2, "DeleteVpc", "VpcId", vpc).statusCode(200));
    }

    @Test
    void whatTheBucketsPolicyLacksIsAddedToItForWhoMayChangeIt() {
        createBucket(ACCOUNT);
        putPolicy(ACCOUNT, """
                {"Version":"2012-10-17","Statement":{"Sid":"Mine","Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}}"""
                .formatted(ACCOUNT, name));

        String first = create(EC2, "/team/").body(CREATED, startsWith("fl-")).extract().xmlPath().getString(CREATED);

        JsonPath policy = policy().then().statusCode(200).extract().jsonPath();
        assertEquals(List.of("Mine", ADDED.get(0), ADDED.get(1)), policy.getList("Statement.Sid"));
        assertEquals("arn:aws:s3:::" + name + "/team/AWSLogs/" + ACCOUNT + "/*",
                policy.getString("Statement[2].Resource"));
        assertEquals("bucket-owner-full-control",
                policy.getString("Statement[2].Condition.StringEquals.'s3:x-amz-acl'"));

        // Only one flow log at a time gives a VPC's traffic to a folder.
        query(port, EC2, "DeleteFlowLogs", "FlowLogId.1", first).statusCode(200);
        create(EC2, "/team/").body(CREATED, startsWith("fl-"));
        assertEquals(3, policy().jsonPath().getList("Statement").size());
        create(EC2, "").body(CREATED, startsWith("fl-"));
        assertEquals(4, policy().jsonPath().getList("Statement").size());
    }

    @Test
    void aCreatorWhoMayNotChangeThePolicyIsRefusedUntilItLetsTheFilesIn() {
        createBucket(ACCOUNT);
        String creator = user(statement("Allow", "ec2:*", "*"), statement("Allow", "logs:CreateLogDelivery", "*"),
                statement("Allow", "s3:GetBucketPolicy", "*"));

        assertRefused(create(creator, ""));
        policy().then().statusCode(404);

        allow("s3:PutBucketPolicy", "arn:aws:s3:::" + name);
        create(creator, "").body(CREATED, startsWith("fl-"));
        assertEquals(ADDED, policy().jsonPath().getList("Statement.Sid"));
    }

    @Test
    void aFlowLogIsCreatedAndDeletedOnlyByWhoMayHaveItsFilesDelivered() {
        createBucket(ACCOUNT);
        putPolicy(ACCOUNT, deliveryFrom(ACCOUNT));
        String creator = user(statement("Allow", "ec2:*", "*"));

        assertUnauthorized(request(creator, ""), "logs:CreateLogDelivery");
        assertNoFlowLog();
        String role = "arn:aws:iam::" + ACCOUNT + ":role/flow-logs-role";
        allow("iam:PassRole", role);
        String toLogs = query(port, creator, "CreateFlowLogs", "ResourceType", "VPC", "ResourceId.1", vpc,
                "TrafficType", "ALL", "LogGroupName", name, "DeliverLogsPermissionArn", role)
                .statusCode(200).extract().xmlPath().getString(CREATED);
        query(port, creator, "DeleteFlowLogs", "FlowLogId.1", toLogs).statusCode(200);

        allow("logs:CreateLogDelivery", "*");
        String id = create(creator, "").body(CREATED, startsWith("fl-")).extract().xmlPath().getString(CREATED);
        assertUnauthorized(query(port, creator, "DeleteFlowLogs", "FlowLogId.1", id), "logs:DeleteLogDelivery");
        query(port, EC2, "DescribeFlowLogs", "FlowLogId.1", id)
                .body("DescribeFlowLogsResponse.flowLogSet.item.flowLogId", equalTo(id));

        allow("logs:DeleteLogDelivery", "*");
        query(port, creator, "DeleteFlowLogs", "FlowLogId.1", id).statusCode(200);
        assertNoFlowLog();
    }

    @Test
    void noPolicyWithANotActionIsAddedTo() {
        createBucket(ACCOUNT);
        String held = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","NotAction":"s3:*",
                 "Resource":"arn:aws:s3:::%s/*"}]}""".formatted(name);
        putPolicy(ACCOUNT, held);

        assertRefused(create(EC2, ""));

        assertEquals(held, policy().asString());
    }

    @Test
    void anotherAccountsBucketTakesTheFilesOnlyOnceItsOwnerLetsThemIn() {
        createBucket(BUCKET_OWNER);
        assertRefused(create(EC2, ""));

        putPolicy(BUCKET_OWNER, deliveryFrom(BUCKET_OWNER));
        assertRefused(create(EC2, ""));

        putPolicy(BUCKET_OWNER, deliveryFrom(ACCOUNT));
        create(EC2, "").body(CREATED, startsWith("fl-"));
    }

    @Test
    void aBucketThatDoesNotExistIsNamed() {
        create(EC2, "").body(REFUSED + "error.code", equalTo("400"))
                .body(REFUSED + "error.message", equalTo("LogDestination: " + name + " does not exist"));
    }

    @Test
    void aFileIsWrittenOnlyWhileThePolicyLetsItIn() {
        createBucket(ACCOUNT);
        FlowLog log = flowLog();
        String key = FlowLogService.s3Folder(log) + "a.log.gz";
        byte[] file = "records".getBytes(StandardCharsets.UTF_8);

        assertEquals("AccessDenied",
                assertThrows(AwsException.class, () -> bucketAccess.write(log, key, file)).getErrorCode());
        s3(ACCOUNT).get("/" + name + "/" + key).then().statusCode(404);

        putPolicy(ACCOUNT, deliveryFrom(ACCOUNT));
        assertDoesNotThrow(() -> bucketAccess.write(log, key, file));
        s3(ACCOUNT).get("/" + name + "/" + key).then().statusCode(200);
    }

    /** S3 asks AWS KMS for the key as log delivery, which "Logs sent to Amazon S3" has the key's policy let use it. */
    @Test
    void aFileIsWrittenWithAKeyOnlyWhileTheKeysPolicyLetsLogDeliveryUseIt() {
        createBucket(ACCOUNT);
        putPolicy(ACCOUNT, deliveryFrom(ACCOUNT));
        String kms = auth(ACCOUNT, "kms");
        String kmsKey = EnforcementFixtures.createKmsKeyNamed(port, kms, "alias/" + name);
        encryptWith("<KMSMasterKeyID>" + kmsKey + "</KMSMasterKeyID>");
        FlowLog log = flowLog();
        String key = FlowLogService.s3Folder(log) + "a.log.gz";
        byte[] file = "records".getBytes(StandardCharsets.UTF_8);

        AwsException refused = assertThrows(AwsException.class, () -> bucketAccess.write(log, key, file));
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("delivery.logs.amazonaws.com")
                && refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());

        putKeyPolicy(kms, kmsKey, BUCKET_OWNER);
        assertThrows(AwsException.class, () -> bucketAccess.write(log, key, file));
        s3(ACCOUNT).get("/" + name + "/" + key).then().statusCode(404);

        putKeyPolicy(kms, kmsKey, ACCOUNT);
        assertDoesNotThrow(() -> bucketAccess.write(log, key, file));
        s3(ACCOUNT).get("/" + name + "/" + key).then().statusCode(200)
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKey));

        encryptWith("");
        assertThrows(AwsException.class, () -> bucketAccess.write(log, key + "2", file),
                "the policy of an AWS managed key lets in no service");
    }

    @Test
    void aStackChangesThePolicyAsWhoDeploysIt() {
        createBucket(ACCOUNT);
        String template = """
                {"Resources":{"Log":{"Type":"AWS::EC2::FlowLog","Properties":{"ResourceId":"%s","ResourceType":"VPC",
                 "TrafficType":"ALL","LogDestinationType":"s3","LogDestination":"arn:aws:s3:::%s"}}}}"""
                .formatted(vpc, name);
        String deployer = user(statement("Allow", "cloudformation:*", "*"), statement("Allow", "ec2:*", "*"),
                statement("Allow", "s3:GetBucketPolicy", "*")).replace("/ec2/", "/cloudformation/");
        String root = auth(ACCOUNT, "cloudformation");

        deploy(deployer, name, template);
        CfnStackWaits.awaitStatus(name, "ROLLBACK_COMPLETE", root);
        assertTrue(CfnStackWaits.failedResourceReason(name, root).contains("logs:CreateLogDelivery"));

        allow("logs:CreateLogDelivery", "*");
        deploy(deployer, name + "-2", template);
        CfnStackWaits.awaitStatus(name + "-2", "ROLLBACK_COMPLETE", root);
        assertTrue(CfnStackWaits.failedResourceReason(name + "-2", root)
                .contains("Access Denied for LogDestination"));

        allow("s3:PutBucketPolicy", "arn:aws:s3:::" + name);
        deploy(deployer, name + "-3", template);
        CfnStackWaits.awaitStatus(name + "-3", "CREATE_COMPLETE", root);
        assertEquals(ADDED, policy().jsonPath().getList("Statement.Sid"));

        query(port, deployer, "DeleteStack", "StackName", name + "-3").statusCode(200);
        CfnStackWaits.awaitStatus(name + "-3", "DELETE_FAILED", root);
        query(port, EC2, "DescribeFlowLogs", "Filter.1.Name", "resource-id", "Filter.1.Value.1", vpc)
                .body("DescribeFlowLogsResponse.flowLogSet.item.size()", equalTo(1));
        allow("logs:DeleteLogDelivery", "*");
        query(port, deployer, "DeleteStack", "StackName", name + "-3").statusCode(200);
        CfnStackWaits.awaitStackDeleted(name + "-3", root);
        assertNoFlowLog();
    }

    private FlowLog flowLog() {
        FlowLog log = new FlowLog();
        log.setAccountId(ACCOUNT);
        log.setRegion("us-east-1");
        log.setLogDestination("arn:aws:s3:::" + name);
        log.setBucketName(name);
        return log;
    }

    /** Has the bucket encrypt with SSE-KMS by default, with the key {@code key} names or else the AWS managed one. */
    private void encryptWith(String key) {
        s3(ACCOUNT).queryParam("encryption", "").body("<ServerSideEncryptionConfiguration><Rule>"
                        + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>aws:kms</SSEAlgorithm>" + key
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + name).then().statusCode(200);
    }

    /** Gives {@code key} the policy AWS documents for the logs of {@code account}, beside its own account's. */
    private void putKeyPolicy(String authorization, String key, String account) {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                  {"Effect":"Allow","Principal":{"Service":["delivery.logs.amazonaws.com"]},
                   "Action":["kms:Encrypt","kms:Decrypt","kms:ReEncrypt*","kms:GenerateDataKey*","kms:DescribeKey"],
                   "Resource":"*","Condition":{"StringEquals":{"aws:SourceAccount":["%2$s"]},
                                               "ArnLike":{"aws:SourceArn":["arn:aws:logs:us-east-1:%2$s:*"]}}}]}"""
                .formatted(ACCOUNT, account);
        given().port(port).header("Authorization", authorization).header("X-Amz-Target", "TrentService.PutKeyPolicy")
                .contentType("application/x-amz-json-1.1")
                .body(JsonNodeFactory.instance.objectNode().put("KeyId", key).put("PolicyName", "default")
                        .put("Policy", policy).toString().getBytes(StandardCharsets.UTF_8))
                .post("/").then().statusCode(200);
    }

    private void deploy(String authorization, String stack, String template) {
        query(port, authorization, "CreateStack", "StackName", stack, "TemplateBody", template).statusCode(200);
        cleanup.register(() -> CfnStackWaits.deleteStack(stack, auth(ACCOUNT, "cloudformation")));
    }

    /** Creates a flow log of the VPC whose files go to {@code folder} of the bucket. */
    private ValidatableResponse create(String authorization, String folder) {
        ValidatableResponse created = request(authorization, folder).statusCode(200);
        String id = created.extract().xmlPath().getString(CREATED);
        if (!id.isEmpty()) {
            // A case that deletes it itself leaves nothing to take away.
            cleanup.register(() -> {
                if (id.equals(query(port, EC2, "DescribeFlowLogs", "FlowLogId.1", id).statusCode(200).extract()
                        .xmlPath().getString("DescribeFlowLogsResponse.flowLogSet.item.flowLogId"))) {
                    query(port, EC2, "DeleteFlowLogs", "FlowLogId.1", id).statusCode(200);
                }
            });
        }
        return created;
    }

    private ValidatableResponse request(String authorization, String folder) {
        return query(port, authorization, "CreateFlowLogs", "ResourceType", "VPC", "ResourceId.1", vpc,
                "TrafficType", "ALL", "LogDestinationType", "s3", "LogDestination", "arn:aws:s3:::" + name + folder);
    }

    private static void assertUnauthorized(ValidatableResponse answer, String action) {
        answer.statusCode(403).body("Response.Errors.Error.Code", equalTo("UnauthorizedOperation"))
                .body("Response.Errors.Error.Message", containsString(action));
    }

    private void assertRefused(ValidatableResponse created) {
        created.body(REFUSED + "error.message", startsWith("Access Denied for LogDestination"))
                .body(REFUSED + "resourceId", equalTo(vpc)).body(CREATED + ".size()", equalTo(0));
        assertNoFlowLog();
    }

    private void assertNoFlowLog() {
        query(port, EC2, "DescribeFlowLogs", "Filter.1.Name", "resource-id", "Filter.1.Value.1", vpc)
                .body("DescribeFlowLogsResponse.flowLogSet.item.size()", equalTo(0));
    }

    /** A user with {@code statements}, as the header of a request to EC2 it signs. */
    private String user(String... statements) {
        String key = EnforcementFixtures.createUser(cleanup, port, auth(ACCOUNT, "iam"), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(port, auth(ACCOUNT, "iam"), name, "own",
                policyOf(String.join(",", statements)));
        return auth(key, "ec2");
    }

    /** Allows the user {@link #user} made {@code action} on {@code resource} too. */
    private void allow(String action, String resource) {
        EnforcementFixtures.putUserPolicy(port, auth(ACCOUNT, "iam"), name, action.replace(':', '-'),
                policyOf(statement("Allow", action, resource)));
    }

    private void createBucket(String account) {
        EnforcementFixtures.createBucket(cleanup, port, auth(account, "s3"), name);
    }

    private void putPolicy(String account, String policy) {
        s3(account).body(policy).put("/" + name + "?policy").then().statusCode(200);
    }

    private Response policy() {
        return s3(ACCOUNT).get("/" + name + "?policy");
    }

    private RequestSpecification s3(String account) {
        return given().port(port).header("Authorization", auth(account, "s3"));
    }

    /** The bucket policy AWS documents for the flow logs of {@code account}. */
    private String deliveryFrom(String account) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Sid":"AWSLogDeliveryWrite","Effect":"Allow","Principal":{"Service":"delivery.logs.amazonaws.com"},
                   "Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*",
                   "Condition":{"StringEquals":{"aws:SourceAccount":"%2$s","s3:x-amz-acl":"bucket-owner-full-control"},
                                "ArnLike":{"aws:SourceArn":"arn:aws:logs:us-east-1:%2$s:*"}}},
                  {"Sid":"AWSLogDeliveryAclCheck","Effect":"Allow",
                   "Principal":{"Service":"delivery.logs.amazonaws.com"},
                   "Action":"s3:GetBucketAcl","Resource":"arn:aws:s3:::%1$s",
                   "Condition":{"StringEquals":{"aws:SourceAccount":"%2$s"},
                                "ArnLike":{"aws:SourceArn":"arn:aws:logs:us-east-1:%2$s:*"}}}]}"""
                .formatted(name, account);
    }
}
