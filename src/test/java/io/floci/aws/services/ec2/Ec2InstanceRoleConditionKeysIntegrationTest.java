package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.time.Instant;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a request that an instance signs with its role's credentials says which instance it is, so a
 * policy of the role can let each instance at itself alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2InstanceRoleConditionKeysIntegrationTest {

    private static final String ACCOUNT = "246813579015";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
             "Principal":{"Service":"ec2.amazonaws.com","AWS":"arn:aws:iam::%s:root"}}]}""".formatted(ACCOUNT);
    /** Each instance at itself alone. Capitals do not count in the name of a key. */
    private static final String ITS_OWN = """
            {"Version":"2012-10-17","Statement":[
             {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"},
             {"Effect":"Allow","Action":"ec2:DescribeInstanceAttribute","Resource":"*",
              "Condition":{"StringEquals":{"aws:ResourceArn":"${ec2:SourceInstanceARN}"}}}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void anInstanceReadsItsOwnAttributesAndNoOthers() {
        String role = role(ITS_OWN);
        String own = launch();
        String other = launch();
        AwsSessionCredentials credentials = credentials(instance(own), role, RoleDelivery.IMDS_V2);

        assertEquals("t3.micro", instanceType(credentials, own));
        assertRefused(credentials, other);
    }

    /** A session's name is whatever its caller writes, and a role assumed with the credentials is another session. */
    @Test
    void noSessionOfAssumeRoleIsTakenForAnInstances() {
        String role = role(ITS_OWN);
        String own = launch();
        SignedSession named = EnforcementFixtures.assumeRoleForSigning(endpoint.getPort(), role, own);
        assertRefused(AwsSessionCredentials.create(named.accessKeyId(), named.secretAccessKey(), named.sessionToken()),
                own);

        AwsSessionCredentials instance = credentials(instance(own), role, RoleDelivery.IMDS_V2);
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), instance, Region.US_EAST_1, endpoint)) {
            Credentials chained = sts.assumeRole(r -> r.roleArn(role).roleSessionName(own)).credentials();
            assertRefused(AwsSessionCredentials.create(chained.accessKeyId(), chained.secretAccessKey(),
                    chained.sessionToken()), own);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"StringEquals": {"aws:Ec2InstanceSourceVpc": "vpc-keys"}}                  | IMDS_V2 | true
            {"StringEquals": {"aws:Ec2InstanceSourceVpc": "vpc-other"}}                 | IMDS_V2 | false
            {"IpAddress": {"aws:Ec2InstanceSourcePrivateIPv4": "10.20.30.0/24"}}        | IMDS_V2 | true
            {"IpAddress": {"aws:Ec2InstanceSourcePrivateIPv4": "10.20.31.0/24"}}        | IMDS_V2 | false
            {"NumericGreaterThanEquals": {"ec2:RoleDelivery": "2.0"}}                   | IMDS_V2 | true
            {"NumericGreaterThanEquals": {"ec2:RoleDelivery": "2.0"}}                   | IMDS_V1 | false
            {"ArnLike": {"ec2:SourceInstanceArn": "arn:aws:ec2:*:*:instance/i-*"}}      | IMDS_V1 | true
            {"Null": {"ec2:SourceInstanceArn": "true"}}                                 | IMDS_V2 | false
            """)
    void eachKeyDecides(String condition, RoleDelivery delivery, boolean allowed) {
        String role = role("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DescribeInstanceAttribute",
                 "Resource":"*","Condition":%s}]}""".formatted(condition));
        String id = launch();
        Instance instance = instance(id);
        instance.setVpcId("vpc-keys");
        instance.setPrivateIpAddress("10.20.30.40");
        AwsSessionCredentials credentials = credentials(instance, role, delivery);

        if (allowed) {
            assertEquals("t3.micro", instanceType(credentials, id));
        } else {
            assertRefused(credentials, id);
        }
    }

    private String role(String policy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", uniqueName("instance-keys"),
                TRUST, policy);
    }

    private String launch() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        String id = ec2.runInstances(r -> r.imageId("ami-0abcdef1234567890").instanceType(InstanceType.T3_MICRO)
                .minCount(1).maxCount(1)).instances().getFirst().instanceId();
        cleanup.register(() -> {
            ec2.terminateInstances(r -> r.instanceIds(id));
            ec2.close();
        });
        return id;
    }

    private static Instance instance(String id) {
        Instance instance = Ec2MetadataTestFixture.instance(id);
        instance.setOwnerId(ACCOUNT);
        instance.setRegion("us-east-1");
        return instance;
    }

    /** What the instance's metadata service hands out for its role. */
    private AwsSessionCredentials credentials(Instance instance, String roleArn, RoleDelivery delivery) {
        SessionCredential session = new Ec2InstanceCredentials(iam, null).issue(instance,
                iam.findRole(ACCOUNT, roleArn.substring(roleArn.lastIndexOf('/') + 1)).orElseThrow(), delivery,
                Instant.now());
        cleanup.register(() -> iam.unregisterSession(ACCOUNT, session.getAccessKeyId()));
        return AwsSessionCredentials.create(session.getAccessKeyId(), session.getSecretAccessKey(),
                session.getSessionToken());
    }

    private String instanceType(AwsSessionCredentials credentials, String id) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), credentials, Region.US_EAST_1, endpoint)) {
            return ec2.describeInstanceAttribute(r -> r.instanceId(id).attribute(InstanceAttributeName.INSTANCE_TYPE))
                    .instanceType().value();
        }
    }

    private void assertRefused(AwsSessionCredentials credentials, String id) {
        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> instanceType(credentials, id));
        assertEquals("UnauthorizedOperation", refused.awsErrorDetails().errorCode());
    }
}
