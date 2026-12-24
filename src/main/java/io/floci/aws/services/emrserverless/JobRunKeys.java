package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.emrserverless.model.Application;
import io.floci.aws.services.emrserverless.model.StartJobRunRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The AWS KMS keys a job run names for its logs and for its workers' disks. "The user who submits the job must have
 * permissions to use the key", and "If the user who submits the job lacks the KMS key permissions, EMR Serverless
 * rejects the job run submission" (EMR Serverless user guide,
 * <a href="https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/jobs-log-encryption.html">Encrypting
 * logs</a> and
 * <a href="https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/disk-encryption-cmk.html">Disk Encryption
 * with KMS CMK</a>). Which requests that takes comes from the generated table ({@link IamAuthorizedActions#jobRunKey}).
 */
@ApplicationScoped
public class JobRunKeys {

    private static final String DISK_ENCRYPTION = "diskEncryptionConfiguration";

    private final CallerKeyRequests requests;

    @Inject
    public JobRunKeys(CallerKeyRequests requests) {
        this.requests = requests;
    }

    /**
     * A key a run names, the configuration naming it and the encryption context that configuration gives, by which the
     * key is used.
     */
    record NamedKey(String configuration, String arn, Map<String, String> context) {
    }

    /**
     * Refuses the submission of {@code request} to {@code app} by a {@code caller} whose policies or the key's do not
     * allow each request EMR Serverless makes for a key of the run. Nothing with IAM enforcement off. No page names the
     * error, so it is the {@code AccessDeniedException} AWS KMS's own refusal carries: unmeasured against AWS.
     *
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where one of the requests is refused or
     *         IAM cannot tell the caller; {@code ValidationException} where AWS KMS holds nothing under the key
     */
    void authorize(Caller caller, Application app, StartJobRunRequest request) {
        for (NamedKey key : named(app, request)) {
            requests.authorize(IamAuthorizedActions.jobRunKey(key.configuration(), key.context().keySet()), caller,
                    key.arn(), app.getArn(), key.context(), missing -> new AwsException("ValidationException",
                            "The key of " + key.configuration() + " cannot be used: " + missing.getMessage(), 400));
        }
    }

    /** Refuses a run that names a key, for a submission that says nobody to ask for it. */
    static void requireNone(Application app, StartJobRunRequest request) {
        List<NamedKey> keys = named(app, request);
        if (!keys.isEmpty()) {
            throw new IllegalStateException("Nobody is named to use the keys of the job run: " + keys);
        }
    }

    /**
     * The keys the run {@code request} asks of {@code app} is encrypted with: that of each place its logs go to, and
     * that of its workers' disks. The run's own configuration supersedes the application's: "You can also override the
     * application's default by specifying a disk encryption configuration when submitting a job".
     */
    static List<NamedKey> named(Application app, StartJobRunRequest request) {
        Map<String, Object> overrides = request == null ? null : request.getConfigurationOverrides();
        List<NamedKey> keys = new ArrayList<>();
        addKey(keys, EmrServerlessJobRunService.S3_MONITORING,
                EmrServerlessJobRunService.s3Monitoring(app, overrides));
        addKey(keys, EmrServerlessJobRunService.MANAGED_PERSISTENCE,
                EmrServerlessJobRunService.managedPersistence(app, overrides));
        addKey(keys, EmrServerlessJobRunService.CLOUD_WATCH_LOGGING,
                EmrServerlessJobRunService.cloudWatchLogging(app, overrides));
        addKey(keys, DISK_ENCRYPTION, diskEncryption(app, overrides));
        return keys;
    }

    private static Map<?, ?> diskEncryption(Application app, Map<String, Object> overrides) {
        if (overrides != null && overrides.get(DISK_ENCRYPTION) instanceof Map<?, ?> configuration) {
            return configuration;
        }
        return app.getDiskEncryptionConfiguration() == null ? null
                : app.getDiskEncryptionConfiguration().getProperties();
    }

    private static void addKey(List<NamedKey> keys, String name, Map<?, ?> configuration) {
        if (configuration != null
                && configuration.get(EmrServerlessJobRunService.ENCRYPTION_KEY) instanceof String arn) {
            keys.add(new NamedKey(name, arn, DISK_ENCRYPTION.equals(name) ? context(configuration) : Map.of()));
        }
    }

    // The model's map of strings, each of one character or more; a pair of another kind is no condition's to decide.
    private static Map<String, String> context(Map<?, ?> configuration) {
        Map<String, String> context = new LinkedHashMap<>();
        if (configuration.get("encryptionContext") instanceof Map<?, ?> pairs) {
            pairs.forEach((key, value) -> {
                if (!(value instanceof String text) || text.isBlank()) {
                    throw new AwsException("ValidationException", "The value of " + key + " in the encryptionContext"
                            + " of " + DISK_ENCRYPTION + " must be a string that is not empty", 400);
                }
                context.put(String.valueOf(key), text);
            });
        }
        return context;
    }
}
