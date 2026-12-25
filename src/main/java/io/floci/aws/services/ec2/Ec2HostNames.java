package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.LaunchTemplateData.PrivateDnsNameOptions;
import io.floci.aws.services.ec2.model.Subnet;
import jakarta.ws.rs.core.MultivaluedMap;

/**
 * The private host names of instances. Each has two: its IP name, after its private IPv4 address, which always resolves
 * to that address, and its resource name, after its ID, which resolves to what its options say. The hostname type picks
 * the one that is its private DNS name (AWS's page "Hostname types").
 */
final class Ec2HostNames {

    static final String IP_NAME = "ip-name";
    static final String RESOURCE_NAME = "resource-name";

    private Ec2HostNames() {
    }

    /** The options a request gives under {@code prefix}, or null where it gives none. */
    static PrivateDnsNameOptions read(MultivaluedMap<String, String> request, String prefix) {
        if (!Ec2QueryProtocol.anyParamStartsWith(request, prefix)) {
            return null;
        }
        PrivateDnsNameOptions options = new PrivateDnsNameOptions();
        options.setHostnameType(request.getFirst(prefix + "HostnameType"));
        options.setEnableResourceNameDnsARecord(
                Ec2QueryProtocol.boolParam(request, prefix + "EnableResourceNameDnsARecord"));
        options.setEnableResourceNameDnsAAAARecord(
                Ec2QueryProtocol.boolParam(request, prefix + "EnableResourceNameDnsAAAARecord"));
        return options;
    }

    /** {@code own} with what it leaves out taken from {@code defaults}; either may be null, as is the result of both. */
    static PrivateDnsNameOptions over(PrivateDnsNameOptions defaults, PrivateDnsNameOptions own) {
        if (defaults == null || own == null) {
            return own == null ? defaults : own;
        }
        PrivateDnsNameOptions merged = new PrivateDnsNameOptions();
        merged.setHostnameType(Ec2QueryProtocol.isSet(own.getHostnameType()) ? own.getHostnameType()
                : defaults.getHostnameType());
        merged.setEnableResourceNameDnsARecord(own.getEnableResourceNameDnsARecord() != null
                ? own.getEnableResourceNameDnsARecord() : defaults.getEnableResourceNameDnsARecord());
        merged.setEnableResourceNameDnsAAAARecord(own.getEnableResourceNameDnsAAAARecord() != null
                ? own.getEnableResourceNameDnsAAAARecord() : defaults.getEnableResourceNameDnsAAAARecord());
        return merged;
    }

    /** What an instance launched into {@code subnet} gets: "The options default to the configurations of the subnet". */
    static PrivateDnsNameOptions atLaunch(PrivateDnsNameOptions own, Subnet subnet) {
        PrivateDnsNameOptions defaults = options(IP_NAME, false, false);
        if (subnet != null) {
            defaults = over(defaults, options(subnet.getPrivateDnsHostnameTypeOnLaunch(),
                    subnet.isEnableResourceNameDnsARecordOnLaunch(),
                    subnet.isEnableResourceNameDnsAAAARecordOnLaunch()));
        }
        return over(defaults, own);
    }

    /** The options {@code instance} has; one stored before they were kept has the defaults. */
    static PrivateDnsNameOptions of(Instance instance) {
        return over(options(IP_NAME, false, false), instance.getPrivateDnsNameOptions());
    }

    private static PrivateDnsNameOptions options(String hostnameType, boolean aRecord, boolean aaaaRecord) {
        PrivateDnsNameOptions options = new PrivateDnsNameOptions();
        options.setHostnameType(hostnameType);
        options.setEnableResourceNameDnsARecord(aRecord);
        options.setEnableResourceNameDnsAAAARecord(aaaaRecord);
        return options;
    }

    static void requireType(String hostnameType, String parameter) {
        if (Ec2QueryProtocol.isSet(hostnameType) && !IP_NAME.equals(hostnameType)
                && !RESOURCE_NAME.equals(hostnameType)) {
            throw new AwsException("InvalidParameterValue", "Value (" + hostnameType + ") for parameter " + parameter
                    + " is invalid. Expected: ip-name or resource-name.", 400);
        }
    }

    /** The private DNS name {@code instance} has with its options, its ID, address and Region set before. */
    static String privateDnsName(Instance instance) {
        return RESOURCE_NAME.equals(of(instance).getHostnameType())
                ? instance.getInstanceId() + "." + AwsRegions.ec2PrivateDnsDomain(instance.getRegion())
                : AwsRegions.ec2PrivateIpDnsName(instance.getPrivateIpAddress(), instance.getRegion());
    }
}
