package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides, with IAM enforcement on, whether a cluster's pods that run as a Kubernetes service account get a session of
 * an IAM role, for a service that runs them itself. EKS gives a pod a role in two ways, of which the first takes
 * precedence, as {@link EksPodIdentityWebhook} gives a cluster's own pods theirs: an EKS Pod Identity association of
 * the service account, where the cluster runs the Pod Identity agent, read as the agent's endpoint reads it; and IAM
 * roles for service accounts, where the role's trust policy lets the token of the cluster's OIDC provider assume it,
 * read as STS reads it for a pod's own {@code AssumeRoleWithWebIdentity}.
 */
@ApplicationScoped
public class EksServiceAccountRoles {

    private static final String ASSUME_ROLE = "sts:AssumeRoleWithWebIdentity";
    private static final String HTTPS = "https://";

    private final EmulatorConfig config;
    private final IamService iamService;
    private final EksPodIdentityAssociationService associations;
    private final EksAddonService addons;
    private final ServiceRoleAuthorizer serviceRoles;
    private final WebIdentityTrustPolicyEvaluator webIdentityTrust;

    @Inject
    public EksServiceAccountRoles(EmulatorConfig config, IamService iamService,
                                  EksPodIdentityAssociationService associations, EksAddonService addons,
                                  ServiceRoleAuthorizer serviceRoles,
                                  WebIdentityTrustPolicyEvaluator webIdentityTrust) {
        this.config = config;
        this.iamService = iamService;
        this.associations = associations;
        this.addons = addons;
        this.serviceRoles = serviceRoles;
        this.webIdentityTrust = webIdentityTrust;
    }

    /**
     * Why the pods of {@code serviceAccount} in {@code namespace} of {@code accountId}'s {@code cluster} do not get a
     * session of {@code roleArn}, a role of that account, or empty when they do, as with IAM enforcement off.
     */
    public Optional<String> refusal(Cluster cluster, String accountId, String namespace, String serviceAccount,
                                    String roleArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        Optional<IamRole> role = Optional.ofNullable(roleArn).filter(AwsArnUtils::isArn).map(AwsArnUtils::parse)
                .filter(arn -> accountId.equals(arn.accountId()))
                .flatMap(AwsArnShapes::roleName)
                .flatMap(name -> iamService.findRole(accountId, name))
                .filter(found -> IamService.roleArnMatches(roleArn, found));
        if (role.isEmpty()) {
            return Optional.of("The role " + roleArn + " does not exist in account " + accountId + ".");
        }
        Optional<PodIdentityAssociation> association = podIdentityAssociation(cluster, accountId, namespace,
                serviceAccount);
        if (association.isPresent()) {
            return associationRefusal(cluster, accountId, association.get(), roleArn);
        }
        if (trustsServiceAccount(role.get(), cluster, accountId, namespace, serviceAccount)) {
            return Optional.empty();
        }
        return Optional.of("The role " + roleArn + " does not let the OIDC provider of the EKS cluster "
                + cluster.getName() + " assume it for the service account " + serviceAccount + " in namespace "
                + namespace + ", and no EKS Pod Identity association gives it a role.");
    }

    // None on a cluster without the agent, whose pods get nothing from an association.
    private Optional<PodIdentityAssociation> podIdentityAssociation(Cluster cluster, String accountId,
                                                                    String namespace, String serviceAccount) {
        return RequestScopes.callAs(accountId, () ->
                addons.isInstalled(cluster, EksPodIdentityWebhook.POD_IDENTITY_ADDON)
                        || EksClusterManager.computeOn(cluster)
                        ? associations.findAssociation(cluster, namespace, serviceAccount) : Optional.empty());
    }

    // An association with a target role gives its pods that role's session, and one with a policy a narrower session of
    // its own role, so neither gives the role's session asked for.
    private Optional<String> associationRefusal(Cluster cluster, String accountId, PodIdentityAssociation association,
                                                String roleArn) {
        if (!roleArn.equals(association.roleArn()) || association.targetRoleArn() != null
                || association.policy() != null) {
            return Optional.of("The EKS Pod Identity association of the service account "
                    + association.serviceAccount() + " in namespace " + association.namespace()
                    + " gives it another session than one of the role " + roleArn + ".");
        }
        return EksPodIdentityCredentialsController.podIdentityRefusal(serviceRoles, cluster, accountId, association);
    }

    private boolean trustsServiceAccount(IamRole role, Cluster cluster, String accountId, String namespace,
                                         String serviceAccount) {
        String issuer = cluster.getIdentity() == null || cluster.getIdentity().getOidc() == null ? null
                : cluster.getIdentity().getOidc().getIssuer();
        if (issuer == null || !issuer.startsWith(HTTPS)) {
            return false;
        }
        String provider = issuer.substring(HTTPS.length());
        String providerArn = AwsArnUtils.Arn.global(AwsArnUtils.parse(role.getArn()).partition(), "iam", accountId,
                IamResourceType.OIDC_PROVIDER.resource(provider)).toString();
        Map<String, List<String>> keys = IamConditionContextResolver.federatedRequestContext(role.getArn(),
                AwsArnUtils.regionOrDefault(cluster.getArn(), null), accountId, ASSUME_ROLE);
        Map<String, List<String>> tags = IamConditionContextResolver.resourceTagKeys(role.getArn(), role.getTags());
        if (tags != null) {
            keys.putAll(tags);
        }
        keys.put(IamConditionContextResolver.FEDERATED_PROVIDER_KEY, List.of(providerArn));
        keys.put(IamConditionContextResolver.ORIGIN_ISSUER_KEY, List.of(provider));
        // A service account's token has no claim that lists the roles it may assume.
        IamAuthorizedActions.SessionRoleClaim roles = IamAuthorizedActions.webIdentitySession().role();
        keys.put(roles.key(), List.of(roles.unclaimed()));
        List<String> audience = List.of(EksOidcService.STS_AUDIENCE);
        return webIdentityTrust.allows(role.getAssumeRolePolicyDocument(), providerArn, provider,
                Map.of("sub", List.of("system:serviceaccount:" + namespace + ":" + serviceAccount),
                        "aud", audience, "oaud", audience), null, keys);
    }
}
