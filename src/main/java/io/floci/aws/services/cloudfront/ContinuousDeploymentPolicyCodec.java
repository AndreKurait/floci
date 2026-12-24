package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.services.cloudfront.model.ContinuousDeploymentPolicy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps how a continuous deployment policy says which requests go to the staging distribution; Floci sends none there.
 */
final class ContinuousDeploymentPolicyCodec {

    private static final Map<String, String> CONFIG_OF_TYPE = Map.of("SingleWeight", "SingleWeightConfig",
            "SingleHeader", "SingleHeaderConfig");

    private ContinuousDeploymentPolicyCodec() {
    }

    static ContinuousDeploymentPolicy parse(String body) {
        ContinuousDeploymentPolicy policy = new ContinuousDeploymentPolicy();
        policy.setEnabled("true".equalsIgnoreCase(XmlParser.extractFirst(body, "Enabled", "false")));
        policy.setStagingDistributionDnsNames(XmlParser.extractAll(body, "DnsName"));
        XmlElement root = XmlParser.parseDocumentElementTree(body);
        XmlElement traffic = root == null ? null : root.child("TrafficConfig");
        policy.setTrafficConfig(traffic == null ? null : members(traffic));
        return policy;
    }

    /** Refuses a type of traffic without the configuration of that type. */
    static void validate(ContinuousDeploymentPolicy policy) {
        Map<String, Object> traffic = policy.getTrafficConfig();
        if (traffic == null) {
            return;
        }
        String config = CONFIG_OF_TYPE.get(String.valueOf(traffic.get("Type")));
        if (config == null || !(traffic.get(config) instanceof Map)) {
            throw new AwsException("InvalidArgument", "TrafficConfig needs the Type SingleWeight with a "
                    + "SingleWeightConfig, or the Type SingleHeader with a SingleHeaderConfig.", 400);
        }
    }

    private static Map<String, Object> members(XmlElement element) {
        Map<String, Object> members = new LinkedHashMap<>();
        for (XmlElement child : element.children()) {
            members.put(child.name(), child.children().isEmpty() ? child.rawText() : members(child));
        }
        return members;
    }

    static void serialize(XmlBuilder xml, ContinuousDeploymentPolicy policy) {
        List<String> names = policy.getStagingDistributionDnsNames();
        int count = names == null ? 0 : names.size();
        xml.start("StagingDistributionDnsNames").elem("Quantity", count);
        if (count > 0) {
            xml.start("Items");
            names.forEach(name -> xml.elem("DnsName", name));
            xml.end("Items");
        }
        xml.end("StagingDistributionDnsNames").elem("Enabled", policy.isEnabled());
        if (policy.getTrafficConfig() != null) {
            serialize(xml, "TrafficConfig", policy.getTrafficConfig());
        }
    }

    private static void serialize(XmlBuilder xml, String name, Object value) {
        if (value instanceof Map<?, ?> members) {
            xml.start(name);
            members.forEach((member, held) -> serialize(xml, String.valueOf(member), held));
            xml.end(name);
        } else {
            xml.elem(name, String.valueOf(value));
        }
    }
}
