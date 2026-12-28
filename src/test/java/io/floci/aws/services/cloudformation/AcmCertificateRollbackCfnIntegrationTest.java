package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.acm.model.Tag;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::CertificateManager::Certificate} leaves behind, read back
 * through the AWS SDK: a later resource fails the update after the certificate took another tag and
 * switched its transparency logging off, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
class AcmCertificateRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-acm-rollback");

    // Catches: a certificate whose update switched certificate transparency logging off and took another
    // tag kept both after the rollback, so it stopped publishing to the logs and carried the wrong tag.
    @Test
    void aLaterFailureGivesTheCertificateItsPreviousLoggingPreferenceAndTags() {
        String domain = "cfn-rb-" + Long.toString(System.nanoTime(), 36) + ".example.com";
        Stack created = stack.create(template(domain, "ENABLED", "blue", ""));
        String arn = output(created, "CertificateArn");

        stack.update(template(domain, "DISABLED", "green", CfnStackWaits.failingResourceAfter("Certificate")),
                "UPDATE_ROLLBACK_COMPLETE");

        AcmClient acm = stack.client(AcmClient.builder());
        CertificateDetail restored = acm.describeCertificate(request -> request.certificateArn(arn)).certificate();
        assertEquals("ENABLED", restored.options().certificateTransparencyLoggingPreferenceAsString());
        List<String> tags = acm.listTagsForCertificate(request -> request.certificateArn(arn)).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).map(Tag::value).toList();
        assertEquals(List.of("blue"), tags);
    }

    private static String template(String domain, String logging, String env, String failing) {
        return """
                {
                  "Resources": {
                    "Certificate": {
                      "Type": "AWS::CertificateManager::Certificate",
                      "Properties": {
                        "DomainName": "%s",
                        "ValidationMethod": "DNS",
                        "CertificateTransparencyLoggingPreference": "%s",
                        "Tags": [{"Key": "env", "Value": "%s"}]
                      }
                    }%s
                  },
                  "Outputs": {
                    "CertificateArn": {"Value": {"Ref": "Certificate"}}
                  }
                }
                """.formatted(domain, logging, env, failing);
    }
}
