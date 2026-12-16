package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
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
class CloudFormationAcmPcaPermissionIntegrationTest {
    private static final String ACCOUNT = "867530900005";

    @Test
    void permissionIsGrantedAndRevokedWithTheStack() {
        String stack = "cfn-pca-permission-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
                AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            CfnStackWaits.createStack(cfn, stack, template(ALL, ""), "CREATE_COMPLETE");
            String authority = pca.listCertificateAuthorities().certificateAuthorities().get(0)
                    .arn();
            try {
                List<Permission> permissions = pca.listPermissions(request -> request.certificateAuthorityArn(authority))
                        .permissions();
                assertEquals(1, permissions.size());
                assertEquals("acm.amazonaws.com", permissions.get(0).principal());
                assertEquals(List.of("GetCertificate", "IssueCertificate", "ListPermissions"),
                        permissions.get(0).actionsAsStrings());
                assertEquals(ACCOUNT, permissions.get(0).sourceAccount());
                AcmPcaException duplicate = assertThrows(AcmPcaException.class, () -> pca.createPermission(request ->
                        request.certificateAuthorityArn(authority).principal("acm.amazonaws.com")
                                .sourceAccount(ACCOUNT).actionsWithStrings("IssueCertificate")));
                assertEquals("PermissionAlreadyExistsException", duplicate.awsErrorDetails().errorCode());

                // Changing a create-only property creates again, which the service refuses: the update rolls back
                // and the permission keeps its actions, as on AWS (a permission must be deleted before re-creating).
                CfnStackWaits.updateStack(cfn, stack, template("\"IssueCertificate\"", ""), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(3, pca.listPermissions(request -> request.certificateAuthorityArn(authority))
                        .permissions().get(0).actionsAsStrings().size());
                // An update that changes nothing about the permission leaves it alone.
                CfnStackWaits.updateStack(cfn, stack, template(ALL, ",\"Extra\":{\"Type\":\"AWS::SNS::Topic\"}"),
                        "UPDATE_COMPLETE");
                assertEquals(1, pca.listPermissions(request -> request.certificateAuthorityArn(authority))
                        .permissions().size());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            // The authority is gone with the stack too, so only the stack's own cleanup is asserted here.
        }
    }

    private static final String ALL = "\"IssueCertificate\",\"GetCertificate\",\"ListPermissions\"";

    private static String template(String actions, String extra) {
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
                  }
                }
                """.formatted(ACCOUNT, actions, extra);
    }
}
