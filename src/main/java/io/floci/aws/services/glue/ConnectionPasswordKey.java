package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The key a Data Catalog's settings have connection passwords encrypted with. "The caller of CreateConnection and
 * UpdateConnection needs at least kms:Encrypt permission on the specified AWS KMS key", and "you can set the decrypt
 * permission to enable or restrict access on the password key"
 * (https://docs.aws.amazon.com/glue/latest/webapi/API_ConnectionPasswordEncryption.html), which a crawler's role needs
 * to sign in with the password. Nothing is checked with IAM enforcement off.
 */
@ApplicationScoped
public class ConnectionPasswordKey {

    /** The request Glue makes for a crawler's role, as {@code glue.<region>.amazonaws.com}. */
    private static final Forwarded DECRYPT = new Forwarded("kms:Decrypt", "key", "kms:ViaService", "glue", false,
            null, null, null);

    private final CallerKeyRequests callerRequests;
    private final ServiceRoleRequestAuthorizer roleRequests;
    private final KmsService kms;

    @Inject
    public ConnectionPasswordKey(CallerKeyRequests callerRequests, ServiceRoleRequestAuthorizer roleRequests,
                                 KmsService kms) {
        this.callerRequests = callerRequests;
        this.roleRequests = roleRequests;
        this.kms = kms;
    }

    /**
     * Encrypts {@code password} with {@code key} for the connection {@code connectionArn}, once {@code caller} may make
     * the request {@code operation} makes to AWS KMS ({@link IamAuthorizedActions#forwarded}).
     *
     * @return the ciphertext in base64, as the connection keeps it
     * @throws AwsException AWS KMS's, where it refuses the caller or the key
     */
    String encrypt(String operation, String key, String password, String connectionArn, Caller caller) {
        callerRequests.authorize("glue:" + operation, caller, key, connectionArn, Map.of(), UnaryOperator.identity());
        return Base64.getEncoder().encodeToString(kms.encrypt(key, password.getBytes(StandardCharsets.UTF_8),
                AwsArnUtils.parse(connectionArn).region()));
    }

    /**
     * Decrypts {@code ciphertext}, a connection's password in base64, as {@code role} in {@code region}.
     *
     * @throws AwsException AWS KMS's, where it refuses the role or the ciphertext
     */
    String decrypt(ServiceRole role, String ciphertext, String region) {
        byte[] encrypted = Base64.getDecoder().decode(ciphertext);
        roleRequests.forwardedRefusal(role, DECRYPT, kms.decryptToKeyArn(encrypted, region), region)
                .ifPresent(reason -> {
                    throw new AwsException("AccessDeniedException", reason, 403);
                });
        return new String(kms.decrypt(encrypted, region), StandardCharsets.UTF_8);
    }
}
