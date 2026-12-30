package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The launch-template CFN provisioner in isolation, mocking only Ec2Service.
 */
class Ec2LaunchTemplateCfnProvisionerTest {

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2LaunchTemplateCfnProvisioner provisioner = new Ec2LaunchTemplateCfnProvisioner(ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // Scalar/tree resolution is identity here; intrinsics are the engine's own concern.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolvePropertyShape(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveLiteralList(any())).thenAnswer(inv -> inv.<JsonNode>getArgument(0).valueStream()
                .map(JsonNodes::asText).toList());
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private StackResource resource(String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType("AWS::EC2::LaunchTemplate");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private LaunchTemplate template(String id) {
        LaunchTemplate lt = new LaunchTemplate();
        lt.setLaunchTemplateId(id);
        return lt;
    }

    @Test
    void retainsCapacityReservationPreferenceAndTarget() throws Exception {
        when(ec2.createLaunchTemplate(eq("us-east-1"), eq("my-lt"), any(), any(), any()))
                .thenReturn(template("lt-capacity"));
        JsonNode props = mapper.readTree("""
                {"LaunchTemplateName":"my-lt","LaunchTemplateData":{
                  "ImageId":"ami-test","CapacityReservationSpecification":{
                    "CapacityReservationPreference":"open",
                    "CapacityReservationTarget":{"CapacityReservationId":"cr-0123456789abcdef0"}}}}
                """);

        provisioner.provision(resource("Template"), props, ctx());

        ArgumentCaptor<LaunchTemplateData> data = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), eq("my-lt"), data.capture(), any(), any());
        assertEquals("open", data.getValue().getCapacityReservationSpecification().getCapacityReservationPreference());
        assertEquals("cr-0123456789abcdef0", data.getValue().getCapacityReservationSpecification()
                .getCapacityReservationTarget().getCapacityReservationId());
    }

    @Test
    void readsMetadataOptionsAndCapacityReservationOfSelectedLaunchTemplateData() {
        when(ec2.createLaunchTemplate(eq("us-east-1"), eq("my-lt"), any(), any(), any()))
                .thenReturn(template("lt-selected"));
        JsonNode props = ProvisionContexts.json("""
                {"LaunchTemplateName":"my-lt","LaunchTemplateData":{"Fn::Select":[1,[
                  {"MetadataOptions":{"HttpTokens":"optional"}},
                  {"MetadataOptions":{"HttpTokens":"required","HttpPutResponseHopLimit":2},
                   "CapacityReservationSpecification":{"CapacityReservationPreference":"none"}}]]}}
                """);

        provisioner.provision(resource("Template"), props, ProvisionContexts.standalone(null, null));

        ArgumentCaptor<LaunchTemplateData> data = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), eq("my-lt"), data.capture(), any(), any());
        assertEquals("required", data.getValue().getMetadataOptions().getHttpTokens());
        assertEquals(2, data.getValue().getMetadataOptions().getHttpPutResponseHopLimit());
        assertEquals("none", data.getValue().getCapacityReservationSpecification().getCapacityReservationPreference());
    }

    @Test
    void refusesMalformedInterfaceAddressBeforeCreatingTemplate() throws Exception {
        JsonNode props = mapper.readTree("""
                {"LaunchTemplateData":{"NetworkInterfaces":[{"DeviceIndex":0,"PrivateIpAddress":["10.0.1.50"]}]}}
                """);

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("Template"), props, ctx()));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Property [PrivateIpAddress] expected type: String, found: JSONArray", error.getMessage());

        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    @Test
    void refusesMalformedCapacityReservationDeclarationBeforeCreatingTemplate() throws Exception {
        JsonNode props = mapper.readTree("""
                {"LaunchTemplateName":"my-lt","LaunchTemplateData":{
                  "CapacityReservationSpecification":{"CapacityReservationPreference":["none"]}}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(resource("Template"), props, ctx()));

        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    /** Read under this name, the profile would be one no permission was asked for. */
    @ParameterizedTest
    @ValueSource(strings = {"IamInstanceProfileArn", "iamInstanceProfileArn"})
    void refusesTheNameAnEarlierReleaseSavedTheProfileUnder(String name) {
        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.putObject("LaunchTemplateData").put(name, "arn:aws:iam::000000000000:instance-profile/web");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("Template"), props, ctx()));

        assertEquals("ValidationError", refused.getErrorCode());
        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    @Test
    void setsPhysicalIdAndGetAttAttributes() {
        when(ec2.createLaunchTemplate(eq("us-east-1"), eq("my-lt"), any(), any(), any()))
                .thenReturn(template("lt-abc123"));
        ObjectNode data = mapper.createObjectNode()
                .put("ImageId", "ami-12345678")
                .put("InstanceType", "t3.small");
        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.set("LaunchTemplateData", data);
        StackResource r = resource("Lt");

        provisioner.provision(r, props, ctx());

        assertEquals("lt-abc123", r.getPhysicalId());
        assertEquals("lt-abc123", r.getAttributes().get("LaunchTemplateId"));
        assertEquals("1", r.getAttributes().get("LatestVersionNumber"));
        assertEquals("1", r.getAttributes().get("DefaultVersionNumber"));
    }

    @Test
    void withoutNameGeneratesPhysicalName() {
        when(ec2.createLaunchTemplate(eq("us-east-1"), anyString(), any(), any(), any()))
                .thenReturn(template("lt-gen"));
        StackResource r = resource("Lt");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        verify(ec2).createLaunchTemplate(eq("us-east-1"),
                ArgumentMatchers.matches("my-stack-Lt-[0-9a-f]{12}"), any(), eq(List.of()), isNull());
    }

    @Test
    void updateWithTheSameNamePublishesAVersionInsteadOfANewTemplate() {
        // Creating unconditionally hit InvalidLaunchTemplateName.AlreadyExistsException for an
        // explicitly named template.
        LaunchTemplate existing = template("lt-abc123");
        existing.setLaunchTemplateName("my-lt");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-abc123")), eq(List.of()), any()))
                .thenReturn(List.of(existing));
        when(ec2.createLaunchTemplateVersion(eq("us-east-1"), eq("lt-abc123"), isNull(), isNull(),
                argThat(d -> d != null && "ami-updated".equals(d.getImageId())), isNull()))
                .thenReturn(template("lt-abc123"));

        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.set("LaunchTemplateData", mapper.createObjectNode().put("ImageId", "ami-updated"));
        StackResource r = resource("Lt");
        r.setPhysicalId("lt-abc123");

        provisioner.provision(r, props, ctx());

        assertEquals("lt-abc123", r.getPhysicalId());
        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
        verify(ec2, never()).deleteLaunchTemplate(any(), any(), any());
    }

    @Test
    void updateOfAnUnnamedTemplateKeepsItsGeneratedName() {
        // Regenerating the name on every update minted a second template and orphaned the first.
        LaunchTemplate existing = template("lt-gen");
        existing.setLaunchTemplateName("my-stack-Lt-0123456789ab");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-gen")), eq(List.of()), any()))
                .thenReturn(List.of(existing));
        when(ec2.createLaunchTemplateVersion(eq("us-east-1"), eq("lt-gen"), isNull(), isNull(), any(), any()))
                .thenReturn(template("lt-gen"));

        StackResource r = resource("Lt");
        r.setPhysicalId("lt-gen");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals("lt-gen", r.getPhysicalId());
        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    @Test
    void renamingReplacesTheTemplateAndLeavesTheOldOneToTheCleanup() {
        LaunchTemplate existing = template("lt-old");
        existing.setLaunchTemplateName("old-name");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-old")), eq(List.of()), any()))
                .thenReturn(List.of(existing));
        when(ec2.createLaunchTemplate(eq("us-east-1"), eq("new-name"), any(), any(), any()))
                .thenReturn(template("lt-new"));

        StackResource r = resource("Lt");
        r.setPhysicalId("lt-old");

        provisioner.provision(r, mapper.createObjectNode().put("LaunchTemplateName", "new-name"), ctx());

        assertEquals("lt-new", r.getPhysicalId());
        verify(ec2, never()).deleteLaunchTemplate(any(), any(), any());
    }

    @Test
    void profileGivenOnlyByNameKeepsThatForm() {
        // Normalizing Name into an Arn here is what made
        // aws_launch_template.iam_instance_profile.name never converge: Terraform sets .name and
        // read back .arn. EC2 derives the ARN at launch time instead.
        when(ec2.createLaunchTemplate(any(), any(), any(), any(), any())).thenReturn(template("lt-prof"));
        ObjectNode data = mapper.createObjectNode();
        data.putObject("IamInstanceProfile").put("Name", "my-profile");
        ObjectNode props = mapper.createObjectNode();
        props.set("LaunchTemplateData", data);

        provisioner.provision(resource("Lt"), props, ctx());

        ArgumentCaptor<LaunchTemplateData> captor = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), anyString(), captor.capture(), eq(List.of()), isNull());
        assertEquals("my-profile", captor.getValue().getIamInstanceProfile().getName());
        assertNull(captor.getValue().getIamInstanceProfile().getArn());
    }

    @Test
    void profileArnIsPassedThrough() {
        when(ec2.createLaunchTemplate(any(), any(), any(), any(), any())).thenReturn(template("lt-prof"));
        ObjectNode data = mapper.createObjectNode();
        data.putObject("IamInstanceProfile")
                .put("Arn", "arn:aws:iam::000000000000:instance-profile/explicit");
        data.putArray("SecurityGroupIds").add("sg-1").add("sg-2");
        ObjectNode props = mapper.createObjectNode();
        props.set("LaunchTemplateData", data);

        provisioner.provision(resource("Lt"), props, ctx());

        ArgumentCaptor<LaunchTemplateData> captor = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), anyString(), captor.capture(), eq(List.of()), isNull());
        assertEquals("arn:aws:iam::000000000000:instance-profile/explicit",
                captor.getValue().getIamInstanceProfile().getArn());
        assertNull(captor.getValue().getIamInstanceProfile().getName());
        assertEquals(List.of("sg-1", "sg-2"), captor.getValue().getSecurityGroupIds());
    }

    @Test
    void nestedLaunchFieldsPreserveFalseAndOmittedInterfaceOptions() throws Exception {
        when(ec2.createLaunchTemplate(any(), any(), any(), any(), any())).thenReturn(template("lt-nested"));
        JsonNode props = mapper.readTree("""
                {
                  "LaunchTemplateData": {
                    "ImageId": "ami-12345678",
                    "InstanceType": "t3.micro",
                    "NetworkInterfaces": [
                      {"DeviceIndex": 0, "AssociatePublicIpAddress": false, "SubnetId": "subnet-primary",
                       "Groups": ["sg-primary"], "DeleteOnTermination": false},
                      {"DeviceIndex": 1, "SubnetId": "subnet-secondary"}
                    ],
                    "MetadataOptions": {"HttpTokens": "required", "HttpPutResponseHopLimit": 2},
                    "BlockDeviceMappings": [
                      {"DeviceName": "/dev/xvda", "Ebs": {"VolumeType": "gp3", "VolumeSize": 20,
                       "Iops": 3000, "Throughput": 125, "Encrypted": true, "DeleteOnTermination": false}}
                    ],
                    "TagSpecifications": [
                      {"ResourceType": "instance", "Tags": [{"Key": "Purpose", "Value": "nested-launch"}]}
                    ],
                    "Monitoring": {"Enabled": false}
                  }
                }
                """);

        provisioner.provision(resource("Lt"), props, ctx());

        ArgumentCaptor<LaunchTemplateData> captor = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), anyString(), captor.capture(), eq(List.of()), isNull());
        LaunchTemplateData data = captor.getValue();
        assertEquals(2, data.getNetworkInterfaces().size());
        LaunchTemplateData.NetworkInterface primary = data.primaryNetworkInterface();
        assertEquals(Boolean.FALSE, data.effectiveAssociatePublicIpAddress());
        assertEquals("subnet-primary", primary.getSubnetId());
        assertEquals(List.of("sg-primary"), primary.getGroups());
        assertEquals(Boolean.FALSE, primary.getDeleteOnTermination());
        assertNull(data.getNetworkInterfaces().get(1).getAssociatePublicIpAddress());
        assertEquals("required", data.getMetadataOptions().getHttpTokens());
        assertEquals(2, data.getMetadataOptions().getHttpPutResponseHopLimit());
        LaunchTemplateData.BlockDeviceMapping mapping = data.getBlockDeviceMappings().getFirst();
        assertEquals("/dev/xvda", mapping.getDeviceName());
        assertEquals("gp3", mapping.getEbs().getVolumeType());
        assertEquals(20, mapping.getEbs().getVolumeSize());
        assertEquals(3000, mapping.getEbs().getIops());
        assertEquals(125, mapping.getEbs().getThroughput());
        assertEquals(Boolean.TRUE, mapping.getEbs().getEncrypted());
        assertEquals(Boolean.FALSE, mapping.getEbs().getDeleteOnTermination());
        assertEquals("instance", data.getTagSpecifications().getFirst().getResourceType());
        assertEquals("Purpose", data.getInstanceTags().getFirst().getKey());
        assertEquals("nested-launch", data.getInstanceTags().getFirst().getValue());
        assertEquals(Boolean.FALSE, data.getMonitoring().getEnabled());
    }

    @Test
    void rollbackUpdateDeletesCreatedVersionAndRestoresAttributes() {
        LaunchTemplate existing = template("lt-abc123");
        existing.setLaunchTemplateName("my-lt");
        existing.setLatestVersionNumber("1");
        existing.setDefaultVersionNumber("1");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-abc123")), eq(List.of()), any()))
                .thenReturn(List.of(existing));

        LaunchTemplate updated = template("lt-abc123");
        updated.setLaunchTemplateName("my-lt");
        updated.setLatestVersionNumber("2");
        updated.setDefaultVersionNumber("1");
        when(ec2.createLaunchTemplateVersion(eq("us-east-1"), eq("lt-abc123"), isNull(), isNull(), any(), any()))
                .thenReturn(updated);

        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.set("LaunchTemplateData", mapper.createObjectNode().put("ImageId", "ami-v2"));
        StackResource r = resource("Lt");
        r.setPhysicalId("lt-abc123");

        provisioner.provision(r, props, ctx());
        assertEquals("2", r.getAttributes().get("LatestVersionNumber"));

        boolean rolledBack = provisioner.rollbackUpdate(r);
        assertTrue(rolledBack);
        verify(ec2).deleteLaunchTemplateVersion("us-east-1", "lt-abc123", "2");
        assertEquals("1", r.getAttributes().get("LatestVersionNumber"));
        assertEquals("1", r.getAttributes().get("DefaultVersionNumber"));

        // Second rollback without snapshot should return false
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void aCommittedInPlaceUpdateLeavesNoSnapshotForALaterRollback() {
        LaunchTemplate existing = template("lt-abc123");
        existing.setLaunchTemplateName("my-lt");
        existing.setLatestVersionNumber("1");
        existing.setDefaultVersionNumber("1");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-abc123")), eq(List.of()), any()))
                .thenReturn(List.of(existing));
        LaunchTemplate updated = template("lt-abc123");
        updated.setLaunchTemplateName("my-lt");
        updated.setLatestVersionNumber("2");
        updated.setDefaultVersionNumber("1");
        when(ec2.createLaunchTemplateVersion(eq("us-east-1"), eq("lt-abc123"), isNull(), isNull(), any(), any()))
                .thenReturn(updated);
        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.set("LaunchTemplateData", mapper.createObjectNode().put("ImageId", "ami-v2"));
        StackResource r = resource("Lt");
        r.setPhysicalId("lt-abc123");
        provisioner.provision(r, props, ctx());

        provisioner.completeUpdate(r);

        assertFalse(provisioner.rollbackUpdate(r),
                "the commit spent the snapshot, so a later rollback has nothing to undo");
        verify(ec2, never()).deleteLaunchTemplateVersion("us-east-1", "lt-abc123", "2");
        assertEquals("2", r.getAttributes().get("LatestVersionNumber"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"launchTemplateVersionDoesNotExist", "unexpectedError", "InternalError"})
    void rollbackOnlyToleratesAnAlreadyDeletedVersion(String code) {
        StackResource resource = resource("Lt");
        resource.getAttributes().put("LatestVersionNumber", "2");
        resource.getAttributes().put(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR,
                "{\"region\":\"us-east-1\",\"launchTemplateId\":\"lt-test\","
                        + "\"createdVersion\":\"2\",\"priorLatestVersion\":\"1\",\"priorDefaultVersion\":\"1\"}");
        doThrow(new AwsException(code, "Deletion failed", 400)).when(ec2)
                .deleteLaunchTemplateVersion("us-east-1", "lt-test", "2");
        boolean alreadyGone = "launchTemplateVersionDoesNotExist".equals(code);
        if (alreadyGone) {
            assertTrue(provisioner.rollbackUpdate(resource));
        } else {
            AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
            assertEquals(code, failed.getErrorCode());
        }
        assertEquals(alreadyGone ? "1" : "2", resource.getAttributes().get("LatestVersionNumber"));
        assertEquals(!alreadyGone, resource.getAttributes()
                .containsKey(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR), "kept for ContinueUpdateRollback");
        verify(ec2).deleteLaunchTemplateVersion("us-east-1", "lt-test", "2");
    }

    @Test
    void provisionedUserDataIsDecodedForInstanceLaunch() {
        when(ec2.createLaunchTemplate(any(), any(), any(), any(), any())).thenReturn(template("lt-userdata"));
        String script = "#!/bin/bash\necho from-cfn\n";
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
        ObjectNode data = mapper.createObjectNode().put("UserData", encoded);
        ObjectNode props = mapper.createObjectNode();
        props.set("LaunchTemplateData", data);

        provisioner.provision(resource("Lt"), props, ctx());

        ArgumentCaptor<LaunchTemplateData> captor = ArgumentCaptor.forClass(LaunchTemplateData.class);
        verify(ec2).createLaunchTemplate(eq("us-east-1"), anyString(), captor.capture(), eq(List.of()), isNull());
        assertEquals(encoded, captor.getValue().getEncodedUserData());
        assertEquals(script, captor.getValue().getUserData());
    }

    @Test
    void oversizedGzippedUserDataIsRejectedBeforeTemplateCreation() throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("A".repeat(UserDataPipeline.MAX_DECOMPRESSED_USER_DATA_BYTES + 1)
                    .getBytes(StandardCharsets.UTF_8));
        }
        ObjectNode props = mapper.createObjectNode();
        props.set("LaunchTemplateData", mapper.createObjectNode()
                .put("UserData", Base64.getEncoder().encodeToString(compressed.toByteArray())));

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("Lt"), props, ctx()));
        assertEquals("InvalidParameterValue", error.getErrorCode());
        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    /** Tag has no equals, so a tag list is matched on its one key and value. */
    private static List<Tag> tags(String key, String value) {
        return argThat(tags -> tags.size() == 1 && key.equals(tags.get(0).getKey())
                && value.equals(tags.get(0).getValue()));
    }

    /** A named template with its data, tagged {@code team=core} for the template and {@code stage=dev} for instances. */
    private ObjectNode taggedProps(String versionDescription) {
        ObjectNode props = mapper.createObjectNode().put("LaunchTemplateName", "my-lt");
        props.set("LaunchTemplateData", mapper.createObjectNode().put("ImageId", "ami-v2"));
        if (versionDescription != null) {
            props.put("VersionDescription", versionDescription);
        }
        ArrayNode specs = props.putArray("TagSpecifications");
        specs.addObject().put("ResourceType", "launch-template")
                .putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        specs.addObject().put("ResourceType", "instance")
                .putArray("Tags").addObject().put("Key", "stage").put("Value", "dev");
        return props;
    }

    /** A stored template at version 1 that an update to version 2 replaces, EC2 holding {@code old} and {@code outside}. */
    private StackResource templateAtVersionOne() {
        LaunchTemplate existing = template("lt-abc123");
        existing.setLaunchTemplateName("my-lt");
        existing.setLatestVersionNumber("1");
        existing.setDefaultVersionNumber("1");
        when(ec2.describeLaunchTemplates(eq("us-east-1"), eq(List.of("lt-abc123")), eq(List.of()), any()))
                .thenReturn(List.of(existing));
        LaunchTemplate updated = template("lt-abc123");
        updated.setLaunchTemplateName("my-lt");
        updated.setLatestVersionNumber("2");
        updated.setDefaultVersionNumber("1");
        when(ec2.createLaunchTemplateVersion(eq("us-east-1"), eq("lt-abc123"), isNull(), isNull(), any(), any()))
                .thenReturn(updated);
        when(ec2.describeTags("us-east-1", Map.of("resource-id", List.of("lt-abc123"))))
                .thenReturn(List.of(Map.of("key", "old", "value", "gone"),
                        Map.of("key", "outside", "value", "kept")));
        StackResource r = resource("Lt");
        r.setPhysicalId("lt-abc123");
        r.getAttributes().put(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR, "[\"old\"]");
        return r;
    }

    @Test
    void createTagsTheTemplateAndDescribesItsFirstVersion() {
        when(ec2.createLaunchTemplate(any(), any(), any(), any(), any())).thenReturn(template("lt-tagged"));
        StackResource r = resource("Lt");

        provisioner.provision(r, taggedProps("first"), ctx());

        // Only the launch-template entry tags the template; the instance entry is not its tag.
        verify(ec2).createLaunchTemplate(eq("us-east-1"), eq("my-lt"), any(), tags("team", "core"), eq("first"));
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aTemplateWithoutTagSpecificationsOwnsNoKeysAndTouchesNoTags() {
        StackResource r = templateAtVersionOne();
        r.getAttributes().put(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR, "[]");

        provisioner.provision(r, mapper.createObjectNode().put("LaunchTemplateName", "my-lt"), ctx());

        verify(ec2, never()).createTags(anyString(), any(), any());
        verify(ec2, never()).deleteTags(anyString(), any(), any());
        assertEquals("[]", r.getAttributes().get(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aReservedTagKeyCreatesNoTemplate() {
        ObjectNode props = mapper.createObjectNode();
        props.putArray("TagSpecifications").addObject().put("ResourceType", "launch-template")
                .putArray("Tags").addObject().put("Key", "aws:team").put("Value", "core");

        assertThrows(AwsException.class, () -> provisioner.provision(resource("Lt"), props, ctx()));

        verify(ec2, never()).createLaunchTemplate(any(), any(), any(), any(), any());
    }

    @Test
    void updatePublishesTheVersionDescriptionAndKeepsATagAddedOutsideTheStack() {
        StackResource r = templateAtVersionOne();

        provisioner.provision(r, taggedProps("second"), ctx());

        verify(ec2).createLaunchTemplateVersion(eq("us-east-1"), eq("lt-abc123"), isNull(), isNull(), any(),
                eq("second"));
        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("lt-abc123")), tags("old", "gone"));
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("lt-abc123")), tags("team", "core"));
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aFailedTagWriteDeletesTheVersionTheUpdatePublished() {
        StackResource r = templateAtVersionOne();
        doThrow(new AwsException("InvalidParameterValue", "tag write failed", 400))
                .when(ec2).createTags(eq("us-east-1"), any(), tags("team", "core"));

        assertThrows(AwsException.class, () -> provisioner.provision(r, taggedProps(null), ctx()));

        verify(ec2).deleteLaunchTemplateVersion("us-east-1", "lt-abc123", "2");
        assertEquals("1", r.getAttributes().get("LatestVersionNumber"));
        assertEquals("[\"old\"]", r.getAttributes().get(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackPutsBackTheTagsAnUpdateChanged() {
        StackResource r = templateAtVersionOne();
        provisioner.provision(r, taggedProps(null), ctx());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).deleteLaunchTemplateVersion("us-east-1", "lt-abc123", "2");
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("lt-abc123")), tags("old", "gone"));
        assertEquals("[\"old\"]", r.getAttributes().get(Ec2LaunchTemplateCfnProvisioner.TAG_KEYS_ATTR));
        assertEquals("1", r.getAttributes().get("LatestVersionNumber"));
    }

    @Test
    void aFailedRollbackKeepsTheSnapshotForARetry() {
        StackResource r = templateAtVersionOne();
        provisioner.provision(r, taggedProps(null), ctx());
        doThrow(new AwsException("InternalError", "delete failed", 500)).doNothing().when(ec2)
                .deleteLaunchTemplateVersion("us-east-1", "lt-abc123", "2");

        assertEquals("delete failed",
                assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)).getMessage());

        assertTrue(r.getAttributes().containsKey(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("1", r.getAttributes().get("LatestVersionNumber"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR));
    }
}
