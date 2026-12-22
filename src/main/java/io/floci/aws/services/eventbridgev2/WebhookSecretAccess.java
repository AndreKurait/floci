package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.eventbridgev2.model.EventSourceV2;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Who may write and read the secret of a webhook event source with IAM enforcement on. The caller stores and rotates
 * the credential: "Your own identity also needs secretsmanager:CreateSecret and secretsmanager:PutSecretValue on
 * events-webhook!* secrets", and a rotation "uses your own identity, not the role in RoleArn". EventBridge reads it,
 * to check a request to the webhook's URL, as the source's role: "A role that cannot read the secret causes
 * EventBridge to reject every request with a 403 response". With enforcement off, nothing is checked.
 */
@ApplicationScoped
public class WebhookSecretAccess {

    private static final String EVENTS_PRINCIPAL = ServicePrincipals.of("events");
    private static final String PUT_SECRET_VALUE = "secretsmanager:PutSecretValue";
    private static final String SECRET_ID = "secretsmanager:SecretId";

    private final IamEnforcementFilter enforcement;
    private final RoleSecretReader roleSecrets;
    private final SecretsManagerService secrets;

    @Inject
    public WebhookSecretAccess(IamEnforcementFilter enforcement, RoleSecretReader roleSecrets,
                               SecretsManagerService secrets) {
        this.enforcement = enforcement;
        this.roleSecrets = roleSecrets;
        this.secrets = secrets;
    }

    /**
     * Refuses a caller that may not create a secret and put its value. {@code secretArn} is the ARN the secret
     * {@code name} is about to get.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller lacks either permission
     */
    void requireCallerMayStore(String name, String secretArn) {
        requireCallerMay("secretsmanager:CreateSecret", secretArn, Map.of("secretsmanager:Name", List.of(name)));
        requireCallerMay(PUT_SECRET_VALUE, secretArn, Map.of(SECRET_ID, List.of(secretArn)));
    }

    /**
     * Refuses a caller that may not replace the value of the secret {@code secretArn}, or, when {@code readsCurrent}
     * because the new value keeps part of the current one, may not read it.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller lacks a permission it needs
     */
    void requireCallerMayRotate(String secretArn, boolean readsCurrent) {
        Map<String, List<String>> request = Map.of(SECRET_ID, List.of(secretArn));
        requireCallerMay(PUT_SECRET_VALUE, secretArn, request);
        if (readsCurrent) {
            requireCallerMay("secretsmanager:GetSecretValue", secretArn, request);
        }
    }

    private void requireCallerMay(String action, String secretArn, Map<String, List<String>> request) {
        if (!enforcement.enforces()) {
            return;
        }
        try {
            enforcement.authorizeDelegatedResource(action, secretArn,
                    IamEnforcementFilter.withForwardedCall(request, EVENTS_PRINCIPAL));
        } catch (AwsException e) {
            if (!"AccessDenied".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("AccessDeniedException", e.getMessage(), 403);
        }
    }

    /**
     * The version of the source's secret labelled {@code stage}, the current one when null, read as the source's role.
     *
     * @throws AwsException when the role may not read it, or there is none
     */
    SecretVersion read(EventSourceV2 source, String stage) {
        AwsArnUtils.Arn sourceArn = AwsArnUtils.parse(source.getArn());
        String region = sourceArn.region();
        if (enforcement.enforces()) {
            String roleArn = JsonNodes.asText(source.getConfiguration().path(WebhookEventsConfigurations.WEBHOOK)
                    .path("RoleArn"), null);
            return roleSecrets.readVersion(new ServiceRole(roleArn, sourceArn.accountId(), EVENTS_PRINCIPAL,
                    source.getArn()), source.getSecretArn(), null, stage, region);
        }
        return RequestScopes.callAs(sourceArn.accountId(), region,
                () -> secrets.getSecretValue(source.getSecretArn(), null, stage, region));
    }
}
