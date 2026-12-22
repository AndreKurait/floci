package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.eventbridgev2.model.EventSourceV2;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Who may write and read the secret of a webhook event source with IAM enforcement on. The caller stores and rotates
 * the credential: "Your own identity also needs secretsmanager:CreateSecret and secretsmanager:PutSecretValue on
 * events-webhook!* secrets", and a rotation "uses your own identity, not the role in RoleArn". So is the secret's key
 * used: "Secrets Manager calls AWS KMS on behalf of the identity that uses the secret, so the key policy must allow that
 * identity: your identity when you create or rotate the credential". EventBridge reads it,
 * to check a request to the webhook's URL, as the source's role: "A role that cannot read the secret causes
 * EventBridge to reject every request with a 403 response". With enforcement off, nothing is checked.
 */
@ApplicationScoped
public class WebhookSecretAccess {

    private static final String EVENTS_PRINCIPAL = ServicePrincipals.of("events");
    private static final String PUT_SECRET_VALUE = "secretsmanager:PutSecretValue";
    private static final String SECRET_ID = "secretsmanager:SecretId";
    private static final String ACCESS_DENIED = "AccessDeniedException";
    /** EventBridge's own look at a customer managed key, which it makes for the caller creating a source with one. */
    private static final Forwarded DESCRIBE_KEY = new Forwarded("kms:DescribeKey", "key", "kms:ViaService", "events",
            false, null, null, null, EVENTS_PRINCIPAL, Map.of(), Set.of(), Set.of());

    private final IamEnforcementFilter enforcement;
    private final RoleSecretReader roleSecrets;
    private final SecretsManagerService secrets;
    private final SecretKeyAuthorizer secretKeys;
    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public WebhookSecretAccess(IamEnforcementFilter enforcement, RoleSecretReader roleSecrets,
                               SecretsManagerService secrets, SecretKeyAuthorizer secretKeys,
                               ForwardedRequestAuthorizer forwarded) {
        this.enforcement = enforcement;
        this.roleSecrets = roleSecrets;
        this.secrets = secrets;
        this.secretKeys = secretKeys;
        this.forwarded = forwarded;
    }

    /**
     * Refuses a caller that may not create a secret and put its value, or describe the key {@code keyIdentifier} it
     * names for it; null for the default key, for which AWS asks nothing. {@code secretArn} is the ARN the secret
     * {@code name} is about to get. {@link #create} checks the rest of what the caller needs on the key.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller lacks a permission it needs
     */
    void requireCallerMayStore(Caller caller, String name, String secretArn, String keyIdentifier) {
        requireCallerMay("secretsmanager:CreateSecret", secretArn, Map.of("secretsmanager:Name", List.of(name)));
        requireCallerMay(PUT_SECRET_VALUE, secretArn, Map.of(SECRET_ID, List.of(secretArn)));
        if (keyIdentifier == null || !enforcement.enforces()) {
            return;
        }
        switch (forwarded.decide(caller, List.of(DESCRIBE_KEY), keyIdentifier, secretArn)) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw new AwsException(ACCESS_DENIED, refused.message(), 403);
            case Decision.NoSuchKey missing ->
                    throw new AwsException(ACCESS_DENIED, "The KMS key " + missing.name() + " does not exist.", 403);
        }
    }

    /**
     * Creates the secret of a source for {@code caller}, which needs {@code kms:GenerateDataKey} and
     * {@code kms:Decrypt} on its key.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller may not use the key; nothing is stored then
     */
    Secret create(Caller caller, String name, String value, String keyIdentifier, List<Secret.Tag> tags,
                  String owningService, String region) {
        return enforcement.enforces()
                ? refusedAsEventBridge(() -> secretKeys.createManagedSecret(caller, name, value, keyIdentifier, tags,
                        owningService, region))
                : secrets.createSecret(name, value, null, null, keyIdentifier, tags, owningService, region);
    }

    /**
     * Refuses a caller that may not replace the value of the secret {@code secretArn}, or, when {@code readsCurrent}
     * because the new value keeps part of the current one, may not read it. Every rotation needs {@code kms:Decrypt} on
     * the key of the current value; {@link #replaceValue} checks the caller for the new one's.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller lacks a permission it needs
     */
    void requireCallerMayRotate(Caller caller, String secretArn, boolean readsCurrent, String region) {
        Map<String, List<String>> request = Map.of(SECRET_ID, List.of(secretArn));
        requireCallerMay(PUT_SECRET_VALUE, secretArn, request);
        if (readsCurrent) {
            requireCallerMay("secretsmanager:GetSecretValue", secretArn, request);
        }
        if (enforcement.enforces()) {
            refusedAsEventBridge(() -> {
                secretKeys.requireDecryptable(caller, secretArn, null, null, region);
                return null;
            });
        }
    }

    /**
     * Replaces the value of the secret {@code secretArn} for {@code caller}, which needs {@code kms:GenerateDataKey} on
     * its key.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller may not use the key; the value stays then
     */
    void replaceValue(Caller caller, String secretArn, String value, String owningService, String region) {
        if (!enforcement.enforces()) {
            secrets.rotateManagedSecretAfter(secretArn, owningService, region, () -> value, () -> { });
            return;
        }
        refusedAsEventBridge(() -> {
            secretKeys.rotateManagedSecretAfter(caller, secretArn, owningService, region, () -> value, () -> { });
            return null;
        });
    }

    /**
     * Moves the secret {@code secretArn} to the key {@code keyIdentifier}, the default one when empty, for
     * {@code caller}, which needs {@code kms:GenerateDataKey} and {@code kms:Decrypt} on it. {@code storeSource} stores
     * the source with its new key, and the secret keeps its key when that fails.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller may not use the key; nothing changes then
     */
    void changeKey(Caller caller, String secretArn, String keyIdentifier, String region, Runnable storeSource) {
        if (!enforcement.enforces()) {
            secrets.updateManagedSecretKey(secretArn, keyIdentifier, region, storeSource);
            return;
        }
        refusedAsEventBridge(() -> {
            secretKeys.updateManagedSecretKey(caller, secretArn, keyIdentifier, region, storeSource);
            return null;
        });
    }

    /** What {@code write} gives, with a refusal of Secrets Manager's (400) answered as EventBridge answers its own. */
    private static <T> T refusedAsEventBridge(Supplier<T> write) {
        try {
            return write.get();
        } catch (AwsException e) {
            if (!ACCESS_DENIED.equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException(ACCESS_DENIED, e.getMessage(), 403);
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
            throw new AwsException(ACCESS_DENIED, e.getMessage(), 403);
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
