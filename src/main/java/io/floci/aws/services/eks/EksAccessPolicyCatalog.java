package io.floci.aws.services.eks;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.eks.model.AccessPolicy;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * The access policies EKS offers, as {@code ListAccessPolicies} names them, read from {@value #RESOURCE_NAME}.
 * The names are the ones a recorded {@code ListAccessPolicies} answer in us-west-2 lists, in the code-point
 * order EKS returns them in; the list is the same in every partition, where only the ARN's partition differs.
 */
public final class EksAccessPolicyCatalog {

    static final String RESOURCE_NAME = "eks/access-policies.json";

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record CatalogFile(List<String> accessPolicies) {}

    private static final class Holder {
        static final List<String> NAMES = load();
    }

    private EksAccessPolicyCatalog() {
    }

    /** The access policy names, in the order {@code ListAccessPolicies} returns them. */
    static List<String> names() {
        return Holder.NAMES;
    }

    private static List<String> load() {
        try (InputStream in = EksAccessPolicyCatalog.class.getClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE_NAME + " is not on the classpath");
            }
            CatalogFile file = JacksonConfig.jsonMapper().readValue(in, CatalogFile.class);
            if (file.accessPolicies() == null || file.accessPolicies().isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " lists no access policies");
            }
            return List.copyOf(file.accessPolicies());
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot parse " + RESOURCE_NAME, e);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + RESOURCE_NAME, e);
        }
    }

    public static PaginatedResult<AccessPolicy> list(String partition, Integer maxResults, String nextToken) {
        if (maxResults != null && (maxResults < 1 || maxResults > 100)) {
            throw new AwsException("InvalidParameterException", "maxResults must be between 1 and 100", 400);
        }
        List<AccessPolicy> policies = names().stream()
                .map(name -> new AccessPolicy(AwsArnUtils.Arn.global(
                        partition, "eks", "aws", EksResourceType.CLUSTER_ACCESS_POLICY.prefix() + name).toString(), name)) // partition-literal: AWS-owned policy account.
                .toList();
        return Pagination.paginate(policies, AccessPolicy::name, maxResults == null ? 100 : maxResults,
                nextToken, "eks:access-policies:v1:" + partition,
                token -> new AwsException("InvalidParameterException", "Invalid nextToken.", 400));
    }
}
