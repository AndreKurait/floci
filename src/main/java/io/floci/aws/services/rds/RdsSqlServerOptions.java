package io.floci.aws.services.rds;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The server collations, the local time zones and the processor features that RDS for SQL Server supports, vendored by
 * {@code tools/aws/fetch_rds_sqlserver_options.py}.
 */
final class RdsSqlServerOptions {

    /** The CPU cores a DB instance class has and can be given, with its threads per core. */
    record Processor(int coreCount, int threadsPerCore, List<Integer> validCoreCounts) {
    }

    /**
     * @param collations a description of each collation, by its name
     * @param timeZones the IANA name of each time zone, by the Windows name RDS knows it by
     * @param processorFeatures the processor of each class that can be given other features
     */
    private record Options(String defaultCollation, Map<String, String> collations, Map<String, String> timeZones,
                           Map<String, Processor> processorFeatures) {
    }

    private static final Options OPTIONS = VendoredResources.read("aws/rds-sqlserver-options.json",
            "RDS for SQL Server options", input -> {
                JsonNode read = JacksonConfig.jsonMapper().readTree(input);
                return new Options(JsonNodes.asText(read.path("defaultCollation")),
                        byName(read.path("collations"), JsonNodes::asText),
                        byName(read.path("timeZones"), JsonNodes::asText),
                        byName(read.path("processorFeatures"), processor -> new Processor(
                                processor.path("coreCount").asInt(), processor.path("threadsPerCore").asInt(),
                                processor.path("validCoreCounts").valueStream().map(JsonNode::asInt).toList())));
            });

    private RdsSqlServerOptions() {
    }

    private static <T> Map<String, T> byName(JsonNode node, Function<JsonNode, T> value) {
        Map<String, T> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            values.put(entry.getKey(), value.apply(entry.getValue()));
        }
        return Collections.unmodifiableMap(values);
    }

    static String defaultCollation() {
        return OPTIONS.defaultCollation();
    }

    static Map<String, String> collations() {
        return OPTIONS.collations();
    }

    static Map<String, String> timeZones() {
        return OPTIONS.timeZones();
    }

    static Optional<Processor> processorOf(String instanceClass) {
        return Optional.ofNullable(instanceClass).map(OPTIONS.processorFeatures()::get);
    }
}
