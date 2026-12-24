package io.floci.aws.services.cognito.verification;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The role a user pool sends its SMS messages with, which its {@code SmsConfiguration} names: "Amazon Cognito assumes
 * an IAM role in your account" (Amazon Cognito developer guide, SMS message settings for Amazon Cognito user pools).
 * The Amazon SNS path's {@code SnsCallerArn} has to allow {@code sns:Publish}, the direct path's
 * {@code EumsSms.CallerArn} {@code sms-voice:SendTextMessage} on the {@code OriginationIdentity} it names, and either
 * has to trust Cognito for the user pool and the {@code ExternalId} next to it.
 *
 * <p>A user pool with no SMS configuration names no role and sends as before.
 */
public final class CognitoSmsRole {

    private static final Logger LOG = Logger.getLogger(CognitoSmsRole.class);
    private static final String SERVICE_PRINCIPAL = ServicePrincipals.of("cognito-idp");
    private static final String ANY_RESOURCE = "*";
    private static final String TRUST_ERROR = "InvalidSmsRoleTrustRelationshipException";
    private static final String ACCESS_ERROR = "InvalidSmsRoleAccessPolicyException";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ServiceRoleRequestAuthorizer requests;
    private final ServiceRoleAuthorizer roles;

    public CognitoSmsRole(ServiceRoleRequestAuthorizer requests, ServiceRoleAuthorizer roles) {
        this.requests = requests;
        this.roles = roles;
    }

    /** The role refused a message: the request that caused it fails with this error instead of a failed delivery. */
    public static final class RefusedException extends AwsException {
        private RefusedException(String errorCode, String message) {
            super(errorCode, message, 400);
        }
    }

    /**
     * The Region {@code pool}'s SMS messages are sent in: the one its SMS configuration names, else {@code poolRegion}.
     */
    static String region(UserPool pool, String poolRegion) {
        Map<?, ?> configuration = configuration(pool);
        String region = configuration.get("EumsSms") instanceof Map<?, ?> direct
                ? text(direct, "Region") : text(configuration, "SnsRegion");
        return region == null ? poolRegion : region;
    }

    /**
     * Refuses the message {@code body} to {@code phone}, sent in {@code region}, when the role of {@code pool} may not
     * send it.
     *
     * @throws RefusedException {@code InvalidSmsRoleTrustRelationshipException} when the role can't be assumed,
     *                          {@code InvalidSmsRoleAccessPolicyException} when it doesn't allow the message
     */
    void check(UserPool pool, String phone, String body, String region) {
        Map<?, ?> configuration = configuration(pool);
        if (configuration.isEmpty()) {
            return;
        }
        if (configuration.get("EumsSms") instanceof Map<?, ?> direct) {
            ServiceRole role = role(pool, text(direct, "CallerArn"), text(direct, "ExternalId"));
            requireTrust(role);
            String identity = text(direct, "OriginationIdentity");
            // Only an identity's ARN can match a policy that names one.
            String resource = AwsArnUtils.isArn(identity) ? identity : ANY_RESOURCE;
            requireAccess(refusal(role, List.of(new Permission("sms-voice:SendTextMessage", resource, region))));
            return;
        }
        ServiceRole role = role(pool, text(configuration, "SnsCallerArn"), text(configuration, "ExternalId"));
        requireTrust(role);
        requireAccess(requests.refusal(role, "sns:Publish",
                MAPPER.createObjectNode().put("PhoneNumber", phone).put("Message", body), role.accountId(), region));
    }

    private void requireTrust(ServiceRole role) {
        refusal(role, List.of()).ifPresent(reason -> {
            throw refused(TRUST_ERROR, reason);
        });
    }

    private static void requireAccess(Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw refused(ACCESS_ERROR, reason);
        });
    }

    private Optional<String> refusal(ServiceRole role, List<Permission> permissions) {
        return roles.refusalWithRequestKeys(role.arn(), role.accountId(), role.servicePrincipal(), role.sourceArn(),
                role.accountId(), role.requestKeys(), permissions);
    }

    /** The caller is an app's user, who may not learn the role or its policies: those go to the log alone. */
    private static RefusedException refused(String errorCode, String reason) {
        LOG.warnv("A user pool''s SMS message was not sent: {0}", reason);
        return new RefusedException(errorCode, TRUST_ERROR.equals(errorCode)
                ? "Role does not have a trust relationship allowing Cognito to assume the role"
                : "Role does not have permission to send the SMS message");
    }

    private static ServiceRole role(UserPool pool, String roleArn, String externalId) {
        return new ServiceRole(roleArn, AwsArnUtils.accountOrDefault(pool.getArn(), null), SERVICE_PRINCIPAL,
                pool.getArn(), externalId);
    }

    private static Map<?, ?> configuration(UserPool pool) {
        return pool.getSmsConfiguration() == null ? Map.of() : pool.getSmsConfiguration();
    }

    /** The value of {@code member}, null when it is left out or blank. */
    private static String text(Map<?, ?> structure, String member) {
        return structure.get(member) instanceof String value && !value.isBlank() ? value : null;
    }
}
