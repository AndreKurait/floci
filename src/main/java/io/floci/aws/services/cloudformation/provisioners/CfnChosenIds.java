package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.KeyedSetting;
import io.floci.aws.core.common.AwsException;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The physical ids that {@code floci.services.cloudformation.physical-ids} gives to single resources of a stack. A type
 * can have one when its service asks {@link io.floci.aws.core.common.ChosenResourceId} for new ids.
 */
final class CfnChosenIds {

    private static final String SETTING = "floci.services.cloudformation.physical-ids";
    private static final Map<String, String> PREFIXES = Map.of(
            "AWS::EC2::EIP", "",
            "AWS::EC2::PrefixList", "pl-",
            "AWS::EC2::VPC", "vpc-",
            "AWS::EC2::Subnet", "subnet-",
            "AWS::EC2::SecurityGroup", "sg-",
            "AWS::KMS::Key", "");

    private final EmulatorConfig config;

    /** Without a configuration, as in a dispatcher built by hand, no resource has a chosen id. */
    CfnChosenIds(EmulatorConfig config) {
        this.config = config;
    }

    /** The id chosen for a resource that is about to be created, or null. */
    String of(String resourceType, String accountId, String region, String stackName, String logicalId) {
        List<String> entries = config == null ? List.of()
                : config.services().cloudformation().physicalIds().orElse(List.of());
        if (entries.isEmpty()) {
            return null;
        }
        String id = KeyedSetting.parse(SETTING, "ACCOUNT/REGION/STACK/LOGICAL_ID", entries)
                .get(String.join("/", accountId, region, stackName, logicalId));
        if (id == null) {
            return null;
        }
        String prefix = PREFIXES.get(resourceType);
        if (prefix == null || !id.startsWith(prefix)) {
            throw new AwsException("ValidationError", SETTING + " cannot give a resource of type " + resourceType
                    + " the id " + id + ". It takes ids for " + String.join(", ", new TreeSet<>(PREFIXES.keySet()))
                    + ".", 400);
        }
        return id;
    }
}
