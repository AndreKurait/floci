package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves EC2 names and attachments and reads the tags of the resource an ARN names. */
@ApplicationScoped
public class Ec2StoredResourceArns implements StoredResourceArns {

    private final Ec2Service ec2;
    private final RegionResolver regionResolver;

    @Inject
    public Ec2StoredResourceArns(Ec2Service ec2, RegionResolver regionResolver) {
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "ec2";
    }

    @Override
    public Map<String, String> storedTags(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String[] parts = arn.resource().split("/", 2);
        if (!"ec2".equals(arn.service()) || parts.length != 2 || parts[1].isEmpty()
                || resource.contains("*") || resource.contains("?")) {
            return Map.of();
        }
        String account = arn.accountId().isEmpty() ? regionResolver.getAccountId() : arn.accountId();
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        if (Ec2ResourceType.INSTANCE.stem().equals(parts[0]) || parts[1].startsWith("i-")) {
            AwsArnUtils.Arn resolved = AwsArnUtils.Arn.of("ec2", region, account, arn.resource());
            return arn.partition().equals(resolved.partition())
                    ? ec2.storedInstanceTags(resolved.toString()) : Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : ec2.resourceTags(account, region, parts[1])) {
            tags.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
        }
        return tags;
    }

    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if ((Ec2ResourceType.INSTANCE.stem().equals(type) || Ec2ResourceType.NETWORK_INTERFACE.stem().equals(type))
                && names.size() == 1) {
            Ec2ResourceType resourceType = Ec2ResourceType.INSTANCE.stem().equals(type)
                    ? Ec2ResourceType.INSTANCE : Ec2ResourceType.NETWORK_INTERFACE;
            return ec2.networkInterfaceAttachmentArns(region, names.getFirst()).stream()
                    .filter(arn -> AwsArnUtils.parse(arn).resource().startsWith(resourceType.prefix()))
                    .findFirst();
        }
        return find(type, names, region);
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Ec2ResourceType.LAUNCH_TEMPLATE.stem().equals(type) && names.size() == 1
                ? ec2.findLaunchTemplateArn(region, names.getFirst()) : Optional.empty();
    }
}
