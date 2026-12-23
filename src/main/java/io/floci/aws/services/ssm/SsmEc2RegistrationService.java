package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.VerifiedIamSession;
import io.floci.aws.services.iam.model.SessionCredential;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

/**
 * Registers an EC2 agent's public key, and binds its heartbeat, using that instance's authenticated IMDS identity.
 * Registration is Default Host Management Configuration's, which has to be turned on for the account and Region: its
 * role setting named.
 */
@ApplicationScoped
public class SsmEc2RegistrationService {
    /** The Default Host Management Configuration setting; {@code $None} while the configuration is off. */
    static final String DEFAULT_HOST_MANAGEMENT_ROLE = "/ssm/managed-instance/default-ec2-instance-management-role";

    private final StorageBackend<String, Registration> registrations;
    private final IamService iam;
    private final Ec2Service ec2;
    private final SsmService ssm;
    private final RequestContext context;
    private final StripedLocks registrationLocks = new StripedLocks(64);

    @RegisterForReflection
    public record Registration(String instanceId, String publicKey, String keyType, Instant registeredAt) {}

    @Inject
    public SsmEc2RegistrationService(StorageFactory storage, IamService iam, Ec2Service ec2, SsmService ssm,
                                     RequestContext context) {
        this.registrations = storage.create("ssm", "ssm-ec2-registrations.json", new TypeReference<>() {});
        this.iam = iam;
        this.ec2 = ec2;
        this.ssm = ssm;
        this.context = context;
    }

    public Map<String, String> register(JsonNode request, String region) {
        SessionCredential verified = VerifiedIamSession.from(context);
        if (verified == null || iam.ec2InstanceIdentitySession(verified.getAccessKeyId()).orElse(null) != verified) {
            throw denied();
        }
        AwsArnUtils.Arn identity = AwsArnUtils.parse(verified.getEc2InstanceArn());
        String instanceId = request.path("Fingerprint").asText("");
        if (!identity.region().equals(region) || !identity.accountId().equals(context.getAccountId())
                || !verified.getEc2InstanceId().equals(instanceId)) {
            throw denied();
        }
        Instance instance = ec2.getInstance(region, instanceId).orElseThrow(SsmEc2RegistrationService::denied);
        if (!identity.accountId().equals(instance.getOwnerId()) || instance.getState() == null
                || !"running".equals(instance.getState().getName())) {
            throw denied();
        }
        if ("$None".equals(ssm.getServiceSetting(DEFAULT_HOST_MANAGEMENT_ROLE, region).getSettingValue())) {
            throw new AwsException("AccessDeniedException", "Default Host Management Configuration is not turned on "
                    + "for this account and Region.", 400);
        }
        if (request.hasNonNull("ActivationId") || request.hasNonNull("ActivationCode")) {
            throw new AwsException("ValidationException", "EC2 identity registration does not use an activation.", 400);
        }
        String keyType = request.path("PublicKeyType").asText("");
        String publicKey = request.path("PublicKey").asText("");
        if ((!"Rsa".equals(keyType) && !"rsa".equals(keyType)) || !validPublicKey(publicKey)) {
            throw new AwsException("ValidationException",
                    "PublicKey must be an RSA public key and PublicKeyType must be Rsa or rsa.", 400);
        }
        String key = region + "::" + instanceId;
        synchronized (registrationLocks.lockFor(context.getAccountId() + "::" + key)) {
            if (iam.ec2InstanceIdentitySession(verified.getAccessKeyId()).orElse(null) != verified
                    || VerifiedIamSession.from(context) != verified) {
                throw denied();
            }
            Registration current = registrations.get(key).orElse(null);
            if (current == null || !Objects.equals(current.publicKey(), publicKey)) {
                registrations.put(key, new Registration(instanceId, publicKey, keyType, Instant.now()));
            }
        }
        // Online status comes from the agent's subsequent UpdateInstanceInformation heartbeat.
        return Map.of("InstanceId", instanceId);
    }

    /**
     * Refuses an UpdateInstanceInformation heartbeat, which reports its node online, that its caller cannot make for
     * the node it names, under IAM enforcement: one naming no node, and an EC2 instance's ({@code i-}) from any caller
     * but that instance's own live IMDS session, its instance-profile or identity credentials, signature-verified and
     * stamped with the instance's ARN in the request's partition, Region and account. IAM still evaluates the call as
     * that session. A managed node's ({@code mi-}) is left to IAM on its ARN: Floci issues no managed-node
     * credentials, so no caller can be shown to be the node.
     */
    public void requireOwnHeartbeat(JsonNode request, String region) {
        String instanceId = request.path("InstanceId").asText("");
        if (instanceId.isBlank()) {
            throw new AwsException("ValidationException", "InstanceId is required.", 400);
        }
        if (!instanceId.startsWith("i-")) {
            return;
        }
        SessionCredential verified = VerifiedIamSession.from(context);
        if (verified == null || verified.getEc2InstanceArn() == null
                || iam.ec2InstanceProfileSession(verified.getAccessKeyId())
                        .or(() -> iam.ec2InstanceIdentitySession(verified.getAccessKeyId()))
                        .orElse(null) != verified) {
            throw denied();
        }
        String own = AwsArnUtils.Arn.of("ec2", region, context.getAccountId(),
                Ec2ResourceType.INSTANCE.prefix() + instanceId).toString();
        if (!own.equals(verified.getEc2InstanceArn()) || !context.getAccountId().equals(verified.getOriginAccountId())) {
            throw denied();
        }
    }

    private static boolean validPublicKey(String value) {
        if (value.isBlank() || value.length() > 8192) {
            return false;
        }
        String encoded = value;
        if (value.startsWith("-----BEGIN PUBLIC KEY-----")) {
            if (!value.stripTrailing().endsWith("-----END PUBLIC KEY-----")) {
                return false;
            }
            encoded = value.substring("-----BEGIN PUBLIC KEY-----".length(),
                    value.lastIndexOf("-----END PUBLIC KEY-----"));
        }
        try {
            byte[] der = Base64.getDecoder().decode(encoded.replaceAll("\\s", ""));
            RSAPublicKey key = (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(der));
            return key.getModulus().bitLength() >= 2048;
        } catch (GeneralSecurityException | IllegalArgumentException ignored) {
            // Invalid encodings and non-RSA keys are rejected by the caller.
            return false;
        }
    }

    private static AwsException denied() {
        return new AwsException("AccessDeniedException", "The request must identify its running EC2 instance.", 400);
    }
}
