package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.redshift.RedshiftManagedSecretAccess;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Objects;

@ApplicationScoped
public class RedshiftServerlessAdminSecrets {
    /** The service that makes the caller's requests, by its own name though the secret is owned by {@code redshift}. */
    private static final String SERVICE = "redshift-serverless";

    private final SecretsManagerService secrets;
    private final ObjectMapper mapper;
    private final RedshiftManagedSecretAccess access;

    @Inject
    public RedshiftServerlessAdminSecrets(SecretsManagerService secrets, ObjectMapper mapper,
                                          RedshiftManagedSecretAccess access) {
        this.secrets = secrets;
        this.mapper = mapper;
        this.access = access;
    }

    RedshiftServerlessAdminSecrets(SecretsManagerService secrets, ObjectMapper mapper) {
        this(secrets, mapper, null);
    }

    /** Whether {@code caller} is checked for the secret; null where the request is made for none, who is not. */
    boolean checks(Caller caller) {
        return caller != null && access.checks(caller);
    }

    /**
     * Refuses a checked {@code caller} that may not have the password of {@code namespace} managed, under the key
     * {@code kmsKeyId}, null for the one it has or the default one. The use of the key is checked as the value is
     * stored.
     */
    void requireCallerMayManage(Namespace namespace, String kmsKeyId, String region, Caller caller) {
        if (!checks(caller)) {
            return;
        }
        if (namespace.getAdminPasswordSecretArn() == null) {
            access.requireCallerMayCreate(caller, SERVICE,
                    RedshiftManagedSecretAccess.secretName(namespace.getNamespaceId()), kmsKeyId, region);
        } else {
            boolean keepsKey = Objects.equals(namespace.getAdminPasswordSecretKmsKeyId(), kmsKeyId);
            access.requireCallerMayUpdate(caller, SERVICE, namespace.getAdminPasswordSecretArn(),
                    keepsKey ? null : kmsKeyId, region);
        }
    }

    /** Refuses a checked {@code caller} that may not have the secret of {@code namespace} deleted, if it has one. */
    void requireCallerMayGiveUp(Namespace namespace, Caller caller) {
        if (checks(caller) && namespace.getAdminPasswordSecretArn() != null) {
            access.requireCallerMayDelete(caller, SERVICE, namespace.getAdminPasswordSecretArn());
        }
    }

    void create(Namespace namespace, String kmsKeyId, String region, Caller caller) {
        String name = RedshiftManagedSecretAccess.secretName(namespace.getNamespaceId());
        String description = "Managed admin credentials for Redshift Serverless namespace "
                + namespace.getNamespaceName();
        Secret secret;
        if (checks(caller)) {
            access.requireCallerMayCreate(caller, SERVICE, name, kmsKeyId, region);
            secret = access.create(caller, name, value(namespace), description, kmsKeyId, region);
        } else {
            secret = secrets.createSecret(name, value(namespace), null, description, kmsKeyId, List.of(), "redshift",
                    region);
        }
        namespace.setAdminPasswordSecretArn(secret.getArn());
        namespace.setAdminPasswordSecretKmsKeyId(kmsKeyId);
    }

    void update(Namespace namespace, String region) {
        secrets.updateSecret(namespace.getAdminPasswordSecretArn(), null,
                namespace.getAdminPasswordSecretKmsKeyId() == null ? "" : namespace.getAdminPasswordSecretKmsKeyId(), region);
        secrets.putSecretValue(namespace.getAdminPasswordSecretArn(), value(namespace), null, null, region,
                List.of("AWSCURRENT"));
    }

    /** Gives {@code current}'s secret the key and value of {@code updated} for a checked caller, or changes nothing. */
    void update(Namespace current, Namespace updated, String region, Caller caller) {
        String secretArn = updated.getAdminPasswordSecretArn();
        Runnable replaceValue = () -> access.replaceValue(caller, SERVICE, secretArn, region, () -> value(updated),
                () -> { });
        String kmsKeyId = updated.getAdminPasswordSecretKmsKeyId();
        if (Objects.equals(current.getAdminPasswordSecretKmsKeyId(), kmsKeyId)) {
            replaceValue.run();
        } else {
            access.changeKey(caller, SERVICE, secretArn, kmsKeyId, region, replaceValue);
        }
    }

    void delete(Namespace namespace, String region) {
        if (namespace.getAdminPasswordSecretArn() == null) {
            return;
        }
        try {
            secrets.deleteSecret(namespace.getAdminPasswordSecretArn(), null, true, region);
        } catch (AwsException exception) {
            if (!"ResourceNotFoundException".equals(exception.getErrorCode())) {
                throw exception;
            }
            // A namespace can still be deleted when its managed secret was already removed.
        }
    }

    Secret snapshot(Namespace namespace, String region) {
        if (namespace.getAdminPasswordSecretArn() == null) {
            return null;
        }
        return mapper.convertValue(secrets.describeSecret(namespace.getAdminPasswordSecretArn(), region), Secret.class);
    }

    void restore(Secret snapshot, String region) {
        secrets.restoreManagedSecret(mapper.convertValue(snapshot, Secret.class), region);
    }

    String value(Namespace namespace) {
        return mapper.createObjectNode().put("engine", "redshift")
                .put("username", namespace.getAdminUsername())
                .put("password", namespace.getAdminUserPassword())
                .put("dbname", namespace.getDbName())
                .put("namespaceName", namespace.getNamespaceName()).toString();
    }
}
