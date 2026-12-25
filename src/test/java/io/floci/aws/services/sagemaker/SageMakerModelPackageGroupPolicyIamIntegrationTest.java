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
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A model package group's resource policy decides who may use the group, in its own account and from another. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SageMakerModelPackageGroupPolicyIamIntegrationTest {

    private static final String OWNER = "555566668145";
    private static final String OTHER = "555566668146";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String DESCRIBE = "sagemaker:DescribeModelPackageGroup";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String name = "models-" + run;
    private SageMakerClient owner;
    private String arn;

    @BeforeEach
    void createGroup() {
        owner = AwsTestClients.create(SageMakerClient.builder(), OWNER, REGION, endpoint);
        arn = owner.createModelPackageGroup(r -> r.modelPackageGroupName(name)).modelPackageGroupArn();
        cleanup.register(() -> owner.deleteModelPackageGroup(r -> r.modelPackageGroupName(name)));
    }

    @Test
    void anotherAccountReadsAGroupThatItsPolicySharesAlone() {
        SageMakerClient reader = user(OTHER, statement("Allow", "sagemaker:*", "*"));
        SageMakerClient without = user(OTHER, statement("Allow", "sagemaker:ListModelPackageGroups", "*"));
        refused(() -> describe(reader, arn));
        put("Allow", "arn:aws:iam::" + OTHER + ":root", DESCRIBE);
        assertEquals(arn, describe(reader, arn));
        refused(() -> describe(without, arn));
        refused(() -> reader.deleteModelPackageGroup(r -> r.modelPackageGroupName(arn)));
        owner.deleteModelPackageGroupPolicy(r -> r.modelPackageGroupName(name));
        refused(() -> describe(reader, arn));
    }

    @Test
    void aDenyInItsPolicyHoldsForTheOwnersUsersToo() {
        SageMakerClient reader = user(OWNER, statement("Allow", "sagemaker:*", "*"));
        SageMakerClient without = user(OWNER, statement("Allow", "sagemaker:ListModelPackageGroups", "*"));
        assertEquals(arn, describe(reader, name));
        refused(() -> describe(without, name));
        put("Deny", "*", DESCRIBE);
        refused(() -> describe(reader, name));
        refused(() -> describe(reader, arn));
    }

    private void put(String effect, String principal, String action) {
        owner.putModelPackageGroupPolicy(r -> r.modelPackageGroupName(name).resourcePolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},"Action":"%s",\
                "Resource":"%s"}]}""".formatted(effect, principal, action, arn)));
    }

    private SageMakerClient user(String account, String statement) {
        String user = "groups-" + UUID.randomUUID().toString().substring(0, 8);
        String iam = EnforcementFixtures.auth(account, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "groups",
                EnforcementFixtures.policyOf(statement));
        return AwsTestClients.create(SageMakerClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
    }

    private static String describe(SageMakerClient caller, String group) {
        return caller.describeModelPackageGroup(r -> r.modelPackageGroupName(group)).modelPackageGroupArn();
    }

    private static void refused(Executable call) {
        assertEquals("AccessDeniedException",
                assertThrows(SageMakerException.class, call).awsErrorDetails().errorCode());
    }
}
