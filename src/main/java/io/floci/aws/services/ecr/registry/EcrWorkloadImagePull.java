package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecr.EcrResourceType;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** Authorizes an explicitly resolved workload role before entering the image cache. */
@ApplicationScoped
public class EcrWorkloadImagePull {
    private static final Logger LOG = Logger.getLogger(EcrWorkloadImagePull.class);

    private final EcrService ecr;
    private final EcrRegistryAuthorization authorization;

    @Inject
    public EcrWorkloadImagePull(EcrService ecr, EcrRegistryAuthorization authorization) {
        this.ecr = ecr;
        this.authorization = authorization;
    }

    /** Service-specific role selection and trust validation belong to the owning service. */
    @ActivateRequestContext
    public <T> T withRolePull(String imageUri, String roleArn, String sourceArn,
                              Function<Supplier<AuthConfig>, T> pull) {
        return withRolePull(imageUri, roleArn, sourceArn, pull, false, false);
    }

    @ActivateRequestContext
    public <T> T withAuthenticatedRolePull(String imageUri, String roleArn, String sourceArn,
                                          Function<Supplier<AuthConfig>, T> pull) {
        return withRolePull(imageUri, roleArn, sourceArn, pull, true, false);
    }

    /**
     * A function keeps the image it was deployed with. Where the registry no longer has an image that is named by its
     * digest and the Docker host still does, the same permissions are checked and the host's image is used: the digest
     * names the content, so it is the image the registry would have given. A refused pull stays refused.
     *
     * @param deployed the function's recorded image, its reference by digest, or null for none. The host's image is
     *                 used for that digest only.
     */
    @ActivateRequestContext
    public <T> T withLambdaPull(String imageUri, String roleArn, String sourceArn, String deployed,
                                Function<Supplier<AuthConfig>, T> pull) {
        return withRolePull(imageUri, roleArn, sourceArn, credentials -> {
            try {
                return pull.apply(credentials);
            } catch (RuntimeException failure) {
                if (credentials == null || !manifestMissing(failure) || !isOnlyOnDockerHost(imageUri, deployed)) {
                    throw failure;
                }
                LOG.warnv("Floci''s ECR no longer has image {0}. Using the one on the Docker host.", imageUri);
                return pull.apply(null);
            }
        }, false, true);
    }

    private boolean isOnlyOnDockerHost(String imageUri, String deployed) {
        return recordedImage(imageUri, deployed).filter(image -> ecr.isOnlyOnDockerHost(image, imageUri)).isPresent();
    }

    private Optional<EcrRegistryManager.EcrImage> recordedImage(String imageUri, String deployed) {
        return EcrRegistryManager.ecrImage(imageUri, authorization.config())
                .filter(image -> image.digest() != null && deployed != null && deployed.endsWith("@" + image.digest()));
    }

    /**
     * The function's recorded image by its ID, where the registry no longer has it and the Docker host has it without a
     * name. Docker's containerd image store uses the digest of an image as its ID, and that is all it keeps of an image
     * whose tag names another one now. The classic store keeps the name with the digest, and its IDs are other hashes.
     * An ID names no repository. So this is for a function whose ImageUri names a tag, whose digest Floci's registry gave
     * for that tag, and the caller checks the permissions for {@code imageUri}.
     *
     * @param functionImage the function's ImageUri, read as one pair with {@code deployed}
     * @param failure       what Docker answered for {@code imageUri}
     */
    @ActivateRequestContext
    public Optional<String> untaggedImage(String imageUri, String functionImage, String deployed,
                                          RuntimeException failure) {
        boolean namesTag = EcrRegistryManager.ecrImage(functionImage, authorization.config())
                .filter(image -> image.digest() == null).isPresent();
        if (!namesTag || !manifestMissing(failure)) {
            return Optional.empty();
        }
        Optional<String> id = recordedImage(imageUri, deployed)
                .filter(image -> ecr.isOnlyOnDockerHost(image, image.digest()))
                .map(EcrRegistryManager.EcrImage::digest);
        id.ifPresent(_ -> LOG.warnv("Floci''s ECR no longer has image {0}. Using the one on the Docker host.", imageUri));
        return id;
    }

    /**
     * The reference of the image that an index, named by its digest, has for {@code platform}: the same repository with
     * the digest of that platform's own manifest. Empty where Floci's registry does not say.
     */
    @ActivateRequestContext
    public Optional<String> platformImage(String imageUri, String platform) {
        return EcrRegistryManager.ecrImage(imageUri, authorization.config())
                .filter(image -> image.digest() != null)
                .flatMap(image -> ecr.platformDigest(image, platform))
                .map(digest -> imageUri.substring(0, imageUri.indexOf('@') + 1) + digest);
    }

    /** Docker's word for a manifest that the registry does not have, and not for a pull that it refused. */
    private static boolean manifestMissing(RuntimeException failure) {
        String said = failure instanceof AwsException || failure.getMessage() == null ? "" : failure.getMessage();
        return (said.contains("manifest unknown") || said.contains("not found")) && !said.contains("denied");
    }

