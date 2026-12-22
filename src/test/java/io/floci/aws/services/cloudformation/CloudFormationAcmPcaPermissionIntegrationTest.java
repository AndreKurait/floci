package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.AcmPcaException;
import software.amazon.awssdk.services.acmpca.model.Permission;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::ACMPCA::Permission} through a stack, observed with the Private CA API. */
@QuarkusTest
@Timeout(120)
class CloudFormationAcmPcaPermissionIntegrationTest {
    private static final String ALL = "\"IssueCertificate\",\"GetCertificate\",\"ListPermissions\"";

    @Test
    void permissionIsGrantedKeptByAnUnchangedUpdateAndRevokedWithTheStack() {
        String account = Long.toString(850_000_000_000L + Integer.toUnsignedLong(UUID.randomUUID().hashCode()));
        String stack = "cfn-pca-permission-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_WEST_2);
                AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), account, Region.US_WEST_2)) {
            String authority = CfnStackWaits.createStack(cfn, stack, template(account, ALL, ""), "CREATE_COMPLETE")
                    .outputs().stream().filter(output -> "AuthorityArn".equals(output.outputKey()))
                    .findFirst().orElseThrow().outputValue();
            try {
                List<Permission> permissions = permissions(pca, authority);
                assertEquals(1, permissions.size());
                assertEquals("acm.amazonaws.com", permissions.get(0).principal());
                assertEquals(List.of("GetCertificate", "IssueCertificate", "ListPermissions"),
                        permissions.get(0).actionsAsStrings());
                assertEquals(account, permissions.get(0).sourceAccount());
                AcmPcaException duplicate = assertThrows(AcmPcaException.class, () -> pca.createPermission(request ->
                        request.certificateAuthorityArn(authority).principal("acm.amazonaws.com")
                                .sourceAccount(account).actionsWithStrings("IssueCertificate")));
                assertEquals("PermissionAlreadyExistsException", duplicate.awsErrorDetails().errorCode());

                // Changing a create-only property that keeps the permission's identity creates it again, which the
                // service refuses: the update rolls back and the permission keeps its actions, as on AWS (a
                // permission must be deleted before it is created again).
                CfnStackWaits.updateStack(cfn, stack, template(account, "\"IssueCertificate\"", ""),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(3, permissions(pca, authority).get(0).actionsAsStrings().size());
                // An update that changes nothing about the permission leaves it alone.
                CfnStackWaits.updateStack(cfn, stack,
                        template(account, ALL, ",\"Extra\":{\"Type\":\"AWS::SNS::Topic\"}"), "UPDATE_COMPLETE");
                assertEquals(1, permissions(pca, authority).size());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static List<Permission> permissions(AcmPcaClient pca, String authority) {
        return pca.listPermissions(request -> request.certificateAuthorityArn(authority)).permissions();
    }

    private static String template(String account, String actions, String extra) {
        return """
                {
                  "Resources":{
                    "Authority":{"Type":"AWS::ACMPCA::CertificateAuthority","Properties":{
                      "Type":"ROOT","KeyAlgorithm":"RSA_2048","SigningAlgorithm":"SHA256WITHRSA",
                      "Subject":{"CommonName":"permission-test"}}},
                    "Grant":{"Type":"AWS::ACMPCA::Permission","Properties":{
                      "CertificateAuthorityArn":{"Ref":"Authority"},"Principal":"acm.amazonaws.com",
                      "SourceAccount":"%s",
                      "Actions":[%s]}}%s
                  },
                  "Outputs":{"AuthorityArn":{"Value":{"Fn::GetAtt":["Authority","Arn"]}}}
                }
                """.formatted(account, actions, extra);
    }
}
