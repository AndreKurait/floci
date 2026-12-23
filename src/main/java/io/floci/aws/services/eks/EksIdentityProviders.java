package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest.IdentityProviderConfig;
import io.floci.aws.services.eks.model.OidcIdentityProviderConfig;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.stream.Stream;

/**
 * The OIDC identity providers a cluster has, and which it can be given, from EKS's API reference and the user guide's
 * page on granting users access with an external OIDC provider. Floci keeps them; its clusters' API servers do not
 * accept their tokens.
 */
final class EksIdentityProviders {

    /** Not to be specified in a prefix, since Kubernetes keeps names that start with it for its own. */
    private static final String RESERVED_PREFIX = "system:";
    /** The first version whose clusters take more than one provider. */
    private static final int MULTIPLE_PROVIDERS_MINOR = 32;
    private static final int MAX_PROVIDERS = 10;

    private EksIdentityProviders() {
    }

    static List<OidcIdentityProviderConfig> of(Cluster cluster) {
        return cluster.getIdentityProviderConfigs() == null ? List.of() : cluster.getIdentityProviderConfigs();
    }

    /** The provider a request names, or the error EKS answers for one the cluster does not have. */
    static OidcIdentityProviderConfig require(Cluster cluster, IdentityProviderConfigRequest request) {
        IdentityProviderConfig named = request == null ? null : request.identityProviderConfig();
        if (named == null || blank(named.name()) || !IdentityProviderConfig.OIDC.equals(named.type())) {
            throw invalidParameter("identityProviderConfig needs a name and the type oidc");
        }
        return of(cluster).stream().filter(config -> named.name().equals(config.identityProviderConfigName()))
                .findFirst().orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No identity provider config found for name: " + named.name(), 404));
    }

    /** Refuses a request whose provider no cluster takes. */
    static void requireValid(OidcIdentityProviderConfig requested) {
        if (requested == null || blank(requested.identityProviderConfigName()) || blank(requested.issuerUrl())
                || blank(requested.clientId())) {
            throw invalidParameter("oidc needs identityProviderConfigName, issuerUrl and clientId");
        }
        if (!isIssuer(requested.issuerUrl())) {
            throw invalidParameter("issuerUrl must begin with https:// and have no query parameters: "
                    + requested.issuerUrl());
        }
        if (Stream.of(requested.usernamePrefix(), requested.groupsPrefix())
                .anyMatch(prefix -> prefix != null && prefix.contains(RESERVED_PREFIX))) {
            throw invalidParameter("usernamePrefix and groupsPrefix can't contain " + RESERVED_PREFIX);
        }
    }

    /** Refuses a provider that {@code cluster}, with those it has, does not take besides them. */
    static void requireRoom(Cluster cluster, OidcIdentityProviderConfig requested) {
        List<OidcIdentityProviderConfig> present = of(cluster);
        for (OidcIdentityProviderConfig config : present) {
            if (config.identityProviderConfigName().equals(requested.identityProviderConfigName())
                    || config.issuerUrl().equals(requested.issuerUrl())) {
                throw new AwsException("ResourceInUseException", "Cluster " + cluster.getName()
                        + " already has an identity provider with the name or the issuer URL of "
                        + requested.identityProviderConfigName(), 409);
            }
        }
        int most = EksClusterVersions.minor(cluster.getVersion()) < MULTIPLE_PROVIDERS_MINOR ? 1 : MAX_PROVIDERS;
        if (present.size() >= most) {
            throw new AwsException("InvalidRequestException", "A cluster on Kubernetes version "
                    + cluster.getVersion() + " can have at most " + most + " OIDC identity provider(s)", 400);
        }
    }

    private static boolean isIssuer(String url) {
        try {
            URI issuer = new URI(url);
            return "https".equals(issuer.getScheme()) && issuer.getHost() != null && issuer.getRawQuery() == null
                    && issuer.getRawFragment() == null;
        } catch (URISyntaxException e) {
            // Not a URL, so no issuer.
            return false;
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static AwsException invalidParameter(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
