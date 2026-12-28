package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupDeliveryPolicies;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.opensearch.model.Domain;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a domain's settings name of other services: the log groups its logs go to, and the user pool, identity pool and
 * role of Amazon Cognito authentication. A setting that a request turns on is refused when OpenSearch Service could not
 * use one of them, with the errors of the Amazon OpenSearch Service Developer Guide where it gives one.
 */
@ApplicationScoped
public class OpenSearchSettingAccess {

    /** What the guide's policy for a log group allows {@code es.amazonaws.com}. */
    private static final List<String> LOG_ACTIONS = List.of("logs:PutLogEvents", "logs:CreateLogStream");
    private static final String ALL_STREAMS_SUFFIX = ":*";
    /** The one of the guide's trust policy for the Cognito role, and the one of its earlier version. */
    private static final List<String> COGNITO_ROLE_PRINCIPALS = List.of("opensearchservice", "es");

    private final EmulatorConfig config;
    private final CloudWatchLogsService logs;
    private final LogGroupDeliveryPolicies logPolicies;
    private final CognitoService userPools;
    private final CognitoIdentityService identityPools;
    private final IamService iam;
    private final AssumeRolePolicyEvaluator trust;

    @Inject
    public OpenSearchSettingAccess(EmulatorConfig config, CloudWatchLogsService logs,
                                   LogGroupDeliveryPolicies logPolicies, CognitoService userPools,
                                   CognitoIdentityService identityPools, IamService iam,
                                   AssumeRolePolicyEvaluator trust) {
        this.config = config;
        this.logs = logs;
        this.logPolicies = logPolicies;
        this.userPools = userPools;
        this.identityPools = identityPools;
        this.iam = iam;
        this.trust = trust;
    }

    /** Checks what {@code settings} turns on of the log types and the Cognito options that {@code supplied} gives. */
    void requireUsable(Domain domain, Map<String, JsonNode> settings, Map<String, JsonNode> supplied) {
        if (supplied.containsKey(OpenSearchSettings.LOG_PUBLISHING)) {
            JsonNode types = settings.get(OpenSearchSettings.LOG_PUBLISHING);
            for (String type : supplied.get(OpenSearchSettings.LOG_PUBLISHING).propertyNames()) {
                if (OpenSearchSettings.enabled(types.get(type))) {
                    requireLogGroup(domain, JsonNodes.asText(types.get(type).get(OpenSearchSettings.LOG_GROUP_ARN)));
                }
            }
        }
        if (supplied.containsKey(OpenSearchSettings.COGNITO)
                && OpenSearchSettings.enabled(settings.get(OpenSearchSettings.COGNITO))) {
            requireCognito(domain, settings.get(OpenSearchSettings.COGNITO));
        }
    }

    private void requireLogGroup(Domain domain, String logGroupArn) {
        String prefix = CloudWatchLogsResourceType.LOG_GROUP.prefix();
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(logGroupArn, () -> notALogGroup(logGroupArn));
        AwsArnUtils.Arn own = AwsArnUtils.parse(domain.getArn());
        if (!"logs".equals(arn.service()) || !arn.resource().startsWith(prefix)) {
            throw notALogGroup(logGroupArn);
        }
        String name = arn.resource().substring(prefix.length());
        if (name.endsWith(ALL_STREAMS_SUFFIX)) {
            name = name.substring(0, name.length() - ALL_STREAMS_SUFFIX.length());
        }
        if (!arn.accountId().equals(own.accountId()) || !arn.partition().equals(own.partition())
                || name.isEmpty() || !logs.logGroupExists(name, arn.region())) {
            throw new AwsException("ValidationException",
                    "The CloudWatch Logs log group " + logGroupArn + " does not exist.", 400);
        }
        String groupArn = new AwsArnUtils.Arn(arn.partition(), "logs", arn.region(), arn.accountId(), prefix + name)
                .toString();
        for (String action : LOG_ACTIONS) {
            if (!logPolicies.allow("es", action, groupArn, arn.region(), domain.getDomainName(), domain.getArn(),
                    arn.accountId())) {
                throw new AwsException("ValidationException", "The Resource Access Policy specified for the CloudWatch"
                        + " Logs log group " + name + " does not grant sufficient permissions for Amazon OpenSearch"
                        + " Service to create a log stream. Please check the Resource Access Policy.", 400);
            }
        }
    }

    private static AwsException notALogGroup(String logGroupArn) {
        return new AwsException("ValidationException",
                "The value " + logGroupArn + " is not the ARN of a CloudWatch Logs log group.", 400);
    }

    private void requireCognito(Domain domain, JsonNode cognito) {
        if (!trustsOpenSearch(domain, JsonNodes.asText(cognito.get(OpenSearchSettings.ROLE_ARN)))) {
            throw new AwsException("ValidationException",
                    "Amazon OpenSearch Service must be allowed to use the passed role", 400);
        }
        String userPool = JsonNodes.asText(cognito.get(OpenSearchSettings.USER_POOL_ID));
        if (!userPools.userPoolExists(userPool)) {
            throw new AwsException("ValidationException", "User pool does not exist", 400);
        }
        if (!userPools.hasDomain(userPool)) {
            throw new AwsException("ValidationException", "Domain needs to be specified for user pool", 400);
        }
        String identityPool = JsonNodes.asText(cognito.get(OpenSearchSettings.IDENTITY_POOL_ID));
        // An identity pool's ID starts with its Region, which need not be the domain's.
        if (!identityPools.identityPoolExists(identityPool, identityPool.substring(0, identityPool.indexOf(':')))) {
            throw new AwsException("ValidationException", "IdentityPool not found", 400);
        }
    }

    /**
     * Whether the role is one of the domain's account that lets OpenSearch Service assume it; always without IAM
     * enforcement, as a role is given to a service unchecked then.
     */
    private boolean trustsOpenSearch(Domain domain, String roleArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String account = AwsArnUtils.parse(domain.getArn()).accountId();
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        Optional<IamRole> role = arn.accountId().equals(account) ? iam.findRole(account, arn.resourceId())
                .filter(held -> IamService.roleArnMatches(roleArn, held)) : Optional.empty();
        return role.isPresent() && COGNITO_ROLE_PRINCIPALS.stream().anyMatch(service ->
                trust.allowsService(role.get(), ServicePrincipals.of(service), domain.getArn(), account));
    }
}
