package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads a template, a stack policy and what a template keeps in Amazon S3, such as an API's OpenAPI document, for who
 * the stack operation acts as, or the caller of a request that runs none ({@link CfnResourceAccess}): it needs
 * {@code s3:GetObject} on the object, or {@code s3:GetObjectVersion} for a version, and the use of the object's AWS KMS
 * key, as its own GetObject does.
 */
@ApplicationScoped
public class CfnS3Documents {

    private static final String SCHEME = "s3://";

    private final CfnResourceAccess access;
    private final IamConditionContextResolver conditions;
    private final S3Service s3;

    @Inject
    public CfnS3Documents(CfnResourceAccess access, IamConditionContextResolver conditions, S3Service s3) {
        this.access = access;
        this.conditions = conditions;
        this.s3 = s3;
    }

    /** An object in S3; {@code version} is null for the current one. */
    public record Location(String bucket, String key, String version) {

        /** The object a resolved property names as {@code s3://bucket/key} or by {@code Bucket} and {@code Key}. */
        public static Optional<Location> of(JsonNode written) {
            if (written == null) {
                return Optional.empty();
            }
            Location location;
            if (written.isObject()) {
                location = new Location(text(written, "Bucket"), text(written, "Key"), text(written, "Version"));
            } else {
                String uri = JsonNodes.asText(written, "");
                int slash = uri.startsWith(SCHEME) ? uri.indexOf('/', SCHEME.length()) : -1;
                location = slash < 0 ? new Location("", "", null)
                        : new Location(uri.substring(SCHEME.length(), slash), uri.substring(slash + 1), null);
            }
            return location.bucket().isBlank() || location.key().isBlank() ? Optional.empty() : Optional.of(location);
        }

        private static String text(JsonNode written, String member) {
            return JsonNodes.asText(written.path(member), "Version".equals(member) ? null : "");
        }
    }

    /**
     * The text of the object at {@code location}, for a stack in {@code region}.
     *
     * @throws AwsException {@code AccessDenied} when the stack operation may not read it, or S3's error
     */
    public String read(Location location, String region) {
        String bucket = location.bucket();
        String key = location.key();
        String version = location.version();
        if (!access.enforces()) {
            S3Object object = version == null ? s3.getObject(bucket, key) : s3.getObject(bucket, key, version);
            return new String(object.getData(), StandardCharsets.UTF_8);
        }
        String action = S3ObjectActions.forVersion("s3:GetObject", version);
        String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
        Map<String, List<String>> keys = conditions.withResourceContext(
                conditions.objectVersionConditions(action, object, version), action, object);
        Caller.Session reader = access.requireAllowed(action, object, keys == null ? Map.of() : keys, region);
        try (S3Service.ObjectRead read = s3.openObjectAs(reader, bucket, key, version)) {
            return new String(read.body().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read s3://" + bucket + "/" + key, e);
        }
    }
}
