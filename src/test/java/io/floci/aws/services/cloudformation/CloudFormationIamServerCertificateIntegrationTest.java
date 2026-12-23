package io.floci.aws.services.cloudformation;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack uploads an {@code AWS::IAM::ServerCertificate}, as far as the caller of the stack operation may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamServerCertificateIntegrationTest extends CloudFormationEnforcementFixture {

    private static final Material FIRST = Material.of("first.example.com");
    private static final Material SECOND = Material.of("second.example.com");
    private static final String BEFORE = "\"Path\":\"/before/\",\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},"
            + "{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String AFTER = "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    @Test
    void theDocumentedPermissionsUploadChangeReplaceAndDeleteACertificate() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:UploadServerCertificate",
                "iam:TagServerCertificate", "iam:UntagServerCertificate", "iam:UpdateServerCertificate",
                "iam:DeleteServerCertificate"));

        deploy("CreateStack", caller, template(FIRST, BEFORE), "CREATE_COMPLETE");
        String name = name();
        assertHeld(name, FIRST, "/before/", "old", "new");

        deploy("UpdateStack", caller, template(FIRST, AFTER), "UPDATE_COMPLETE");
        assertEquals(name, name());
        assertHeld(name, FIRST, "/", "new", "dropped");

        deploy("UpdateStack", caller, template(SECOND, AFTER), "UPDATE_COMPLETE");
        assertNotEquals(name, name());
        assertHeld(name(), SECOND, "/", "new", "dropped");
        iam("GetServerCertificate", "ServerCertificateName", name).statusCode(404);

        String replaced = name();
        deleteStack(caller);
        iam("GetServerCertificate", "ServerCertificateName", replaced).statusCode(404);
    }

    @Test
    void aCallerWithoutTheRightUploadsNone() {
        assertCreateRefused(caller(STACKS_ONLY), template(FIRST, BEFORE), "iam:UploadServerCertificate",
                ":server-certificate/before/");
    }

    @Test
    void anUpdateWithoutTheRightToThePathChangesNothing() {
        deploy("CreateStack", root, template(FIRST, BEFORE), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:TagServerCertificate", "iam:UntagServerCertificate")),
                template(FIRST, AFTER), "UPDATE_ROLLBACK_COMPLETE");

        assertHeld(name(), FIRST, "/before/", "old", "new");
    }

    @Test
    void aFailedUpdatePutsTheCertificateBack() {
        deploy("CreateStack", root, template(FIRST, BEFORE), "CREATE_COMPLETE");
        String name = name();
        String failing = CfnStackWaits.failingResourceAfter("Certificate") + "},\"Outputs\"";

        deploy("UpdateStack", root, template(FIRST, AFTER).replace("},\"Outputs\"", failing),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(name, name());
        assertHeld(name, FIRST, "/before/", "old", "new");

        deploy("UpdateStack", root, template(SECOND, AFTER).replace("},\"Outputs\"", failing),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(name, name());
        assertHeld(name, FIRST, "/before/", "old", "new");
    }

    @Test
    void aRefusedUploadDoesNotRepeatTheKey() {
        deploy("CreateStack", root, template(new Material(FIRST.body(), SECOND.key()), BEFORE), "ROLLBACK_COMPLETE");

        String key = SECOND.key().lines().skip(1).findFirst().orElseThrow();
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), not(containsString(key)));
        assertThat(cfn("DescribeStackEvents", root).post("/").then().statusCode(200).extract().asString(),
                not(containsString(key)));
    }

    private void assertHeld(String name, Material material, String path, String present, String absent) {
        String held = iam("GetServerCertificate", "ServerCertificateName", name).statusCode(200).extract().asString();
        assertThat(held, containsString(material.body().lines().skip(1).findFirst().orElseThrow()));
        assertThat(held, containsString("<Path>" + path + "</Path>"));
        assertThat(held, containsString("<Arn>" + output("Arn") + "</Arn>"));
        assertThat(held, containsString("<Value>" + present + "</Value>"));
        assertThat(held, not(containsString(absent)));
    }

    private String name() {
        return output("Name");
    }

    private String output(String key) {
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), key);
    }

    private static String template(Material material, String properties) {
        return "{\"Resources\":{\"Certificate\":{\"Type\":\"AWS::IAM::ServerCertificate\",\"Properties\":{"
                + "\"CertificateBody\":\"" + escaped(material.body()) + "\",\"PrivateKey\":\"" + escaped(material.key())
                + "\"," + properties + "}}},\"Outputs\":{\"Name\":{\"Value\":{\"Ref\":\"Certificate\"}},"
                + "\"Arn\":{\"Value\":{\"Fn::GetAtt\":[\"Certificate\",\"Arn\"]}}}}";
    }

    private static String escaped(String pem) {
        return pem.replace("\r", "").replace("\n", "\\n");
    }

    private record Material(String body, String key) {

        static Material of(String domain) {
            CertificateGenerator.GeneratedCertificate generated = new CertificateGenerator()
                    .generateSelfSignedCertificate(domain, List.of(), KeyAlgorithm.RSA_2048);
            return new Material(generated.certificatePem(), generated.privateKeyPem());
        }
    }
}
