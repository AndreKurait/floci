package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreResourcePolicyService;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.s3vectors.S3VectorsKeyAuthorizer;
import io.floci.aws.services.s3vectors.S3VectorsService;
import io.floci.aws.services.secretsmanager.ResourcePolicyValidator;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.changing;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.goingBack;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What the types of one resource policy have in common, on the policy of a secret held in memory. */
@ResourceLock(ParallelLocks.PORTS)
class ResourcePolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::SecretsManager::ResourcePolicy";
    private static final String REGION = "us-east-1";
    private static final String TEAM = "222222222222";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private SecretsManagerService secrets;
    private S3VectorsService vectors;
    private SqsService queues;
    private ResourcePolicyCfnProvisioner provisioner;
    private String arn;
    private final Set<String> absent = new HashSet<>();

    @BeforeEach
    void openSecrets() {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        storage = StorageFactories.open(config, "memory");
        RegionResolver regions = new RegionResolver(REGION, "000000000000");
        vectors = new S3VectorsService(storage, regions, mock(S3VectorsKeyAuthorizer.class));
        secrets = new SecretsManagerService(storage, config, regions, null,
                JacksonConfig.jsonMapper(), null);
        queues = SqsServiceFactory.createInMemory("http://localhost:4566", regions);
        provisioner = new ResourcePolicyCfnProvisioner(new CfnResourcePolicies(secrets, queues,
                mock(SnsService.class), mock(CloudWatchLogsService.class), mock(KinesisService.class),
                vectors, mock(EcrService.class), mock(BedrockService.class),
                mock(BedrockAgentCoreResourcePolicyService.class),
                CfnResourceAccesses.unchecked(), new ResourcePolicyValidator(principal -> !absent.contains(principal))));
        arn = secrets.createSecret("app", "value", null, null, null, List.of(), REGION).getArn();
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aSecretNamedByItsNameIsKnownByItsArn() {
        StackResource resource = created(props("app", document(TEAM), ""));

        assertEquals(arn, resource.getPhysicalId());
        assertEquals(arn, resource.getAttributes().get("Id"));
        assertEquals(document(TEAM), policy());

        provisioner.delete(resource, REGION);
        assertNull(policy());
        provisioner.delete(resource, REGION);
        provisioner.delete(TYPE, "gone", REGION);
    }

    /** The schema takes the document as text too. */
    @Test
    void aDocumentWrittenAsTextIsTheSamePolicy() {
        created(json("{\"SecretId\":\"app\",\"ResourcePolicy\":\"" + document(TEAM).replace("\"", "\\\"") + "\"}"));

        assertEquals(document(TEAM), policy());
    }

    @ParameterizedTest
    @CsvSource({"true,PublicPolicyException", "\"true\",PublicPolicyException", "\"yes\",ValidationError",
        "\"\",ValidationError"})
    void aPolicyForEveryoneIsRefusedWhereTheTemplateBlocksIt(String block, String code) {
        AwsException refused = assertThrows(AwsException.class, () -> created(
                props("app", document("*"), ",\"BlockPublicPolicy\":" + block)));

        assertEquals(code, refused.getErrorCode());
        assertNull(policy());
    }

    /** The earlier policy is put back as the earlier template did, which did not block it. */
    @Test
    void aRollbackPutsBackAPolicyForEveryoneTheEarlierTemplateAllowed() {
        JsonNode before = props("app", document("*"), ",\"BlockPublicPolicy\":false");
        StackResource resource = created(before);

        StackResource updated = provisionUpdate(provisioner, resource,
                props("app", document(TEAM), ",\"BlockPublicPolicy\":true"), standalone(arn, before));
        assertEquals(document(TEAM), policy());

        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(document("*"), policy());
    }

    /** A role that is gone since is no reason to leave the secret with the failed update's policy. */
    @Test
    void aPolicyForARoleThatDoesNotExistIsRefusedButPutBackByARollback() {
        String role = "arn:aws:iam::000000000000:role/reader";
        JsonNode before = props("app", document(role), "");
        absent.add(role);
        assertEquals("MalformedPolicyDocumentException",
                assertThrows(AwsException.class, () -> created(before)).getErrorCode());
        assertNull(policy());

        absent.clear();
        StackResource resource = created(before);
        StackResource updated = provisionUpdate(provisioner, resource, props("app", document(TEAM), ""),
                standalone(arn, before));
        absent.add(role);
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(document(role), policy());
    }

    @Test
    void aPolicyTakenOffOutsideTheStackIsPutAgainAndARollbackTakesItOff() {
        JsonNode before = props("app", document(TEAM), "");
        StackResource resource = created(before);
        secrets.deleteResourcePolicy(arn, REGION);

        StackResource updated = provisionUpdate(provisioner, resource, props("app", document("333333333333"), ""),
                standalone(arn, before));

        assertEquals(document("333333333333"), policy());
        assertTrue(provisioner.rollbackUpdate(updated));
        assertNull(policy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"SecretId\":\"app\"}", "{\"SecretId\":\"app\",\"ResourcePolicy\":\"no JSON\"}",
        "{\"SecretId\":\"app\",\"ResourcePolicy\":\"[]\"}", "{\"ResourcePolicy\":{}}"})
    void aMissingPropertyOrADocumentThatIsNoObjectIsRefused(String props) {
        AwsException refused = assertThrows(AwsException.class, () -> created(json(props)));

        assertEquals("ValidationError", refused.getErrorCode());
        assertNull(policy());
    }

    /** A stack from before the type was provisioned names a policy that was never put. */
    @Test
    void anUpdateOfAStubPutsThePolicyAndARollbackTakesItOff() {
        StackResource stub = ProvisionContexts.resource(TYPE, "Policy");
        stub.setPhysicalId("Policy-1a2b3c4d");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Policy");
        provisioner.delete(stub, REGION);

        JsonNode props = props("app", document(TEAM), "");
        StackResource updated = provisionUpdate(provisioner, stub, props, standalone("Policy-1a2b3c4d", props));

        assertEquals(arn, updated.getPhysicalId());
        assertEquals(document(TEAM), policy());
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals("Policy-1a2b3c4d", updated.getPhysicalId());
        assertNull(policy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"VectorBucketName\":\"vectors\"",
        "\"VectorBucketArn\":\"arn:aws:s3vectors:us-east-1:000000000000:bucket/vectors\""})
    void aVectorBucketNamedEitherWayIsKnownByItsArn(String bucket) {
        String bucketArn = vectors.createVectorBucket("vectors", null, REGION).getVectorBucketArn();

        StackResource resource = created("AWS::S3Vectors::VectorBucketPolicy",
                json("{" + bucket + ",\"Policy\":" + document(TEAM) + "}"));

        assertEquals(bucketArn, resource.getPhysicalId());
        assertEquals(document(TEAM), vectors.getVectorBucketPolicy("vectors", null, REGION));
        provisioner.delete(resource, REGION);
        assertNull(vectors.getVectorBucket("vectors", REGION).getPolicy());
        vectors.deleteVectorBucket("vectors", REGION);
        provisioner.delete(resource, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"VectorBucketName\":\"vectors\",\"VectorBucketArn\":"
            + "\"arn:aws:s3vectors:us-east-1:000000000000:bucket/other\","})
    void aVectorBucketNamedByNeitherOrBothIsRefused(String bucket) {
        vectors.createVectorBucket("vectors", null, REGION);

        AwsException refused = assertThrows(AwsException.class, () -> created("AWS::S3Vectors::VectorBucketPolicy",
                json("{" + bucket + "\"Policy\":" + document(TEAM) + "}")));

        assertEquals("ValidationError", refused.getErrorCode());
        assertNull(vectors.getVectorBucket("vectors", REGION).getPolicy());
    }

    /** The last stable state of a stack can have a policy from before SQS's limits were checked. */
    @Test
    void aStackThatGoesBackPutsBackAQueuePolicyThatIsNoLongerTaken() {
        String type = "AWS::SQS::QueueInlinePolicy";
        String queue = queues.createQueue("orders", null, REGION).getQueueUrl();
        JsonNode failed = queuePolicy(queue, 1);
        JsonNode stable = queuePolicy(queue, 21);
        StackResource resource = created(type, failed);

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource, stable, changing(type, queue, failed, stable)));
        provisioner.provision(resource, stable, goingBack(type, queue, failed, stable));

        assertEquals(stable.path("PolicyDocument"),
                json(queues.getQueueAttributes(queue, List.of("Policy"), REGION).get("Policy")));
    }

    private static JsonNode queuePolicy(String queue, int statements) {
        return json("{\"Queue\":\"" + queue + "\",\"PolicyDocument\":{\"Version\":\"2012-10-17\",\"Statement\":["
                + String.join(",", Collections.nCopies(statements, "{\"Effect\":\"Deny\",\"Principal\":\"*\","
                        + "\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}")) + "]}}");
    }

    private StackResource created(JsonNode props) {
        return created(TYPE, props);
    }

    private StackResource created(String type, JsonNode props) {
        StackResource resource = ProvisionContexts.resource(type, "Policy");
        provisioner.provision(resource, props, standalone(null, null));
        return resource;
    }

    private String policy() {
        return secrets.getResourcePolicy(arn, REGION).getResourcePolicy();
    }

    private static JsonNode props(String secret, String document, String more) {
        return json("{\"SecretId\":\"" + secret + "\",\"ResourcePolicy\":" + document + more + "}");
    }

    private static String document(String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":\"secretsmanager:GetSecretValue\",\"Resource\":\"*\"}]}";
    }
}
