package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iot.IotFleetIndexingService;
import io.floci.aws.services.iot.IotService;
import io.floci.aws.services.iot.model.IotCertificate;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack makes the AWS IoT requests its resources need only as a caller may who is allowed exactly those. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIotIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String IOT = statement("Allow", "iot:*", "*");
    private static final String TRUST_IOT = TRUST_EC2.replace("ec2.", "iot.");

    @Inject
    IotService iot;
    @Inject
    IotFleetIndexingService indexing;
    @Inject
    ObjectMapper mapper;

    @Test
    void loggingPassesItsRoleToIot() {
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", "logging-" + suffix, TRUST_IOT,
                NOTHING);
        String template = resource("AWS::IoT::Logging", """
                "AccountId": "%s", "RoleArn": "%s", "DefaultLogLevel": "INFO\"""".formatted(account, role));
        assertCreateRefused(caller(STACKS_ONLY, IOT), template, "iam:PassRole", role);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, IOT, statement("Allow", "iam:PassRole", role)), template,
                "CREATE_COMPLETE");
    }

    @Test
    void aPrincipalIsAttachedAndDetachedOnlyByWhoMayDoIt() {
        IotCertificate certificate = inAccount(() -> iot.createKeysAndCertificate(false, REGION));
        inAccount(() -> iot.createPolicy("policy", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", REGION));
        String template = resource("AWS::IoT::PolicyPrincipalAttachment",
                "\"PolicyName\": \"policy\", \"Principal\": \"" + certificate.getCertificateArn() + "\"");
        String attach = allow("iot:AttachPrincipalPolicy");
        String detach = allow("iot:DetachPrincipalPolicy");
        assertCreateRefused(caller(STACKS_ONLY, detach), template, "iot:AttachPrincipalPolicy", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, attach), template, "CREATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, attach), "iot:DetachPrincipalPolicy");
        deleteStack(caller(STACKS_ONLY, detach));
    }

    /** Both types name the certificate in {@code Principal}, and the handler's request is decided on that one. */
    @ParameterizedTest
    @CsvSource({"AWS::IoT::PolicyPrincipalAttachment, PolicyName, PrincipalPolicy",
            "AWS::IoT::ThingPrincipalAttachment, ThingName, ThingPrincipal"})
    void aPrincipalIsAttachedAndDetachedOnlyWhereItsCertificateIsAllowed(String type, String owner, String request) {
        String one = inAccount(() -> iot.createKeysAndCertificate(false, REGION)).getCertificateArn();
        String other = inAccount(() -> iot.createKeysAndCertificate(false, REGION)).getCertificateArn();
        inAccount(() -> iot.createPolicy("owner", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", REGION));
        inAccount(() -> iot.createThing("owner", Map.of(), REGION));
        String template = resource(type, "\"" + owner + "\": \"owner\", \"Principal\": \"" + one + "\"");
        String attach = "iot:Attach" + request;
        String detach = "iot:Detach" + request;

        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", attach, other)), template, attach, one);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, IOT, statement("Deny", attach, one)), template, attach, one);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, IOT, statement("Deny", attach, other)), template, "CREATE_COMPLETE");

        assertDeleteRefused(caller(STACKS_ONLY, IOT, statement("Deny", detach, one)), detach + " on resource: " + one);
        deleteStack(caller(STACKS_ONLY, statement("Allow", detach, one)));
    }

    /** The handler's requests carry {@code iot:thingArn}, the thing the attachment names, as a direct request does. */
    @Test
    void aCertificateIsAttachedAndDetachedOnlyForTheThingItsCallerMayUse() {
        String certificate = inAccount(() -> iot.createKeysAndCertificate(false, REGION)).getCertificateArn();
        inAccount(() -> iot.createThing("owner", Map.of(), REGION));
        String template = resource("AWS::IoT::ThingPrincipalAttachment",
                "\"ThingName\": \"owner\", \"Principal\": \"" + certificate + "\"");
        String attach = "iot:AttachThingPrincipal";
        String detach = "iot:DetachThingPrincipal";

        assertCreateRefused(caller(STACKS_ONLY, forThing("Allow", attach, certificate, "other")), template, attach,
                certificate);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, IOT, forThing("Deny", attach, certificate, "owner")), template, attach,
                certificate);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, forThing("Allow", attach, certificate, "owner")), template,
                "CREATE_COMPLETE");

        assertDeleteRefused(caller(STACKS_ONLY, IOT, forThing("Deny", detach, certificate, "owner")),
                detach + " on resource: " + certificate);
        deleteStack(caller(STACKS_ONLY, forThing("Allow", detach, certificate, "owner")));
    }

    /** CloudFormation documents a certificate or an Amazon Cognito ID here; AttachPolicy is what takes a thing group. */
    @Test
    void aPolicyIsNotAttachedToAThingGroupByAStack() {
        inAccount(() -> iot.createPolicy("policy", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", REGION));
        String group = "arn:aws:iot:" + REGION + ":" + account + ":thinggroup/group";
        deploy("CreateStack", caller(STACKS_ONLY, IOT, statement("Deny", "iot:AttachPolicy", group)),
                resource("AWS::IoT::PolicyPrincipalAttachment",
                        "\"PolicyName\": \"policy\", \"Principal\": \"" + group + "\""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Principal must be the ARN of a certificate or an Amazon Cognito ID"));
        assertEquals(Set.of(), Set.copyOf(inAccount(() -> iot.listTargetsForPolicy("policy", REGION))));
    }

    @Test
    void anActiveCertificateIsDeletedOnlyByWhoMayDeactivateIt() {
        IotCertificate certificate = inAccount(() -> iot.createKeysAndCertificate(false, "eu-west-1"));
        String template = resource("AWS::IoT::Certificate", """
                "Status": "ACTIVE", "CertificateMode": "SNI_ONLY", "CertificatePem": %s"""
                .formatted(mapper.writeValueAsString(certificate.getCertificatePem())));
        assertCreateRefused(caller(STACKS_ONLY, allow("iot:RegisterCertificate", "iot:CreateCertificateFromCsr")),
                template, "iot:RegisterCertificateWithoutCA", "*");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("iot:RegisterCertificateWithoutCA")), template,
                "CREATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, allow("iot:DeleteCertificate")), "iot:UpdateCertificate");
        deleteStack(caller(STACKS_ONLY, allow("iot:DeleteCertificate", "iot:UpdateCertificate")));
    }

    @Test
    void aGroupWithAQueryNeedsTheRightToADynamicOne() {
        inAccount(() -> {
            indexing.updateIndexingConfiguration(mapper.valueToTree(
                    Map.of("thingIndexingConfiguration", Map.of("thingIndexingMode", "REGISTRY"))), REGION);
            return null;
        });
        String group = resource("AWS::IoT::ThingGroup",
                "\"ThingGroupName\": \"found\", \"QueryString\": \"thingName:one*\"");
        assertCreateRefused(caller(STACKS_ONLY, allow("iot:CreateThingGroup")), group, "iot:CreateDynamicThingGroup",
                ":thinggroup/found");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("iot:CreateDynamicThingGroup")), group, "CREATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, allow("iot:DeleteThingGroup")), "iot:DeleteDynamicThingGroup");
        deleteStack(caller(STACKS_ONLY, allow("iot:DeleteDynamicThingGroup")));
    }

    @Test
    void aGroupWithoutAQueryIsNotForWhoMayOnlyHaveADynamicOne() {
        String group = "\"ThingGroupName\": \"fixed\", \"ThingGroupProperties\": {\"ThingGroupDescription\": \"%s\"}";
        String first = resource("AWS::IoT::ThingGroup", group.formatted("one"));
        String second = resource("AWS::IoT::ThingGroup", group.formatted("two"));
        Map<String, String> dynamicOnly = caller(STACKS_ONLY, allow("iot:CreateDynamicThingGroup",
                "iot:UpdateDynamicThingGroup", "iot:DeleteDynamicThingGroup"));
        assertCreateRefused(dynamicOnly, first, "iot:CreateThingGroup", ":thinggroup/fixed");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("iot:CreateThingGroup")), first, "CREATE_COMPLETE");
        deploy("UpdateStack", dynamicOnly, second, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: iot:UpdateThingGroup"));
        String tag = "iot:TagResource";
        String tagged = first.replace("\"ThingGroupName\"",
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], \"ThingGroupName\"");
        deploy("UpdateStack", root, tagged, "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow("iot:UpdateThingGroup", "iot:UntagResource")), second, tag);
        continueRollback(caller(STACKS_ONLY, allow(tag, "iot:UpdateDynamicThingGroup")), "UPDATE_ROLLBACK_FAILED");
        continueRollback(caller(STACKS_ONLY, allow(tag, "iot:UpdateThingGroup")), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("iot:UpdateThingGroup", "iot:UntagResource")), second,
                "UPDATE_COMPLETE");
        assertDeleteRefused(dynamicOnly, "iot:DeleteThingGroup");
        deleteStack(caller(STACKS_ONLY, allow("iot:DeleteThingGroup")));
    }

    @Test
    void aThingTypeIsDeprecatedOnlyByWhoMayDoIt() {
        String kept = thingType(false);
        assertCreateRefused(caller(STACKS_ONLY, allow("iot:CreateThingType", "iot:DeleteThingType")), thingType(true),
                "iot:DeprecateThingType", ":thingtype/kind");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("iot:CreateThingType")), kept, "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("iot:UpdateThingType")), thingType(true),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: iot:DeprecateThingType"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("iot:DeprecateThingType")), thingType(true),
                "UPDATE_COMPLETE");
    }

    private static String thingType(boolean deprecated) {
        return resource("AWS::IoT::ThingType", "\"ThingTypeName\": \"kind\", \"DeprecateThingType\": " + deprecated);
    }

    /** A statement for {@code certificate} alone, where the request's thing is {@code thing}. */
    private String forThing(String effect, String action, String certificate, String thing) {
        return """
                {"Effect": "%s", "Action": "%s", "Resource": "%s",
                 "Condition": {"ArnEquals": {"iot:thingArn": "arn:aws:iot:%s:%s:thing/%s"}}}"""
                .formatted(effect, action, certificate, REGION, account, thing);
    }

    private void assertDeleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }
}