    @ActivateRequestContext
    public <T> T withEmrServerlessPull(String imageUri, String applicationArn,
                                       Function<Supplier<AuthConfig>, T> pull) {
        return withServicePull(imageUri, pull, (resource, policy, conditions, registry) ->
                authorization.issueEmrServerlessPull(applicationArn, resource, policy, conditions, registry));
    }

    /** A build that pulls with CodeBuild's own identity: its project's source ARN against the repository policy. */
    @ActivateRequestContext
    public <T> T withCodeBuildPull(String imageUri, String projectArn, Function<Supplier<AuthConfig>, T> pull) {
        return withServicePull(imageUri, pull, (resource, policy, conditions, registry) ->
                authorization.issueCodeBuildPull(projectArn, resource, policy, conditions, registry));
    }

    private interface ServiceIssuer {
        EcrRegistryAuthorization.PullLease issue(String resource, String policy,
                                                 Map<String, List<String>> conditions, String registry);
    }

    private <T> T withServicePull(String imageUri, Function<Supplier<AuthConfig>, T> pull, ServiceIssuer issuer) {
        Optional<EcrRegistryManager.EcrImage> selected = EcrRegistryManager.ecrImage(imageUri, authorization.config());
        if (selected.isEmpty() || !authorization.enforced()) {
            return pull.apply(null);
        }
        EcrRegistryManager.EcrImage image = selected.get();
        String resource = AwsArnUtils.Arn.of("ecr", image.region(), image.registryId(),
                EcrResourceType.REPOSITORY.prefix() + image.repository()).toString();
        String registry = imageUri.substring(0, imageUri.indexOf('/'));
        try (RefreshingCredentials credentials = new RefreshingCredentials(() -> {
            Repository repository = repository(image);
            return issuer.issue(resource, ecr.shownRepositoryPolicy(repository), repositoryConditions(repository),
                    registry);
        })) {
            return pull.apply(credentials);
        }
    }

    private <T> T withRolePull(String imageUri, String roleArn, String sourceArn,
                               Function<Supplier<AuthConfig>, T> pull, boolean authenticatedPull,
                               boolean lambdaPull) {
        Optional<EcrRegistryManager.EcrImage> selected = EcrRegistryManager.ecrImage(imageUri, authorization.config());
        if (selected.isEmpty() || !authorization.enforced()) {
            return pull.apply(null);
        }
        EcrRegistryManager.EcrImage image = selected.get();
        String resource = AwsArnUtils.Arn.of("ecr", image.region(), image.registryId(),
                EcrResourceType.REPOSITORY.prefix() + image.repository()).toString();
        String registry = imageUri.substring(0, imageUri.indexOf('/'));
        try (RefreshingCredentials credentials = new RefreshingCredentials(() -> {
            Repository repository = repository(image);
            Map<String, List<String>> conditions = repositoryConditions(repository);
            if (lambdaPull) {
                return authorization.issueLambdaPull(
                        roleArn, sourceArn, resource, ecr.shownRepositoryPolicy(repository), conditions, registry);
            } else if (authenticatedPull) {
                return authorization.issueAuthenticatedRolePull(
                        roleArn, sourceArn, resource, ecr.shownRepositoryPolicy(repository), conditions, registry);
            } else {
                return authorization.issueRolePull(
                        roleArn, sourceArn, resource, ecr.shownRepositoryPolicy(repository), conditions, registry);
            }
        })) {
            return pull.apply(credentials);
        }
    }

    private Repository repository(EcrRegistryManager.EcrImage image) {
        return ecr.registryRepository(image.repository(), image.registryId(), image.region())
                .orElseThrow(() -> new AwsException("NAME_UNKNOWN", "Repository does not exist", 404));
    }

    /** Checks permissions before cache access, then replaces the lease for each actual pull attempt. */
    private static final class RefreshingCredentials implements Supplier<AuthConfig>, AutoCloseable {
        private final Supplier<EcrRegistryAuthorization.PullLease> issuer;
        private EcrRegistryAuthorization.PullLease lease;
        private boolean closed;

        private RefreshingCredentials(Supplier<EcrRegistryAuthorization.PullLease> issuer) {
            this.issuer = issuer;
            lease = issuer.get();
        }

        @Override
        public synchronized AuthConfig get() {
            if (closed) {
                throw new IllegalStateException("The image pull has already finished");
            }
            lease.close();
            lease = issuer.get();
            return lease.credentials();
        }

        @Override
        public synchronized void close() {
            closed = true;
            lease.close();
        }
    }

    private static Map<String, List<String>> repositoryConditions(Repository repository) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        repository.getTags().forEach((key, value) -> {
            conditions.put("aws:ResourceTag/" + key, List.of(value));
            conditions.put("ecr:ResourceTag/" + key, List.of(value));
        });
        return conditions;
    }
}
