package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.AuthMode;
import software.amazon.awssdk.services.sagemaker.model.DescribeTrainingJobResponse;
import software.amazon.awssdk.services.sagemaker.model.DomainDetails;
import software.amazon.awssdk.services.sagemaker.model.EndpointSummary;
import software.amazon.awssdk.services.sagemaker.model.ProductionVariantInstanceType;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.TrainingInputMode;
import software.amazon.awssdk.services.sagemaker.model.TrainingInstanceType;
import software.amazon.awssdk.services.sagemaker.model.TrainingJobStatus;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * SageMaker's API permissions reference lists what a request needs on the customer managed key it has a domain, an
 * endpoint or a training job encrypted with. With IAM enforcement on, whoever sends it, or the stack does so for,
 * needs that on the key, and one refused for it makes and changes nothing. A training job needs it of its role or its
 * caller once it starts, and fails without.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SageMakerKeyIamIntegrationTest {

    private static final String THROUGH_SAGEMAKER = "sagemaker.us-east-1.amazonaws.com";
    private static final String CREATE_GRANT = "kms:CreateGrant";
    private static final String DENIED = "Access denied to KMS Key";

    /** A request that names a key, itself or by an endpoint configuration, with what it needs on it. */
    enum Request {
        CREATE_DOMAIN(CREATE_GRANT, "kms:Decrypt", "kms:DescribeKey", "kms:GenerateDataKeyWithoutPlaintext"),
        CREATE_ENDPOINT(CREATE_GRANT), UPDATE_ENDPOINT(CREATE_GRANT);

        private final List<String> needed;

        Request(String... needed) {
            this.needed = List.of(needed);
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectMock
    SageMakerTrainingRunner trainer;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private final String user = uniqueName("encrypts");
    private final String name = uniqueName("keyed");
    private final String role = uniqueName("trains");
    private String accessKeyId;
    private String roleArn;
    private SageMakerClient root;
    private SageMakerClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        String iam = auth(account, "iam");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        accessKeyId = credentials.accessKeyId();
        roleArn = createRole(role, "sagemaker.amazonaws.com", statement("Allow", "s3:*", "*"));
        root = AwsTestClients.create(SageMakerClient.builder(), account, Region.US_EAST_1);
        caller = AwsTestClients.create(SageMakerClient.builder(), accessKeyId, credentials.secretAccessKey(),
                Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
    }

    @AfterEach
    void deleteWhatWasMade() {
        root.listEndpoints().endpoints().forEach(made ->
                root.deleteEndpoint(delete -> delete.endpointName(made.endpointName())));
        root.listDomains(all -> { }).domains().forEach(made ->
                root.deleteDomain(delete -> delete.domainId(made.domainId())));
        root.close();
        caller.close();
        kms.close();
    }

    // Catches: a volume encrypted for a caller who may not use the key, or one of the permissions not asked for.
    @ParameterizedTest
    @EnumSource
    void whoeverNamesAKeyNeedsWhatTheReferenceListsOnIt(Request request) {
        prepare(request, key);
        for (String missing : request.needed) {
            allow(statement("Allow", request.needed.stream().filter(action -> !action.equals(missing))
                    .toList(), key), statement("Allow", missing, key + "-other"));
            assertNotAllowed(request, missing);
        }
        allow(statement("Allow", request.needed, key));
        send(request, key);
        assertTrue(isMade(request));
    }

    // Catches: a condition on the service the key is used through not held against the requests, or one on what no
    // page says of them taken for one they meet.
    @ParameterizedTest
    @EnumSource
    void theKeyIsUsedThroughSageMakerInTheRegion(Request request) {
        prepare(request, key);
        for (String condition : List.of(equal("kms:ViaService", "sagemaker.us-west-2.amazonaws.com"),
                equal("kms:GranteePrincipal", "sagemaker.amazonaws.com"))) {
            allow(onlyWith(condition));
            assertNotAllowed(request, CREATE_GRANT);
        }
        allow(onlyWith(equal("kms:ViaService", THROUGH_SAGEMAKER)));
        send(request, key);
        assertTrue(isMade(request));
    }

    // Catches: a permission asked for where no key is named.
    @ParameterizedTest
    @EnumSource
    void aRequestWithoutAKeyNeedsNothingOfAwsKms(Request request) {
        prepare(request, null);
        allow();
        send(request, null);
        assertTrue(isMade(request));
    }

    // Catches: a key that isn't there, can't encrypt or is disabled taken for a caller allowed everything.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotBeUsedIsRefused(Request request) {
        allow(statement("Allow", "kms:*", "*"));
        String asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
        String disabled = kms.createKey().keyMetadata().arn();
        kms.disableKey(disable -> disable.keyId(disabled));
        for (String unusable : List.of("alias/none", asymmetric, disabled)) {
            prepare(request, unusable);
            assertEquals("ValidationException", refusal(() -> send(request, unusable)).awsErrorDetails().errorCode());
            assertFalse(isMade(request), unusable);
        }
    }

    // Catches: a training job run for a role and a caller of whom neither may use the key of its volume, or its caller
    // asked for a permission the role has.
    @Test
    void aTrainingJobNeedsThePermissionOfItsRoleOrItsCaller() {
        allow();
        assertStarts(null, roleArn);
        assertFails(DENIED, key, roleArn);
        allow(statement("Allow", CREATE_GRANT, key));
        assertStarts(key, roleArn);
        allow();
        allowRole(statement("Allow", CREATE_GRANT, key));
        assertStarts(key, roleArn);
        // SageMaker gets no credentials of a role that doesn't trust it.
        String untrusting = createRole(uniqueName("computes"), "lambda.amazonaws.com",
                statement("Allow", CREATE_GRANT, key));
        assertFails(DENIED, key, untrusting);
    }

    // Catches: SageMaker taken for what the role's request comes through, though it "calls CreateGrant directly with
    // the execution role, not through another AWS service", or the grant's operations not held against a policy.
    @Test
    void theGrantForAVolumeIsWhatTheGuideSaysOfIt() {
        String operations = "{\"ForAllValues:StringEquals\":{\"kms:GrantOperations\":[\"Encrypt\",\"Decrypt\","
                + "\"ReEncryptFrom\",\"ReEncryptTo\",\"GenerateDataKeyWithoutPlaintext\"%s]}}";
        allow();
        for (String refusing : List.of(equal("kms:ViaService", THROUGH_SAGEMAKER), operations.formatted(""),
                equal("kms:GranteePrincipal", "sagemaker.amazonaws.com"))) {
            allowRole(onlyWith(refusing));
            assertFails(DENIED, key, roleArn);
        }
        for (String met : List.of("{\"Null\":{\"kms:ViaService\":\"true\"}}",
                operations.formatted(",\"CreateGrant\""))) {
            allowRole(onlyWith(met));
            assertStarts(key, roleArn);
        }
        allowRole(statement("Allow", "s3:*", "*"));
        allow(onlyWith(equal("kms:ViaService", "sagemaker.us-west-2.amazonaws.com")));
        assertFails(DENIED, key, roleArn);
        allow(onlyWith(equal("kms:ViaService", THROUGH_SAGEMAKER)));
        assertStarts(key, roleArn);
    }

    // Catches: the role's request, which SageMaker sends with the role's own credentials, taken for one a service makes
    // for its caller, as the caller's own is.
    @Test
    void onlyTheCallersGrantIsMadeThroughAService() {
        List<String> throughAService = List.of("{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"}}",
                "{\"Bool\":{\"aws:ViaAWSService\":\"true\"}}",
                "{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"sagemaker.amazonaws.com\"}}");
        for (String condition : throughAService) {
            allow();
            allowRole(onlyWith(condition));
            assertFails(DENIED, key, roleArn);
            allow(onlyWith(condition));
            assertStarts(key, roleArn);
        }
    }

    // Catches: a training job run with a key that isn't there or can't be used, for a role and a caller allowed all.
    @Test
    void aTrainingJobFailsForAKeyThatCannotBeUsed() {
        allow(statement("Allow", "kms:*", "*"));
        allowRole(statement("Allow", "kms:*", "*"));
        assertFails("KMS Key not found", "00000000-0000-0000-0000-000000000000", roleArn);
        String asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
        assertFails("Unable to use KMS key " + asymmetric + ": You cannot generate a data key with an asymmetric CMK",
                asymmetric, roleArn);
        kms.disableKey(disable -> disable.keyId(key));
        assertFails("Unable to use KMS key " + key + ", please check KMS key state", key, roleArn);
        kms.scheduleKeyDeletion(delete -> delete.keyId(key).pendingWindowInDays(7));
        assertFails("Unable to use KMS key " + key + ", please check KMS key state", key, roleArn);
    }

    // Catches: the deprecated name of a domain's key taken without a check.
    @Test
    void aDomainsKeyByItsFormerNameNeedsTheSame() {
        allow();
        Executable create = () -> caller.createDomain(domain -> domain.domainName(name).authMode(AuthMode.IAM)
                .defaultUserSettings(settings -> settings.executionRole(roleArn)).homeEfsFileSystemKmsKeyId(key));
        assertDenied(CREATE_GRANT, refusal(create));
        assertFalse(isMade(Request.CREATE_DOMAIN));
    }

    // Catches: a stack that has a domain or an endpoint encrypted with a key its caller may not use.
    @Test
    void aStackNeedsThemOfItsCaller() {
        String stacks = auth(account, "cloudformation");
        prepare(Request.CREATE_ENDPOINT, key);
        allow();
        for (String made : List.of("""
                "AWS::SageMaker::Domain", "Properties": {"DomainName": "%1$s", "AuthMode": "IAM", "KmsKeyId": "%2$s",
                "DefaultUserSettings": {"ExecutionRole": "%3$s"}}""", """
                "AWS::SageMaker::Endpoint", "Properties": {"EndpointName": "%1$s", "EndpointConfigName": "%1$s"}""")) {
            createStack(made);
            assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
            String reason = CfnStackWaits.failedResourceReason(name, stacks);
            assertTrue(reason.contains(refused(CREATE_GRANT)), reason);
            assertFalse(isMade(Request.CREATE_DOMAIN) || isMade(Request.CREATE_ENDPOINT));
            CfnStackWaits.deleteStack(name, stacks);
        }
        allow(statement("Allow", Request.CREATE_DOMAIN.needed, key));
        createStack("""
                "AWS::SageMaker::Domain", "Properties": {"DomainName": "%1$s", "AuthMode": "IAM", "KmsKeyId": "%2$s",
                "DefaultUserSettings": {"ExecutionRole": "%3$s"}}""");
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        CfnStackWaits.deleteStack(name, stacks);
    }

    private void createStack(String resource) {
        EnforcementFixtures.query(RestAssured.port, auth(accessKeyId, "cloudformation"), "CreateStack", "StackName",
                name, "TemplateBody", "{\"Resources\": {\"Made\": {\"Type\": "
                        + resource.formatted(name, key, roleArn) + "}}}").statusCode(200);
    }

    /** Makes the endpoint configuration that gives {@code named}, null for none, and the endpoint an update changes. */
    private void prepare(Request request, String named) {
        if (request != Request.CREATE_ENDPOINT && request != Request.UPDATE_ENDPOINT) {
            return;
        }
        if (root.listModels(all -> all.nameContains(name)).models().isEmpty()) {
            root.createModel(create -> create.modelName(name).executionRoleArn(roleArn)
                    .primaryContainer(container -> container.image("registry.example/serves:1")));
        }
        root.listEndpointConfigs(all -> all.nameContains(name)).endpointConfigs().stream()
                .filter(made -> name.equals(made.endpointConfigName())).forEach(made ->
                        root.deleteEndpointConfig(delete -> delete.endpointConfigName(name)));
        configure(name, named);
        if (request == Request.UPDATE_ENDPOINT && root.listEndpoints().endpoints().isEmpty()) {
            configure(name + "-first", null);
            root.createEndpoint(create -> create.endpointName(name).endpointConfigName(name + "-first"));
        }
    }

    private void configure(String configuration, String named) {
        root.createEndpointConfig(create -> create.endpointConfigName(configuration).kmsKeyId(named)
                .productionVariants(variant -> variant.variantName("all").modelName(name).initialInstanceCount(1)
                        .instanceType(ProductionVariantInstanceType.ML_M5_LARGE)));
    }

    private void send(Request request, String named) {
        switch (request) {
            case CREATE_DOMAIN -> caller.createDomain(create -> create.domainName(name).authMode(AuthMode.IAM)
                    .defaultUserSettings(settings -> settings.executionRole(roleArn)).kmsKeyId(named));
            case CREATE_ENDPOINT -> caller.createEndpoint(create -> create.endpointName(name)
                    .endpointConfigName(name));
            case UPDATE_ENDPOINT -> caller.updateEndpoint(update -> update.endpointName(name)
                    .endpointConfigName(name));
        }
    }

    /** What the caller's new training job is described with, its volume encrypted with {@code named}, null for none. */
    private DescribeTrainingJobResponse train(String named, String executionRole) {
        String job = uniqueName("trained");
        caller.createTrainingJob(create -> create.trainingJobName(job).roleArn(executionRole)
                .algorithmSpecification(algorithm -> algorithm.trainingImage("registry.example/trains:1")
                        .trainingInputMode(TrainingInputMode.FILE))
                .outputDataConfig(output -> output.s3OutputPath("s3://" + name + "/out"))
                .stoppingCondition(stop -> stop.maxRuntimeInSeconds(60))
                .resourceConfig(volume -> volume.instanceType(TrainingInstanceType.ML_M5_LARGE).instanceCount(1)
                        .volumeSizeInGB(1).volumeKmsKeyId(named)));
        return root.describeTrainingJob(describe -> describe.trainingJobName(job));
    }

    private void assertStarts(String named, String executionRole) {
        DescribeTrainingJobResponse made = train(named, executionRole);
        assertEquals(TrainingJobStatus.IN_PROGRESS, made.trainingJobStatus(), made.failureReason());
        verify(trainer).runAsync(argThat(run -> made.trainingJobName().equals(run.trainingJobName)), any());
    }

    private void assertFails(String reason, String named, String executionRole) {
        DescribeTrainingJobResponse made = train(named, executionRole);
        assertEquals(TrainingJobStatus.FAILED, made.trainingJobStatus());
        assertEquals(reason, made.failureReason());
        verify(trainer, never()).runAsync(argThat(run -> made.trainingJobName().equals(run.trainingJobName)), any());
    }

    /** Whether {@code request} made or changed what it is for. */
    private boolean isMade(Request request) {
        return switch (request) {
            case CREATE_DOMAIN -> root.listDomains(all -> { }).domains().stream().map(DomainDetails::domainName)
                    .anyMatch(name::equals);
            case CREATE_ENDPOINT -> root.listEndpoints().endpoints().stream().map(EndpointSummary::endpointName)
                    .anyMatch(name::equals);
            case UPDATE_ENDPOINT -> name.equals(root.describeEndpoint(describe -> describe.endpointName(name))
                    .endpointConfigName());
        };
    }

    private void assertNotAllowed(Request request, String action) {
        assertDenied(action, refusal(() -> send(request, key)));
        assertFalse(isMade(request), request + " without " + action);
    }

    private void assertDenied(String action, SageMakerException refusal) {
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
        assertTrue(refusal.awsErrorDetails().errorMessage().contains(refused(action)), refusal.getMessage());
    }

    private String refused(String action) {
        return "user/" + user + " is not authorized to perform: " + action + " on resource: " + key;
    }

    private static SageMakerException refusal(Executable request) {
        return assertThrows(SageMakerException.class, request);
    }

    private static String equal(String conditionKey, String value) {
        return "{\"StringEquals\":{\"%s\":\"%s\"}}".formatted(conditionKey, value);
    }

    private static String onlyWith(String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\",\"Condition\":" + condition + "}";
    }

    private String createRole(String roleName, String trusted, String statement) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", roleName, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(trusted), policyOf(statement));
    }

    /** Gives the execution role {@code statement} alone. */
    private void allowRole(String statement) {
        EnforcementFixtures.query(RestAssured.port, auth(account, "iam"), "PutRolePolicy", "RoleName", role,
                "PolicyName", "p", "PolicyDocument", policyOf(statement)).statusCode(200);
    }

    /** Gives the user the permissions of SageMaker, its role and CloudFormation and {@code statements} alone. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("sagemaker:*", "iam:*", "ec2:*", "elasticfilesystem:*",
                "cloudformation:*"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
