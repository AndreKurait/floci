package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.TaggingApiActions;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The check of each resource a Resource Groups Tagging API write names: "In addition to the tag:TagResources
 * permission required by this operation, you must also have the tagging permission defined by the service that
 * created the resource". {@link IamEnforcementFilter} has checked the operation's own action on {@code *}, the only
 * resource the {@code tag} namespace takes; this checks, for each ARN, the action the authorized-actions table gives
 * the operation on each entry ({@link IamAuthorizedActions#perEntry}), chosen by the ARN's resource type from the
 * tagging API action table ({@link TaggingApiActions}): any one of the type's candidates, each with the request-tag
 * keys the Service Reference gives it and the resource's own, and every action the type also needs. A refusal is the
 * ARN's entry of {@code FailedResourcesMap}, as AWS's {@code FailureInfo} gives it for this missing permission
 * ("AccessDeniedException - This can mean that you need permission to call the tagging operations in the AWS service
 * that contains the resource"), with IAM's own sentence.
 *
 * <p>A resource whose permission the tables do not give is never allowed on the operation's own action alone: a type
 * the tagging API does not tag is answered {@code InternalServiceException}, which {@code FailureInfo} gives for "the
 * resource type in the request is not supported", and any other as {@code AccessDeniedException}. Nothing is checked
 * with IAM enforcement off, nor for a caller the filter lets act unchecked ({@link IamEnforcementFilter#checksCaller}).
 * The caller is the one the filter verified, found by the request's credential.
 */
@ApplicationScoped
public class ResourceGroupsTaggingAuthorizer {

    static final String UNKNOWN_PERMISSION = "Floci cannot determine the permission the owning service requires to "
            + "tag this resource, so it was not tagged.";
    static final String NOT_SUPPORTED = "The resource type is not supported by the Resource Groups Tagging API.";

    private final IamEnforcementFilter filter;

    @Inject
    public ResourceGroupsTaggingAuthorizer(IamEnforcementFilter filter) {
        this.filter = filter;
    }

    /** The check of each ARN a TagResources request signed by {@code authorization} names, writing {@code tags}. */
    ResourceGroupsTaggingService.ArnAuthorizer forTagging(String authorization, Map<String, String> tags) {
        return authorizer(authorization, "tag:TagResources", tags, null);
    }

    /** The check of each ARN an UntagResources request signed by {@code authorization} names, removing {@code keys}. */
    ResourceGroupsTaggingService.ArnAuthorizer forUntagging(String authorization, List<String> keys) {
        return authorizer(authorization, "tag:UntagResources", null, keys);
    }

    private ResourceGroupsTaggingService.ArnAuthorizer authorizer(String authorization, String operation,
                                                                  Map<String, String> tags, List<String> keys) {
        if (!filter.checksCaller(authorization)) {
            return ResourceGroupsTaggingService.ArnAuthorizer.NONE;
        }
        List<TaggingApiActions.Side> sides = IamAuthorizedActions.perEntry(operation).stream()
                .map(IamAuthorizedActions.PerEntry::byResourceType)
                .map(TaggingApiActions.Side::of)
                .filter(Objects::nonNull)
                .toList();
        return arn -> {
            // A table regenerated without the operation's per-entry row says nothing a resource needs: refuse it.
            if (sides.isEmpty()) {
                return Optional.of(unknown());
            }
            for (TaggingApiActions.Side side : sides) {
                Optional<AwsException> refused = refusal(authorization, TaggingApiActions.needed(arn, side), tags,
                        keys);
                if (refused.isPresent()) {
                    return refused;
                }
            }
            return Optional.empty();
        };
    }

    private Optional<AwsException> refusal(String authorization, TaggingApiActions.Needed needed,
                                           Map<String, String> tags, List<String> keys) {
        if (needed.refusal() == TaggingApiActions.Refusal.NOT_TAGGABLE) {
            return Optional.of(new AwsException("InternalServiceException", NOT_SUPPORTED, 500));
        }
        if (needed.refusal() != null) {
            return Optional.of(unknown());
        }
        // Any one candidate will do, each decided with its own keys and the Denies that name it.
        Optional<IamEnforcementFilter.CallerRefusal> first = Optional.empty();
        boolean allowed = false;
        for (String candidate : needed.candidates()) {
            Optional<IamEnforcementFilter.CallerRefusal> refused = filter.entryRefusal(authorization, candidate,
                    needed.checkedOn(), needed.conditions(candidate, tags, keys));
            if (refused.isEmpty()) {
                allowed = true;
                break;
            }
            if (first.isEmpty()) {
                first = refused;
            }
        }
        if (!allowed) {
            return first.map(ResourceGroupsTaggingAuthorizer::accessDenied);
        }
        for (String also : needed.also()) {
            Optional<IamEnforcementFilter.CallerRefusal> refused = filter.entryRefusal(authorization, also,
                    needed.checkedOn(), needed.conditions(also, tags, keys));
            if (refused.isPresent()) {
                return refused.map(ResourceGroupsTaggingAuthorizer::accessDenied);
            }
        }
        return Optional.empty();
    }

    private static AwsException accessDenied(IamEnforcementFilter.CallerRefusal refusal) {
        return new AwsException("AccessDeniedException", refusal.message(), 403);
    }

    private static AwsException unknown() {
        return new AwsException("AccessDeniedException", UNKNOWN_PERMISSION, 403);
    }
}
