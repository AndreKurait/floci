package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * With IAM enforcement on, an instance gets a session of its profile's role only when that role's trust policy lets EC2
 * assume it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2InstanceRoleTrustIntegrationTest {

    private static final String ACCOUNT = "246813579013";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String ROLES = "/latest/meta-data/iam/security-credentials/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamService iam;
    @Inject
    ServiceRoleAuthorizer roles;
    @Inject
    Ec2MetadataServer server;

    private final String name = "instance-trust-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void theCredentialsDocumentSaysThatEc2MayNotAssumeTheRole() throws Exception {
        Instance instance = instance("us-east-1", trust("lambda.amazonaws.com", ""));
        try (Ec2MetadataTestFixture imds = new Ec2MetadataTestFixture()) {
            imds.start(iam, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), instance);
            imds.server().roles(roles);
            String token = imds.putToken("60").body();
            for (String sent : new String[] {null, token}) {
                assertEquals(name, imds.get(ROLES, sent).body());
                JsonObject refused = credentials(imds, sent);
                assertEquals(Set.of("Code", "Message", "LastUpdated"), refused.fieldNames());
                assertEquals("AssumeRoleUnauthorizedAccess", refused.getString("Code"));
            }

            trustFromNowOn("us-east-1", trust("ec2.amazonaws.com", ""));
            JsonObject session = credentials(imds, token);
            assertEquals("Success", session.getString("Code"));
            assertEquals(Optional.of("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + name + "/" + INSTANCE),
                    iam.resolveCallerArn(session.getString("AccessKeyId")));

            trustFromNowOn("us-east-1", trust("lambda.amazonaws.com", ""));
            assertEquals(session, credentials(imds, token));
            assertEquals("AssumeRoleUnauthorizedAccess", credentials(imds, null).getString("Code"));
        }
    }

    /** Asked of the server Floci itself runs, which listens nowhere here. */
    @ParameterizedTest
    @CsvSource({
            "us-east-1, ec2.amazonaws.com, '', true",
            "us-east-1, lambda.amazonaws.com, '', false",
            "cn-north-1, ec2.amazonaws.com.cn, '', true",
            "cn-north-1, ec2.amazonaws.com, '', true",
            "cn-north-1, lambda.amazonaws.com.cn, '', false",
            "us-east-1, ec2.amazonaws.com, i-0123456789abcdef0, true",
            "us-east-1, ec2.amazonaws.com, i-0fedcba9876543210, false"})
    void theRolesTrustPolicyDecides(String region, String principal, String onlyInstance, boolean handedOut) {
        String condition = onlyInstance.isEmpty() ? "" : """
                ,"Condition":{"ArnEquals":{"aws:SourceArn":"arn:aws:ec2:%s:%s:instance/%s"}}
                """.formatted(region, ACCOUNT, onlyInstance);
        Instance instance = instance(region, trust(principal, condition));
        server.registerContainer("203.0.113.77", INSTANCE, instance);
        cleanup.register(() -> server.unregisterInstance(instance));

        MetadataHosts.Answer answer = server.roleCredentials(instance, name, RoleDelivery.IMDS_V2).orElseThrow();

        assertEquals(handedOut, answer.credentials() != null);
        assertEquals(handedOut ? null : "ec2.amazonaws.com", answer.refusedService());
    }

    private JsonObject credentials(Ec2MetadataTestFixture imds, String token) throws Exception {
        HttpResponse<String> response = imds.get(ROLES + name, token);
        assertEquals(200, response.statusCode());
        return new JsonObject(response.body());
    }

    /** An instance whose profile holds a new role with the trust policy {@code trust}. */
    private Instance instance(String region, String trust) {
        RequestScopes.runAs(ACCOUNT, region, () -> {
            iam.createRole(name, "/", trust, null, 3600, null);
            iam.createInstanceProfile(name, "/");
            iam.addRoleToInstanceProfile(name, name);
        });
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, region, () -> {
            iam.removeRoleFromInstanceProfile(name, name);
            iam.deleteInstanceProfile(name);
            iam.deleteRole(name);
        }));
        Instance instance = Ec2MetadataTestFixture.instance(INSTANCE);
        instance.setOwnerId(ACCOUNT);
        instance.setRegion(region);
        instance.setIamInstanceProfileArn("arn:" + AwsRegions.partitionFor(region) + ":iam::" + ACCOUNT
                + ":instance-profile/" + name);
        return instance;
    }

    private void trustFromNowOn(String region, String trust) {
        RequestScopes.runAs(ACCOUNT, region, () -> iam.updateAssumeRolePolicy(name, trust));
    }

    private static String trust(String principal, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole"%s}]}
                """.formatted(principal, condition);
    }
}
