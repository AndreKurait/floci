package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestResources;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides whether a role may read the source a service polls as it, a pipe's or an event source mapping's: the role
 * has to be allowed each action the service's guide asks for, on the resource of the source the action acts on
 * ({@link RoleResourceAccessAuthorizer}).
 */
@ApplicationScoped
public class SourceReadAuthorizer {

    /** Why a role may not read a source, with the action it lacks, null where it is not for want of one. */
    public record Refusal(String action, String reason) {
    }

    /** Why the role may not perform {@code action} on {@code resource} in {@code region}, or nothing when it may. */
    @FunctionalInterface
    private interface RoleCheck {
        Optional<String> refusal(String action, String resource, String region);
    }

    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public SourceReadAuthorizer(RoleResourceAccessAuthorizer roleAccess) {
        this.roleAccess = roleAccess;
    }

    /**
     * Why {@code roleArn} may not read {@code source}, or empty when it may.
     *
     * @param resources the ARNs of what is read of the source: its own, and that of the stream a Kinesis consumer reads
     * @param needed    the actions the role needs, by the resource type each acts on; none refuses the source, as
     *                  nothing then says what to check
     */
    public Optional<Refusal> refusal(String roleArn, String source, Collection<String> resources,
                                     Map<String, List<String>> needed) {
        return refusal(roleArn, source, resources, needed, (action, resource, region) ->
                roleAccess.failClosedResourceRefusal(roleArn, action, resource, region, Map.of()));
    }

    /**
     * As {@link #refusal(String, String, Collection, Map)}, for a mapping's poll of {@code queueArn}
     * ({@link RoleResourceAccessAuthorizer#pollRefusal}).
     */
    public Optional<Refusal> pollRefusal(String roleArn, String queueArn, Map<String, List<String>> needed) {
        return refusal(roleArn, queueArn, List.of(queueArn), needed, (action, queue, region) ->
                roleAccess.pollRefusal(roleArn, action, queue, region));
    }

    private static Optional<Refusal> refusal(String roleArn, String source, Collection<String> resources,
                                             Map<String, List<String>> needed, RoleCheck check) {
        Optional<String> unusable = unusable(AwsArnUtils.parse(roleArn).partition(), source);
        if (unusable.isPresent()) {
            return Optional.of(new Refusal(null, unusable.get()));
        }
        AwsArnUtils.Arn read = AwsArnUtils.parse(source);
        boolean checked = false;
        for (Map.Entry<String, List<String>> type : needed.entrySet()) {
            for (String resource : resources) {
                if (!isOwnType(read.service(), type.getKey(), resource, resources)) {
                    continue;
                }
                for (String action : type.getValue()) {
                    Optional<String> refusal = check.refusal(action, resource, read.region());
                    if (refusal.isPresent()) {
                        return Optional.of(new Refusal(action, refusal.get()));
                    }
                    checked = true;
                }
            }
        }
        return checked ? Optional.empty()
                : Optional.of(new Refusal(null, "Nothing says what a role needs to read " + source + "."));
    }

    /**
     * Whether {@code resource} is of {@code type}. The ARN of a stream's consumer fits the format of a stream's too, so
     * one that continues the ARN of another of {@code resources} of the type is not: that other one is asked for.
     */
    private static boolean isOwnType(String service, String type, String resource, Collection<String> resources) {
        return RequestResources.isOfType(service, type, resource)
                && resources.stream().noneMatch(other -> resource.startsWith(other + "/")
                        && RequestResources.isOfType(service, type, other));
    }

    /**
     * Why a role of {@code partition} cannot be used on what {@code arn} names, or empty when it can: the ARN is of
     * another partition, or names no Region or account. The service would then use the resource of the role's own
     * partition, Region or account, whose policies the role was not checked against.
     */
    public static Optional<String> unusable(String partition, String arn) {
        AwsArnUtils.Arn used = AwsArnUtils.parse(arn);
        if (!partition.equals(used.partition())) {
            return Optional.of(arn + " is not of the partition " + partition + ".");
        }
        return used.region().isEmpty() || used.accountId().isEmpty()
                ? Optional.of(arn + " does not name a Region and an account.") : Optional.empty();
    }
}
