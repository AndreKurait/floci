package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The customer managed keys configuration data is encrypted with
 * (https://docs.aws.amazon.com/appconfig/latest/userguide/appconfig-security.html): a hosted version's, which its
 * profile names when the version is created, and a deployment's, which StartDeployment names. AppConfig generates a
 * data key under each as the caller who creates the version or starts the deployment, and decrypts as the caller who
 * reads the version, deploys it or retrieves what is deployed. Which operation makes which requests, and the
 * encryption context each carries, comes from the generated table ({@link IamAuthorizedActions#forwarded}).
 *
 * <p>AppConfig relays what AWS KMS answers as a {@code BadRequestException}, with the AWS SDK for Java's description of
 * the call after AWS KMS's own text, as AWS's evaluation suite records for each of these operations.
 */
@ApplicationScoped
public class AppConfigKeys {

    private static final String CREATE_VERSION = "appconfig:CreateHostedConfigurationVersion";
    private static final String READ_VERSION = "appconfig:GetHostedConfigurationVersion";
    private static final String DEPLOY = "appconfig:StartDeployment";
    private static final String RETRIEVE = "appconfig:GetLatestConfiguration";
    private static final String KMS_SDK_SERVICE = "AWSKMS";
    private static final int KMS_STATUS = 400;

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public AppConfigKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /**
     * Has {@code caller} encrypt the hosted version {@code versionArn} with the key {@code keyArn} names, by the ARN of
     * the key or of an alias.
     *
     * @return the ARN of the key itself, which decrypts the version whatever the alias names later
     * @throws AwsException {@code BadRequestException} where the caller may not, or the key cannot
     */
    String encryptVersion(String keyArn, String versionArn, Caller caller) {
        return encrypt(use(CREATE_VERSION, false), keyArn, versionArn, caller);
    }

    /** As {@link #encryptVersion}, for the data the deployment {@code deploymentArn} serves. */
    String encryptDeployment(String keyArn, String deploymentArn, Caller caller) {
        return encrypt(use(DEPLOY, false), keyArn, deploymentArn, caller);
    }

    /** Has {@code caller} decrypt the hosted version {@code versionArn}, encrypted with {@code dataKey}, to read it. */
    void decryptVersion(String dataKey, String versionArn, Caller caller) {
        decrypt(use(READ_VERSION, false), dataKey, versionArn, caller);
    }

    /** As {@link #decryptVersion}, to deploy it. */
    void decryptDeployedVersion(String dataKey, String versionArn, Caller caller) {
        decrypt(use(DEPLOY, true), dataKey, versionArn, caller);
    }

    /** Has {@code caller} decrypt what the deployment {@code deploymentArn} serves, encrypted with {@code dataKey}. */
    void decryptDeployment(String dataKey, String deploymentArn, Caller caller) {
        decrypt(use(RETRIEVE, false), dataKey, deploymentArn, caller);
    }

    private String encrypt(Forwarded use, String keyArn, String holderArn, Caller caller) {
        check(use, keyArn, holderArn, caller);
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        return kms.findKeyArnOfAccount(keyArn, holder.accountId(), holder.region()).orElseThrow(() ->
                new IllegalStateException("AWS KMS accepts the key " + keyArn + " and holds none under it"));
    }

    private void decrypt(Forwarded use, String dataKey, String holderArn, Caller caller) {
        check(use, dataKey, holderArn, caller);
    }

    /**
     * Refuses a key AWS KMS would refuse the request {@code use} on: one of another Region, which the endpoint of the
     * holder's does not serve, one the caller may not use, and one that is not an enabled symmetric encryption key.
     */
    private void check(Forwarded use, String keyArn, String holderArn, Caller caller) {
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        String keyRegion = AwsArnUtils.isArnFor(keyArn, "kms") ? AwsArnUtils.parse(keyArn).region() : holder.region();
        if (!holder.region().equals(keyRegion)) {
            throw relayed(new AwsException("NotFoundException", "Invalid arn " + keyRegion, KMS_STATUS));
        }
        Optional<AwsException> refused = kms.dataKeyRefusal(keyArn, holder.accountId(), holder.region())
                .map(KeyRefusal::error);
        try {
            requests.authorize(List.of(use), caller, keyArn, holderArn, Map.of(), missing -> refused.orElse(missing));
        } catch (AwsException refusal) {
            throw relayed(refusal);
        }
        if (refused.isPresent()) {
            throw relayed(refused.get());
        }
    }

    private static AwsException relayed(AwsException answer) {
        return new AwsException("BadRequestException", AwsErrorMessages.relayedBySdkV1(answer.getMessage(),
                KMS_SDK_SERVICE, KMS_STATUS, answer.getErrorCode()), 400);
    }

    /** The one request {@code operation} makes on the key of its {@code source}, or on that of what it writes. */
    private static Forwarded use(String operation, boolean source) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(operation).stream()
                .filter(use -> use.source() == source).toList();
        if (uses.size() != 1) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " " + uses.size()
                    + " requests to AWS KMS on its " + (source ? "source" : "own") + " key, not one");
        }
        return uses.getFirst();
    }
}
