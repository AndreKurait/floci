package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeLaunchTemplateVersions refuses a filter name the API reference does not list and answers the names it
 * documents from what each version stores, so a lookup by image, instance type or default version returns only the
 * versions that match, and a name Floci stores no value for, or a filter without values, matches no version.
 */
class Ec2DescribeLaunchTemplateVersionsFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String PROFILE_ARN = "arn:aws:iam::123456789012:instance-profile/web-role";
    private static final String GROUP_ARN = "arn:aws:resource-groups:us-east-1:123456789012:group/hosts";
    // The Filter.N list of the API reference for DescribeLaunchTemplateVersions.
    private static final Set<String> DOCUMENTED = Set.of(
            "create-time", "ebs-optimized", "http-endpoint", "http-protocol-ipv4", "host-resource-group-arn",
            "http-tokens", "iam-instance-profile", "image-id", "instance-type", "is-default-version", "kernel-id",
            "license-configuration-arn", "network-card-index", "ram-disk-id");

    private final Ec2Service service = mockModeService();

    private LaunchTemplate web;
    private LaunchTemplate batch;

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    /** Version 1 of web stores every field a filter reads; version 2 stores an image and a type only. */
    private void createTemplates() {
        LaunchTemplateData first = new LaunchTemplateData();
        first.setImageId("ami-0a1b2c3d4e5f60001");
        first.setInstanceType("t3.micro");
        first.setEbsOptimized(true);
        first.setKernelId("aki-0123456789abcdef0");
        first.setRamDiskId("ari-0123456789abcdef0");
        LaunchTemplateData.MetadataOptions metadata = new LaunchTemplateData.MetadataOptions();
        metadata.setHttpTokens("required");
        metadata.setHttpEndpoint("enabled");
        first.setMetadataOptions(metadata);
        LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
        placement.setHostResourceGroupArn(GROUP_ARN);
        first.setPlacement(placement);
        first.setIamInstanceProfile(new LaunchTemplateData.IamInstanceProfile(PROFILE_ARN, null));
        LaunchTemplateData.NetworkInterface networkInterface = new LaunchTemplateData.NetworkInterface();
        networkInterface.setNetworkCardIndex(1);
        first.setNetworkInterfaces(List.of(networkInterface));
        web = service.createLaunchTemplate(REGION, "web-template", first, List.of());

        LaunchTemplateData second = new LaunchTemplateData();
        second.setImageId("ami-0a1b2c3d4e5f60002");
        second.setInstanceType("m5.large");
        service.createLaunchTemplateVersion(REGION, web.getLaunchTemplateId(), null, null, second);

        LaunchTemplateData other = new LaunchTemplateData();
        other.setImageId("ami-0a1b2c3d4e5f60003");
        other.setInstanceType("t3.micro");
        batch = service.createLaunchTemplate(REGION, "batch-template", other, List.of());
    }

    /** The version numbers of web that the filter lets through, over every stored version. */
    private List<String> webVersions(List<Map.Entry<String, List<String>>> filters) {
        return service.describeLaunchTemplateVersions(REGION, web.getLaunchTemplateId(), null, List.of(), null, null,
                filters).stream().map(LaunchTemplate::getLatestVersionNumber).toList();
    }

    private List<String> webVersions(String name, String... values) {
        return webVersions(filter(name, values));
    }

    @Test
    void everyDocumentedNameIsAcceptedAndNoOtherIs() {
        createTemplates();
        for (String name : DOCUMENTED) {
            webVersions(name, "x");
        }
        assertEquals(DOCUMENTED, Ec2Service.DESCRIBE_LAUNCH_TEMPLATE_VERSIONS_FILTER_NAMES);
    }

    @Test
    void aNameTheApiDoesNotListIsRefusedInsteadOfListingEveryVersion() {
        createTemplates();
        for (String name : List.of("launch-template-id", "launch-template-name", "tag:env", "tag-key",
                "version-number", "no-such-filter")) {
            AwsException refused = assertThrows(AwsException.class, () -> webVersions(name, "x"));
            assertEquals("InvalidParameterValue", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(name), refused.getMessage());
        }
    }

    @Test
    void theImageAndInstanceTypeFiltersKeepOnlyTheVersionsThatStoreThem() {
        createTemplates();

        assertEquals(List.of("1"), webVersions("image-id", "ami-0a1b2c3d4e5f60001"));
        assertEquals(List.of("1", "2"), webVersions("image-id", "ami-*"));
        assertEquals(List.of("2"), webVersions("image-id", "ami-0a1b2c3d4e5f60001x", "ami-0a1b2c3d4e5f60002"));
        assertEquals(List.of(), webVersions("image-id", "ami-0ffffffffffffffff"));
        assertEquals(List.of("1"), webVersions("instance-type", "t3.micro"));
        assertEquals(List.of("2"), webVersions("instance-type", "m5.*"));
        assertEquals(List.of(), webVersions("instance-type", "c7g.large"));
    }

    @Test
    void theFieldsAVersionStoresAreAnsweredFromThatVersion() {
        createTemplates();

        assertEquals(List.of("1"), webVersions("ebs-optimized", "true"));
        assertEquals(List.of(), webVersions("ebs-optimized", "false"));
        assertEquals(List.of("1"), webVersions("kernel-id", "aki-0123456789abcdef0"));
        assertEquals(List.of(), webVersions("kernel-id", "aki-0000000000000000"));
        assertEquals(List.of("1"), webVersions("ram-disk-id", "ari-*"));
        assertEquals(List.of("1"), webVersions("http-tokens", "required"));
        assertEquals(List.of(), webVersions("http-tokens", "optional"));
        assertEquals(List.of("1"), webVersions("http-endpoint", "enabled"));
        assertEquals(List.of(), webVersions("http-endpoint", "disabled"));
        assertEquals(List.of("1"), webVersions("host-resource-group-arn", GROUP_ARN));
        assertEquals(List.of(), webVersions("host-resource-group-arn", GROUP_ARN + "-other"));
        assertEquals(List.of("1"), webVersions("iam-instance-profile", PROFILE_ARN));
        assertEquals(List.of(), webVersions("iam-instance-profile", "arn:aws:iam::123456789012:instance-profile/x"));
        assertEquals(List.of("1"), webVersions("network-card-index", "1"));
        assertEquals(List.of(), webVersions("network-card-index", "0"));
    }

    @Test
    void theDefaultVersionFilterFollowsTheDefaultVersionOfTheTemplate() {
        createTemplates();

        assertEquals(List.of("1"), webVersions("is-default-version", "true"));
        assertEquals(List.of("2"), webVersions("is-default-version", "false"));

        service.modifyLaunchTemplate(REGION, web.getLaunchTemplateId(), null, "2");

        assertEquals(List.of("2"), webVersions("is-default-version", "true"));
        assertEquals(List.of("1"), webVersions("is-default-version", "false"));
    }

    @Test
    void theCreateTimeFilterMatchesTheTimeTheVersionReports() {
        createTemplates();
        String createdAt = Ec2Service.ISO_FMT.format(web.getCreateTime());

        assertEquals(List.of("1", "2"), webVersions("create-time", createdAt));
        assertEquals(List.of("1", "2"), webVersions("create-time", createdAt.substring(0, 4) + "-*"));
        assertEquals(List.of(), webVersions("create-time", "1999-*"));
    }

    @Test
    void aNameFlociStoresNoValueForAndAFilterWithoutValuesMatchNothing() {
        createTemplates();

        assertEquals(List.of(), webVersions("http-protocol-ipv4", "enabled"));
        assertEquals(List.of(), webVersions("http-protocol-ipv4", "*"));
        assertEquals(List.of(), webVersions("license-configuration-arn", "*"));
        for (String name : DOCUMENTED) {
            assertEquals(List.of(), webVersions(name), name);
        }
    }

    @Test
    void everyFilterMustAdmitTheVersion() {
        createTemplates();
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("image-id", List.of("ami-0a1b2c3d4e5f60001")),
                new SimpleEntry<>("instance-type", List.of("t3.micro")));
        assertEquals(List.of("1"), webVersions(filters));

        assertEquals(List.of(), webVersions(List.of(
                new SimpleEntry<>("image-id", List.of("ami-0a1b2c3d4e5f60001")),
                new SimpleEntry<>("instance-type", List.of("m5.large")))));
    }

    @Test
    void theLatestVersionOfEveryTemplateIsFilteredAcrossTemplates() {
        createTemplates();

        List<String> ids = service.describeLaunchTemplateVersions(REGION, null, null, List.of("$Latest"), null, null,
                filter("instance-type", "t3.micro")).stream().map(LaunchTemplate::getLaunchTemplateId).toList();

        assertEquals(List.of(batch.getLaunchTemplateId()), ids);
    }

    @Test
    void noFiltersListsEveryVersionAsBefore() {
        createTemplates();

        assertEquals(List.of("1", "2"), webVersions(List.of()));
        assertEquals(List.of("1", "2"), service.describeLaunchTemplateVersions(
                REGION, web.getLaunchTemplateId(), null, List.of(), null, null, null).stream()
                .map(LaunchTemplate::getLatestVersionNumber).toList());
    }
}
