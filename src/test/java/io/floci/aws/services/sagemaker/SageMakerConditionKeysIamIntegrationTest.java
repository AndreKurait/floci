package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CreateTrainingJobRequest;
import software.amazon.awssdk.services.sagemaker.model.InstanceGroup;
import software.amazon.awssdk.services.sagemaker.model.ProductionVariant;
import software.amazon.awssdk.services.sagemaker.model.ProductionVariantInstanceType;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.TrainingInstanceType;
import software.amazon.awssdk.services.sagemaker.model.VpcConfig;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * SageMaker's condition keys hold what a request names in members of other names: the policies of the developer guide's
 * "Control creation of SageMaker AI resources with condition keys" allow the requests they describe alone. A request
 * let through is answered with a {@code ValidationException}, as it leaves out what the service needs next.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SageMakerConditionKeysIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String TRAIN = "sagemaker:CreateTrainingJob";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private String run;
    private String user;
    private SageMakerClient caller;

    @BeforeEach
    void createCaller() {
        run = UUID.randomUUID().toString().substring(0, 8);
        user = "sagemaker-keys-" + run;
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(SageMakerClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
    }

    @Test
    void aTrainingJobRunsOnTheInstanceTypesAllowedAlone() {
        allow(List.of(TRAIN), """
                {"ForAllValues:StringLike": {"sagemaker:InstanceTypes": ["ml.c5.*"]}}""");
        reaches(() -> train(job -> job.resourceConfig(r -> r.instanceType(TrainingInstanceType.ML_C5_XLARGE))));
        refused(() -> train(job -> job.resourceConfig(r -> r.instanceType(TrainingInstanceType.ML_P3_2_XLARGE))));
        // One group of a cluster of several types.
        refused(() -> train(job -> job.resourceConfig(r -> r.instanceGroups(
                group(TrainingInstanceType.ML_C5_XLARGE), group(TrainingInstanceType.ML_P3_2_XLARGE)))));
    }

    @Test
    void aTrainingJobIsMadeInTheSubnetsAndGroupsAllowedAlone() {
        allow(List.of(TRAIN), """
                {"ForAllValues:StringEquals": {"sagemaker:VpcSubnets": ["subnet-a1234"],
                                               "sagemaker:VpcSecurityGroupIds": ["sg-12345", "sg-67890"]},
                 "Null": {"sagemaker:VpcSubnets": "false", "sagemaker:VpcSecurityGroupIds": "false"}}""");
        reaches(() -> train(job -> job.vpcConfig(vpc("sg-67890", "subnet-a1234"))));
        refused(() -> train(job -> job.vpcConfig(vpc("sg-67890", "subnet-a1234", "subnet-b5678"))));
        refused(() -> train(job -> job.vpcConfig(vpc("sg-other", "subnet-a1234"))));
        refused(() -> train(job -> { }));
    }

    @Test
    void aTrainingJobOrAModelIsMadeInIsolationAlone() {
        allow(List.of(TRAIN, "sagemaker:CreateModel"), """
                {"Bool": {"sagemaker:NetworkIsolation": "true"}}""");
        reaches(() -> train(job -> job.enableNetworkIsolation(true)));
        refused(() -> train(job -> job.enableNetworkIsolation(false)));
        refused(() -> train(job -> { }));
        reaches(() -> caller.createModel(r -> r.modelName("isolated-" + run).enableNetworkIsolation(true)));
        refused(() -> caller.createModel(r -> r.modelName("open-" + run).enableNetworkIsolation(false)));
    }

    @Test
    void aTrainingJobsVolumeIsEncryptedWithTheKeyAllowedHoweverItIsNamed() {
        String kms = EnforcementFixtures.auth(ACCOUNT, REGION.id(), "kms");
        String alias = "alias/volumes-" + run;
        String key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), kms, alias);
        String other = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), kms, "alias/other-" + run);
        allow(List.of(TRAIN, "sagemaker:CreateEndpointConfig"), """
                {"ArnEquals": {"sagemaker:VolumeKmsKeyArn": "%s"}}""".formatted(key));
        for (String named : List.of(key, key.substring(key.lastIndexOf('/') + 1), alias)) {
            reaches(() -> train(job -> job.resourceConfig(r -> r.volumeKmsKeyId(named))));
        }
        refused(() -> train(job -> job.resourceConfig(r -> r.volumeKmsKeyId(other))));
        // The key of its output is not that of its volume.
        refused(() -> train(job -> job.outputDataConfig(r -> r.kmsKeyId(key))));
        reaches(() -> caller.createEndpointConfig(r -> r.endpointConfigName("keyed-" + run).kmsKeyId(alias)));
        refused(() -> caller.createEndpointConfig(r -> r.endpointConfigName("other-" + run).kmsKeyId(other)));
    }

    @Test
    void anEndpointConfigurationServesTheModelsAllowedAlone() {
        allow(List.of("sagemaker:CreateEndpointConfig"), """
                {"ArnLike": {"sagemaker:ModelArn": "arn:aws:sagemaker:%s:%s:model/approved-*"}}"""
                .formatted(REGION, ACCOUNT));
        reaches(() -> serve("approved-one", "approved-two"));
        refused(() -> serve("approved-one", "draft"));
        refused(() -> serve("draft", "approved-one"));
        refused(() -> caller.createEndpointConfig(r -> r.endpointConfigName("shadowed-" + run)
                .productionVariants(variant("approved-one")).shadowProductionVariants(variant("draft"))));
    }

    private void allow(List<String> actions, String condition) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "keys",
                EnforcementFixtures.policyOf("""
                        {"Effect": "Allow", "Action": ["%s"], "Resource": "*", "Condition": %s}"""
                        .formatted(String.join("\", \"", actions), condition)));
    }

    private void train(Consumer<CreateTrainingJobRequest.Builder> settings) {
        caller.createTrainingJob(CreateTrainingJobRequest.builder().trainingJobName("job-" + run)
                .applyMutation(settings).build());
    }

    private void serve(String... models) {
        caller.createEndpointConfig(r -> r.endpointConfigName("config-" + run)
                .productionVariants(Stream.of(models).map(SageMakerConditionKeysIamIntegrationTest::variant).toList()));
    }

    private static ProductionVariant variant(String model) {
        return ProductionVariant.builder().variantName(model).modelName(model)
                .instanceType(ProductionVariantInstanceType.ML_C5_LARGE).initialInstanceCount(1).build();
    }

    private static InstanceGroup group(TrainingInstanceType type) {
        return InstanceGroup.builder().instanceGroupName(type.toString()).instanceType(type).instanceCount(1).build();
    }

    private static VpcConfig vpc(String group, String... subnets) {
        return VpcConfig.builder().securityGroupIds(group).subnets(subnets).build();
    }

    private static void reaches(Executable call) {
        assertEquals("ValidationException", errorOf(call));
    }

    private static void refused(Executable call) {
        assertEquals("AccessDeniedException", errorOf(call));
    }

    private static String errorOf(Executable call) {
        return assertThrows(SageMakerException.class, call).awsErrorDetails().errorCode();
    }
}
