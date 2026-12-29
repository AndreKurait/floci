package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudcontrol.CloudControlService;
import io.floci.aws.services.cloudcontrol.CloudControlService.ProgressEvent;
import io.floci.aws.services.iot.model.IotCertificate;
import io.floci.aws.services.iot.model.IotCommand;
import io.floci.aws.services.iot.model.IotJobTemplate;
import io.floci.aws.services.iot.model.IotThingGroup;
import io.floci.aws.services.iot.model.IotThingType;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.ObjectMapper;

import java.io.StringWriter;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The thing groups, thing types, certificates, attachments, job templates, commands and logging of a stack. */
@QuarkusTest
class IotRegistryCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    /** Where a certificate is made that the stack then registers in its own Region. */
    private static final String ELSEWHERE = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ATTACHMENT = "AWS::IoT::PolicyPrincipalAttachment";

    @Inject
    IotService iot;
    @Inject
    IotFleetIndexingService indexing;
    @Inject
    IotCommandService commands;
    @Inject
    IotJobTemplateService templates;
    @Inject
    IotLoggingService logging;
    @Inject
    CloudControlService control;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-iot");

    @Test
    void groupsAndTypesChangeInPlaceAndRollBack() {
        Stack created = stack.create(groups("one", false, ""));
        String group = output(created, "Group");
        String type = output(created, "Type");
        assertTrue(group.startsWith(stack.name() + "-Group-"), group);
        assertEquals(iot.describeThingGroup(group, REGION).getThingGroupArn(), output(created, "GroupArn"));
        assertEquals(iot.describeThingType(type, REGION).getThingTypeId(), output(created, "TypeId"));
        assertGroups("one", false, group, type);

        stack.update(groups("two", true, CfnStackWaits.failingResourceAfter("Type")), "UPDATE_ROLLBACK_COMPLETE");
        assertGroups("one", false, group, type);

        stack.update(groups("two", true, ""), "UPDATE_COMPLETE");
        assertGroups("two", true, group, type);
        stack.update(groups("two", false, ""), "UPDATE_COMPLETE");
        assertGroups("two", false, group, type);

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(AwsException.class, () -> iot.describeThingGroup(group, REGION));
        assertThrows(AwsException.class, () -> iot.describeThingType(type, REGION));
    }

    @Test
    void aGroupOfThingsThatAQueryFindsFollowsItsQuery() {
        String before = indexing.getIndexingConfiguration(REGION).thing().thingIndexingMode();
        index("REGISTRY");
        try {
            String group = output(stack.create(dynamicGroup("thingName:one*", "")), "Group");
            assertEquals("thingName:one*", iot.describeThingGroup(group, REGION).getQueryString());
            stack.update(dynamicGroup("thingName:two*", CfnStackWaits.failingResourceAfter("Group")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("thingName:one*", iot.describeThingGroup(group, REGION).getQueryString());
            stack.update(dynamicGroup("thingName:two*", ""), "UPDATE_COMPLETE");
            assertEquals("thingName:two*", iot.describeThingGroup(group, REGION).getQueryString());
            assertEquals(Map.of("Owner", "one"),
                    StackTags.others(
                            iot.listTagsForResource(iot.describeThingGroup(group, REGION).getThingGroupArn())));
            CfnStackWaits.deleteStack(stack.name());
            assertThrows(AwsException.class, () -> iot.describeThingGroup(group, REGION));
        } finally {
            CfnStackWaits.deleteStack(stack.name());
            index(before);
        }
    }

    @Test
    void certificatesAreSignedOrRegisteredAndAttached() throws Exception {
        IotCertificate signed = iot.createKeysAndCertificate(false, ELSEWHERE);
        IotCertificate alone = iot.createKeysAndCertificate(false, ELSEWHERE);
        String request = signingRequest();
        Stack created = stack.create(certificates("ACTIVE", request, signed, alone));
        String fromRequest = output(created, "FromRequest");
        String arn = output(created, "Arn");
        assertEquals("ACTIVE", status(fromRequest));
        assertEquals(arn, iot.describeCertificate(fromRequest, REGION).getCertificateArn());
        assertEquals(signed.getCertificateId(), output(created, "Registered"));
        assertEquals("DEFAULT", iot.describeCertificate(signed.getCertificateId(), REGION).getCertificateMode());
        assertEquals("SNI_ONLY", iot.describeCertificate(alone.getCertificateId(), REGION).getCertificateMode());
        assertEquals(Set.of(arn), iot.listTargetsForPolicy(stack.name(), REGION));
        assertEquals(Set.of(arn), iot.listThingPrincipals(stack.name(), REGION));

        stack.update(certificates("INACTIVE", request, signed, alone), "UPDATE_COMPLETE");
        assertEquals("INACTIVE", status(fromRequest));
        assertEquals("INACTIVE", status(alone.getCertificateId()));

        stack.update(certificates("ACTIVE", request, signed, alone), "UPDATE_COMPLETE");
        CfnStackWaits.deleteStack(stack.name());
        for (String id : Set.of(fromRequest, signed.getCertificateId(), alone.getCertificateId())) {
            assertThrows(AwsException.class, () -> iot.describeCertificate(id, REGION));
        }
    }

    /** CloudFormation sets the status with UpdateCertificate, so neither an update nor its undo ends a revocation. */
    @Test
    void aStackCannotEndACertificatesRevocation() throws Exception {
        String request = signingRequest();
        String id = output(stack.create(certificate("REVOKED", request, "")), "Certificate");

        stack.update(certificate("ACTIVE", request, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("REVOKED", status(id));
    }

    @Test
    void aFailedUpdateThatRevokedACertificateLeavesItRevoked() throws Exception {
        String request = signingRequest();
        String id = output(stack.create(certificate("ACTIVE", request, "")), "Certificate");

        stack.update(certificate("REVOKED", request, CfnStackWaits.failingResourceAfter("Certificate")),
                "UPDATE_ROLLBACK_FAILED");
        assertEquals("REVOKED", status(id));
    }

    @Test
    void aCertificateThatTheGivenCaDidNotSignIsRefused() throws Exception {
        IotCertificate signed = iot.createKeysAndCertificate(false, ELSEWHERE);
        String name = stack.name() + "-other";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), name, """
                {"Resources": {"Certificate": {"Type": "AWS::IoT::Certificate", "Properties": {"Status": "ACTIVE",
                  "CertificatePem": %1$s, "CACertificatePem": %1$s}}}}""".formatted(json(signed.getCertificatePem())),
                "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(name);
        assertThrows(AwsException.class, () -> iot.describeCertificate(signed.getCertificateId(), REGION));
    }

    @Test
    void jobTemplatesCommandsAndLoggingChangeAndRollBack() {
        stack.create(jobs("one", "INFO", ""));
        assertJobs("one", "INFO");
        stack.update(jobs("two", "ERROR", CfnStackWaits.failingResourceAfter("Logging")), "UPDATE_ROLLBACK_COMPLETE");
        assertJobs("one", "INFO");
        stack.update(jobs("two", "ERROR", ""), "UPDATE_COMPLETE");
        assertJobs("two", "ERROR");

        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name() + "-other", """
                {"Resources": {"Logging": {"Type": "AWS::IoT::Logging", "Properties": {"AccountId": "%1$s",
                  "RoleArn": "arn:aws:iam::%1$s:role/other", "DefaultLogLevel": "WARN"}}}}""".formatted(ACCOUNT),
                "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stack.name() + "-other");
        assertJobs("two", "ERROR");

        CfnStackWaits.deleteStack(stack.name());
        assertTrue(logging.getV2LoggingOptions(REGION).disableAllLogs());
        assertThrows(AwsException.class, () -> templates.describeJobTemplate(stack.name() + "-two", REGION));
        assertNotNull(commands.getCommand(stack.name(), REGION).getDeletesAt());
    }

    @Test
    void cloudControlNamesAnAttachmentByBothItsParts() {
        String name = stack.name() + "-control";
        iot.createPolicy(name, "{\"Version\":\"2012-10-17\",\"Statement\":[]}", REGION);
        IotCertificate certificate = iot.createKeysAndCertificate(true, REGION);
        String identifier = name + "|" + certificate.getCertificateArn();
        try {
            assertEquals(identifier, finished(control.createResource(REGION, ATTACHMENT, """
                    {"PolicyName": "%s", "Principal": "%s"}""".formatted(name, certificate.getCertificateArn())))
                    .identifier());
            assertEquals(mapper.readTree("""
                    {"PolicyName": "%s", "Principal": "%s"}""".formatted(name, certificate.getCertificateArn())),
                    mapper.readTree(control.getResource(REGION, ATTACHMENT, identifier).properties()));
            assertEquals(Set.of(certificate.getCertificateArn()), iot.listTargetsForPolicy(name, REGION));
            finished(control.deleteResource(REGION, ATTACHMENT, identifier));
            assertEquals(Set.of(), iot.listTargetsForPolicy(name, REGION));
        } finally {
            iot.deletePolicy(name, REGION);
            iot.updateCertificate(certificate.getCertificateId(), "INACTIVE", REGION);
            iot.deleteCertificate(certificate.getCertificateId(), REGION);
        }
    }

    private ProgressEvent finished(ProgressEvent started) {
        ProgressEvent ended = await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> control.requestStatus(started.requestToken()),
                        event -> !"IN_PROGRESS".equals(event.operationStatus()));
        assertEquals("SUCCESS", ended.operationStatus(), ended::statusMessage);
        return ended;
    }

    private void assertGroups(String value, boolean deprecated, String groupName, String typeName) {
        IotThingGroup group = iot.describeThingGroup(groupName, REGION);
        assertEquals("about " + value, group.getDescription());
        assertEquals(Map.of("stage", value), group.getAttributes());
        assertEquals(Map.of("Owner", value), StackTags.others(iot.listTagsForResource(group.getThingGroupArn())));
        IotThingType type = iot.describeThingType(typeName, REGION);
        assertEquals(deprecated, type.isDeprecated());
        assertEquals(Map.of("Owner", value), StackTags.others(iot.listTagsForResource(type.getThingTypeArn())));
    }

    private void assertJobs(String value, String level) {
        IotJobTemplate template = templates.describeJobTemplate(stack.name() + "-" + value, REGION);
        assertEquals("{}", template.document());
        assertEquals(5, template.settings().path("timeoutConfig").path("inProgressTimeoutInMinutes").asInt());
        assertEquals(20, template.settings().path("jobExecutionsRolloutConfig").path("maximumPerMinute").asInt());
        assertEquals(Map.of("Owner", value), StackTags.others(template.tags()));
        IotCommand command = commands.getCommand(stack.name(), REGION);
        assertEquals("about " + value, command.getDescription());
        assertEquals("two".equals(value), command.isDeprecated());
        assertEquals(Map.of("Owner", value), StackTags.others(command.getTags()));
        assertEquals(level, logging.getV2LoggingOptions(REGION).defaultLogLevel());
        assertFalse(logging.getV2LoggingOptions(REGION).disableAllLogs());
    }

    private String status(String certificateId) {
        return iot.describeCertificate(certificateId, REGION).getStatus();
    }

    private void index(String mode) {
        indexing.updateIndexingConfiguration(mapper.valueToTree(
                Map.of("thingIndexingConfiguration", Map.of("thingIndexingMode", mode))), REGION);
    }

    private String json(String text) {
        return mapper.writeValueAsString(text);
    }

    private static String signingRequest() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        StringWriter pem = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(pem)) {
            writer.writeObject(new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=device"), keys.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
        }
        return pem.toString();
    }

    private static String groups(String value, boolean deprecated, String more) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::IoT::ThingGroup", "Properties": {
                    "ThingGroupProperties": {"ThingGroupDescription": "about %1$s",
                      "AttributePayload": {"Attributes": {"stage": "%1$s"}}},
                    "Tags": [{"Key": "Owner", "Value": "%1$s"}]}},
                  "Type": {"Type": "AWS::IoT::ThingType", "Properties": {"DeprecateThingType": %2$b,
                    "ThingTypeProperties": {"ThingTypeDescription": "d", "SearchableAttributes": ["stage"]},
                    "Tags": [{"Key": "Owner", "Value": "%1$s"}]}}%3$s},
                 "Outputs": {"Group": {"Value": {"Ref": "Group"}}, "Type": {"Value": {"Ref": "Type"}},
                   "GroupArn": {"Value": {"Fn::GetAtt": ["Group", "Arn"]}},
                   "TypeId": {"Value": {"Fn::GetAtt": ["Type", "Id"]}}}}""".formatted(value, deprecated, more);
    }

    private static String dynamicGroup(String query, String more) {
        return """
                {"Resources": {"Group": {"Type": "AWS::IoT::ThingGroup", "Properties": {"QueryString": "%s",
                  "Tags": [{"Key": "Owner", "Value": "one"}]}}%s},
                 "Outputs": {"Group": {"Value": {"Ref": "Group"}}}}""".formatted(query, more);
    }

    private String certificate(String status, String request, String more) {
        return """
                {"Resources": {"Certificate": {"Type": "AWS::IoT::Certificate", "Properties": {"Status": "%s",
                  "CertificateSigningRequest": %s}}%s},
                 "Outputs": {"Certificate": {"Value": {"Ref": "Certificate"}}}}""".formatted(
                status, json(request), more);
    }

    private String certificates(String status, String request, IotCertificate signed, IotCertificate alone) {
        String ca = given().when().get("/_floci/ca.pem").then().statusCode(200).extract().asString();
        return """
                {"Resources": {
                  "FromRequest": {"Type": "AWS::IoT::Certificate", "Properties": {"Status": "%1$s",
                    "CertificateSigningRequest": %2$s}},
                  "Registered": {"Type": "AWS::IoT::Certificate", "Properties": {"Status": "%1$s",
                    "CertificatePem": %3$s, "CACertificatePem": %4$s}},
                  "Alone": {"Type": "AWS::IoT::Certificate", "Properties": {"Status": "%1$s",
                    "CertificatePem": %5$s, "CertificateMode": "SNI_ONLY"}},
                  "Policy": {"Type": "AWS::IoT::Policy", "Properties": {"PolicyName": "%6$s",
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}},
                  "Thing": {"Type": "AWS::IoT::Thing", "Properties": {"ThingName": "%6$s"}},
                  "PolicyAttachment": {"Type": "AWS::IoT::PolicyPrincipalAttachment", "Properties": {
                    "PolicyName": {"Ref": "Policy"}, "Principal": {"Fn::GetAtt": ["FromRequest", "Arn"]}}},
                  "ThingAttachment": {"Type": "AWS::IoT::ThingPrincipalAttachment", "Properties": {
                    "ThingName": {"Ref": "Thing"}, "Principal": {"Fn::GetAtt": ["FromRequest", "Arn"]}}}},
                 "Outputs": {"FromRequest": {"Value": {"Ref": "FromRequest"}},
                   "Registered": {"Value": {"Ref": "Registered"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["FromRequest", "Arn"]}}}}""".formatted(status, json(request),
                json(signed.getCertificatePem()), json(ca), json(alone.getCertificatePem()), stack.name());
    }

    private String jobs(String value, String level, String more) {
        return """
                {"Resources": {
                  "Template": {"Type": "AWS::IoT::JobTemplate", "Properties": {"JobTemplateId": "%1$s-%2$s",
                    "Description": "about %2$s", "Document": "{}",
                    "TimeoutConfig": {"InProgressTimeoutInMinutes": 5},
                    "JobExecutionsRolloutConfig": {"MaximumPerMinute": 20},
                    "Tags": [{"Key": "Owner", "Value": "%2$s"}]}},
                  "Command": {"Type": "AWS::IoT::Command", "Properties": {"CommandId": "%1$s",
                    "Description": "about %2$s", "Deprecated": %3$b,
                    "Payload": {"Content": "e30=", "ContentType": "application/json"},
                    "Tags": [{"Key": "Owner", "Value": "%2$s"}]}},
                  "Logging": {"Type": "AWS::IoT::Logging", "Properties": {"AccountId": "%4$s",
                    "RoleArn": "arn:aws:iam::%4$s:role/logging", "DefaultLogLevel": "%5$s"}}%6$s}}"""
                .formatted(stack.name(), value, "two".equals(value), ACCOUNT, level, more);
    }
}
