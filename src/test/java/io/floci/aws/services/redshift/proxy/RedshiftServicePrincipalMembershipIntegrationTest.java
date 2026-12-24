package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ServicePrincipalMembershipsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a {@code COPY} may read where the bucket's policy names a service principal, for an account that is its member. */
@QuarkusTest
@TestProfile(ServicePrincipalMembershipsProfile.class)
class RedshiftServicePrincipalMembershipIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    S3Service s3;
    @Inject
    IamService iam;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    // Catches: a COPY refused although S3 lets the same role read the object, as its account counts as the service, and
    // one that reads what a Deny of the service keeps from its members.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "246813579012 | 'NotPrincipal': {'Service': 'example.aws.internal', 'AWS': 'ROLE'} | true",
            "135792468013 | 'NotPrincipal': {'Service': 'example.aws.internal', 'AWS': 'ROLE'} | false",
            "246813579012 | 'Principal': {'Service': 'example.aws.internal'} | false",
            "135792468013 | 'Principal': {'Service': 'example.aws.internal'} | true"}, quoteCharacter = '"')
    void aDenyThatNamesAServiceKnowsItsMembers(String account, String principal, boolean allowed) {
        String name = "copy-" + UUID.randomUUID();
        String role = RequestScopes.callAs(account, REGION, () -> {
            s3.createBucket(name, REGION);
            cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> s3.deleteBucket(name)));
            String arn = iam.createRole(name, "/", """
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                     "Principal": {"Service": "redshift.amazonaws.com"}}]}
                    """, null, 3600, Map.of()).getArn();
            cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> iam.deleteRole(name)));
            iam.putRolePolicy(name, "read", """
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:*", "Resource": "*"}]}
                    """);
            cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> iam.deleteRolePolicy(name, "read")));
            s3.putBucketPolicy(name, """
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Action": "s3:GetObject", %s,
                     "Resource": "arn:aws:s3:::%s/*"}]}
                    """.formatted(principal.replace("ROLE", arn).replace('\'', '"'), name));
            return arn;
        });

        Runnable read = () -> RedshiftRoleAccess.authorizeRoleAction(s3, iam, role, "s3:GetObject",
                "arn:aws:s3:::" + name + "/key");

        if (allowed) {
            read.run();
        } else {
            assertThrows(S3CopySimulator.S3TransferException.class, read::run);
        }
    }
}
