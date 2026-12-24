package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.GetDnssecResponse;
import software.amazon.awssdk.services.route53.model.KeySigningKey;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::Route53::KeySigningKey} and {@code AWS::Route53::DNSSEC} through the AWS SDK. */
@QuarkusTest
class CloudFormationRoute53DnssecIntegrationTest {

    private static final String KMS_KEY = """
            {"Type": "AWS::KMS::Key", "Properties": {"KeySpec": "ECC_NIST_P256", "KeyUsage": "SIGN_VERIFY",
              "KeyPolicy": {"Version": "2012-10-17", "Statement": [
                {"Effect": "Allow", "Action": "kms:*", "Resource": "*",
                 "Principal": {"AWS": {"Fn::Sub": "arn:${AWS::Partition}:iam::${AWS::AccountId}:root"}}},
                {"Effect": "Allow", "Principal": {"Service": "dnssec-route53.amazonaws.com"},
                 "Action": ["kms:DescribeKey", "kms:GetPublicKey", "kms:Sign"], "Resource": "*"}]}}}""";
    private static final String SIGNING = """
            , "Signing": {"Type": "AWS::Route53::DNSSEC", "DependsOn": "Key",
                          "Properties": {"HostedZoneId": {"Ref": "Zone"}}}""";
    private static final String SIGNED = """
            , "Signing": {"Value": {"Ref": "Signing"}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-dnssec");

    @Test
    void aStackSignsAZoneAndChangesReplacesAndRemovesItsKey() {
        Stack created = stack.create(template("first", "KmsA", "INACTIVE", "", ""));
        String zone = output(created, "Zone");
        assertEquals(zone + "|first", output(created, "Key"));
        KeySigningKey before = signing(zone).keySigningKeys().getFirst();
        assertEquals("INACTIVE", before.status());

        stack.update(template("first", "KmsA", "ACTIVE", CfnStackWaits.failingResourceAfter("Key"), ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(before), signing(zone).keySigningKeys());

        Stack signed = stack.update(template("first", "KmsA", "ACTIVE", SIGNING, SIGNED), "UPDATE_COMPLETE");
        assertEquals(zone, output(signed, "Signing"));
        assertEquals("SIGNING", signing(zone).status().serveSignature());

        stack.update(template("first", "KmsA", "INACTIVE", SIGNING, SIGNED), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("ACTIVE", signing(zone).keySigningKeys().getFirst().status(), "the zone is signed with it");

        Stack replaced = stack.update(template("second", "KmsB", "ACTIVE", SIGNING, SIGNED), "UPDATE_COMPLETE");
        assertEquals(zone + "|second", output(replaced, "Key"));
        assertEquals(List.of("second"), signing(zone).keySigningKeys().stream().map(KeySigningKey::name).toList());
        assertEquals("SIGNING", signing(zone).status().serveSignature());
    }

    @Test
    void aZoneThatIsSignedAlreadyIsNotTakenOver() {
        String zone = output(stack.create(template("first", "KmsA", "ACTIVE", "", "")), "Zone");
        Route53Client route53 = stack.client(Route53Client.builder());
        route53.enableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));

        stack.update(template("first", "KmsA", "ACTIVE", SIGNING, SIGNED), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("SIGNING", signing(zone).status().serveSignature());
        route53.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
    }

    private GetDnssecResponse signing(String zone) {
        return stack.client(Route53Client.builder()).getDNSSEC(request -> request.hostedZoneId(zone));
    }

    private String template(String name, String kmsKey, String status, String more, String outputs) {
        return """
                {"Resources": {
                  "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "%s.example."}},
                  "KmsA": %s, "KmsB": %s,
                  "Key": {"Type": "AWS::Route53::KeySigningKey", "Properties": {"HostedZoneId": {"Ref": "Zone"},
                    "KeyManagementServiceArn": {"Fn::GetAtt": ["%s", "Arn"]}, "Name": "%s", "Status": "%s"}}%s},
                 "Outputs": {"Zone": {"Value": {"Ref": "Zone"}}, "Key": {"Value": {"Ref": "Key"}}%s}}"""
                .formatted(stack.name(), KMS_KEY, KMS_KEY, kmsKey, name, status, more, outputs);
    }
}
