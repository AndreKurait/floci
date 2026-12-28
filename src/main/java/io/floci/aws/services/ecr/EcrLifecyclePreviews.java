package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.ecr.model.ImageIdentifier;
import io.floci.aws.services.ecr.model.LifecyclePolicyPreview;
import io.floci.aws.services.ecr.model.Repository;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lifecycle policy previews. A start evaluates the policy before it answers and stores the completed preview with the
 * repository; only a preview still being evaluated is kept in memory, bound to the repository it was started for.
 */
public final class EcrLifecyclePreviews {

    private static final int DEFAULT_PAGE_SIZE = 100;

    private final EcrService service;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    EcrLifecyclePreviews(EcrService service) {
        this.service = service;
    }

    /** What a request sees of a preview: a page of its results, with how many images the whole preview expires. */
    public record View(String registryId, String repositoryName, String policy, String status,
                       List<LifecyclePolicyPreview.Result> results, int expiringCount, String nextToken) {
        public View {
            results = List.copyOf(results);
        }
    }

    private record Pending(EcrService.PreviewRepository repository, String policy) {}

    /**
     * Evaluates the given policy, or the repository's own when none is given, against the repository's images as the
     * lifecycle sweep would, and keeps the result as the repository's preview, in place of any earlier one. A start
     * that fails keeps the earlier one. The policy is checked as {@code PutLifecyclePolicy} checks it, before the
     * registry is read.
     */
    View start(String name, String registryId, String suppliedPolicy, String region, Instant now) {
        EcrService.PreviewRepository captured = service.previewRepository(name, registryId, region);
        String text = suppliedPolicy == null ? captured.repository().getLifecyclePolicyText() : suppliedPolicy;
        if (text == null) {
            throw EcrService.lifecyclePolicyNotFound(captured.repository());
        }
        EcrService.validateLifecyclePolicyDocument(text);
        EcrLifecyclePolicy policy = EcrLifecyclePolicy.parse(text);
        Pending operation = new Pending(captured, text);
        begin(captured, operation);
        try {
            List<LifecyclePolicyPreview.Result> results = service.previewResults(captured, policy, now);
            LifecyclePolicyPreview complete = service.completePreview(captured, text, now, results);
            return view(captured.repository(), complete.policyText(), "COMPLETE", complete.results(),
                    complete.results().size(), null);
        } finally {
            pending.remove(captured.scope(), operation);
        }
    }

    /** Refuses a second preview of one repository; one started for a deleted repository of that name gives way. */
    private void begin(EcrService.PreviewRepository captured, Pending operation) {
        while (true) {
            Pending previous = pending.putIfAbsent(captured.scope(), operation);
            if (previous == null) {
                return;
            }
            if (service.matchesPreview(previous.repository(), captured)) {
                throw new AwsException("LifecyclePolicyPreviewInProgressException",
                        "A lifecycle policy preview is already in progress for repository "
                                + captured.repository().getRepositoryName(), 400);
            }
            if (pending.replace(captured.scope(), previous, operation)) {
                return;
            }
        }
    }

    /**
     * A page of the repository's last preview: the images named, or else those the tag status selects, a page at a
     * time, ordered by digest. Pagination cannot be combined with image IDs, as the API reference says. A page token
     * names the preview it came from and is refused, before the preview is looked up, when it names another listing,
     * and after, when a newer preview has replaced its own. The registry is neither started nor read.
     */
    View get(String name, String registryId, List<ImageIdentifier> ids, String tagStatus,
             Integer maxResults, String token, String region) {
        boolean named = ids != null && !ids.isEmpty();
        if (named && maxResults != null) {
            throw new AwsException("InvalidParameterException", "Invalid parameter at 'MaxResults' failed to satisfy "
                    + "constraint: 'Cannot provide MaxResults if providing ImageIds'", 400);
        }
        EcrService.PreviewRepository captured = service.previewRepository(name, registryId, region);
        Repository repository = captured.repository();
        String status = tagStatus == null ? "ANY" : tagStatus;
        String scope = "GetLifecyclePolicyPreview:" + region + ":" + repository.getRegistryId() + ":" + name + ":"
                + status + ":";
        if (token != null && (named || token.isEmpty() || !Pagination.tokenStartsWith(token, scope))) {
            throw EcrService.invalidPreviewNextToken();
        }
        Pending operation = pending.get(captured.scope());
        if (operation != null && service.matchesPreview(operation.repository(), captured)) {
            if (token != null) {
                throw EcrService.invalidPreviewNextToken();
            }
            return view(repository, operation.policy(), "IN_PROGRESS", List.of(), 0, null);
        }
        LifecyclePolicyPreview preview = repository.getLifecyclePolicyPreview();
        if (preview == null || preview.repositoryGeneration() == null
                || !preview.repositoryGeneration().equals(repository.getRepositoryGeneration())) {
            throw new AwsException("LifecyclePolicyPreviewNotFoundException",
                    "Lifecycle policy preview does not exist for the repository with name '" + name
                            + "' in the registry with id '" + repository.getRegistryId() + "'", 400);
        }
        List<LifecyclePolicyPreview.Result> selected = preview.results().stream()
                .filter(result -> switch (status) {
                    case "TAGGED" -> !result.imageTags().isEmpty();
                    case "UNTAGGED" -> result.imageTags().isEmpty();
                    default -> true;
                })
                .filter(result -> !named || ids.stream().anyMatch(id -> names(id, result)))
                .toList();
        int expiring = preview.results().size();
        if (named) {
            List<LifecyclePolicyPreview.Result> sorted = selected.stream()
                    .sorted(Comparator.comparing(LifecyclePolicyPreview.Result::imageDigest)).toList();
            return view(repository, preview.policyText(), "COMPLETE", sorted, expiring, null);
        }
        PaginatedResult<LifecyclePolicyPreview.Result> page = Pagination.paginate(selected,
                LifecyclePolicyPreview.Result::imageDigest, maxResults != null ? maxResults : DEFAULT_PAGE_SIZE, token,
                scope + preview.previewId(), refused -> EcrService.invalidPreviewNextToken());
        return view(repository, preview.policyText(), "COMPLETE", page.items(), expiring, page.nextToken());
    }

    /** Whether an image ID names the result: by digest, by tag, or by both when it gives both. */
    private static boolean names(ImageIdentifier id, LifecyclePolicyPreview.Result result) {
        return (id.getImageDigest() == null || id.getImageDigest().equals(result.imageDigest()))
                && (id.getImageTag() == null || result.imageTags().contains(id.getImageTag()))
                && (id.getImageDigest() != null || id.getImageTag() != null);
    }

    private static View view(Repository repository, String policy, String status,
                             List<LifecyclePolicyPreview.Result> results, int total, String token) {
        return new View(repository.getRegistryId(), repository.getRepositoryName(), policy, status, results, total,
                token);
    }
}
