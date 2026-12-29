package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.HttpMethod;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The parameters of a GET of an object that S3 refuses together, before it looks for the bucket. */
public final class S3ConflictingParameters {

    /** The pairs S3 was recorded refusing. It gives no answer here for any other. */
    private static final Set<List<String>> PAIRS = Set.of(List.of("acl", "tagging"), List.of("partNumber", "tagging"),
            List.of("partNumber", "torrent"));
    private static final Set<String> SELECTORS = Set.of("partNumber", "uploadId");

    private S3ConflictingParameters() {
    }

    /** S3's refusal of a request on an object that names one of the pairs and no other sub-resource. */
    public static Optional<AwsException> refusal(String method, Set<String> query) {
        if (!HttpMethod.GET.equals(method)) {
            return Optional.empty();
        }
        List<String> subresources = S3BucketSubresources.ofObjects().names();
        List<String> named = query.stream().filter(name -> SELECTORS.contains(name) || subresources.contains(name))
                .sorted().toList();
        return PAIRS.contains(named) ? Optional.of(new AwsException("InvalidArgument",
                "Conflicting query string parameters: " + String.join(", ", named), 400,
                Map.of("ArgumentName", "ResourceType", "ArgumentValue", named.getFirst()))) : Optional.empty();
    }
}
