package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The resource types the Resource Groups user guide says a group can have, with the ARN formats of each, as
 * {@code tools/aws/regen_resource_groups_types.py} vendored them.
 *
 * @see <a href="https://docs.aws.amazon.com/ARG/latest/userguide/supported-resources.html">Resource types you can use
 *      with AWS Resource Groups and Tag Editor</a>
 */
final class ResourceGroupsTypes {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)}");
    private static final Set<String> SCOPE = Set.of("Partition", "Region", "Account");

    private record Type(String name, Set<String> groups, List<String> arns) {}

    /** One ARN format of a type, and how much of it is text that no variable stands for. */
    private record Format(String type, String arn, int literal) {}

    private static final Map<String, Type> TYPES = read();
    private static final Map<String, List<Format>> TAGGED = tagged();

    private ResourceGroupsTypes() {
    }

    private static Map<String, Type> read() {
        return VendoredResources.read("aws/resource-groups-types.json", "resource group types", in -> {
            Map<String, Type> types = new HashMap<>();
            JsonNode vendored = JacksonConfig.jsonMapper().readTree(in).path("types");
            for (Map.Entry<String, JsonNode> type : vendored.properties()) {
                types.put(type.getKey(), new Type(type.getKey(),
                        Set.copyOf(texts(type.getValue().path("groups"))), texts(type.getValue().path("arns"))));
            }
            return Map.copyOf(types);
        });
    }

    private static List<String> texts(JsonNode values) {
        return values.valueStream().map(JsonNode::stringValue).toList();
    }

    private static Map<String, List<Format>> tagged() {
        Map<String, List<Format>> formats = new HashMap<>();
        TYPES.values().stream().filter(type -> type.groups().contains("tags")).forEach(type -> type.arns()
                .forEach(arn -> formats.computeIfAbsent(AwsArnUtils.parse(arn).service(), service -> new ArrayList<>())
                        .add(new Format(type.name(), arn, VARIABLE.matcher(arn).replaceAll("").length()))));
        return formats;
    }

    /**
     * The types {@code arn} can be the ARN of a resource of, of those a group defined by tags can have. The format that
     * says the most of the ARN tells the type: a load balancer's of version 2 is one of the classic format too. More
     * than one type is left where AWS writes their ARNs alike, as those of an alias and a version of a function.
     */
    static Set<String> of(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return Set.of();
        }
        List<Format> described = TAGGED.getOrDefault(AwsArnUtils.parse(arn).service(), List.of()).stream()
                .filter(format -> RequestResources.describes(format.arn(), arn)).toList();
        int most = described.stream().mapToInt(Format::literal).max().orElse(0);
        return Set.copyOf(described.stream().filter(format -> format.literal() == most).map(Format::type).toList());
    }

    /**
     * The ARN of a resource of a stack, when a group defined by a stack can have its type: its physical ID or the
     * attribute that is an ARN of the type, or the ARN its physical ID completes.
     */
    static Optional<String> arn(String type, String physicalId, Stream<String> attributes, String region,
                                String account) {
        Type member = TYPES.get(type);
        if (member == null || !member.groups().contains("stack") || physicalId == null) {
            return Optional.empty();
        }
        // The ARN of what a resource has, as a table's stream, can be one of the resource's own format too.
        Optional<String> known = Stream.concat(Stream.of(physicalId), attributes)
                .filter(AwsArnUtils::isArn)
                .filter(arn -> member.arns().stream().anyMatch(format -> RequestResources.describes(format, arn)))
                .min(Comparator.comparingInt(String::length));
        return known.isPresent() || member.arns().size() > 1 || AwsArnUtils.isArn(physicalId) ? known
                : completed(member.arns().getFirst(), physicalId, region, account);
    }

    private static Optional<String> completed(String format, String physicalId, String region, String account) {
        List<String> own = VARIABLE.matcher(format).results().map(variable -> variable.group(1))
                .filter(variable -> !SCOPE.contains(variable)).toList();
        if (own.size() > 1) {
            return Optional.empty();
        }
        Map<String, String> values = Map.of("Partition", AwsRegions.partitionFor(region), "Region", region,
                "Account", account);
        // A parameter's name may begin with the slash that its ARN has once.
        String name = physicalId.startsWith("/") ? physicalId.substring(1) : physicalId;
        return Optional.of(VARIABLE.matcher(format).replaceAll(variable -> Matcher.quoteReplacement(
                values.getOrDefault(variable.group(1), name))));
    }
}
