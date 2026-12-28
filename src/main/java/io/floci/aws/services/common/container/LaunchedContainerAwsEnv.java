package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.iam.model.SessionCreds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Builds the baseline AWS SDK environment for a container Floci launches, so the workload
 * inside it can reach the emulator with working credentials. It uses the same variables
 * regardless of whether the container is a Lambda function or an ECS task.
 *
 * <p>Emulator-style, matching how a local AWS emulator satisfies the SDK credential-provider
 * chain: the SDK is pointed at Floci via {@code AWS_ENDPOINT_URL} and given injected workload,
 * host, or placeholder credentials. This mirrors how AWS itself supplies credentials to a
 * launched workload, so the container starts with usable credentials rather than an
 * empty provider chain ({@code Could not load credentials from any providers}).
 *
 * <p>With IAM enforcement on, Floci's fallback writes no credentials: a workload that brings none of its own (no
 * mounted AWS config, no session of a role) gets no AWS credentials. Such a container is also kept from asking for
 * instance metadata ({@link #NO_INSTANCE_METADATA}), unless Floci serves it. Credentials in a workload's own
 * environment, set by its owner, are the owner's choice and are kept.
 */
@ApplicationScoped
public class LaunchedContainerAwsEnv {

    private static final Logger LOG = Logger.getLogger(LaunchedContainerAwsEnv.class);

    /** Host-credential passthrough is a property of the process, so it is worth saying once. */
    private static final AtomicBoolean hostCredentialsWarned = new AtomicBoolean();

    /**
     * Keeps a container's SDK from asking for instance metadata, which its credential chain does last when it finds
     * no other credentials. Floci answers that request only for an EC2 instance and an EMR node behind its cluster's
     * relay.
     */
    public static final String NO_INSTANCE_METADATA = "AWS_EC2_METADATA_DISABLED=true";

    /** AccountResolver reads a 12-digit access-key ID as the caller's account directly. */
    private static final Pattern ACCOUNT_ID_PATTERN = Pattern.compile("\\d{12}");

    private final ContainerReachableEndpoint reachableEndpoint;
    private final UnaryOperator<String> hostEnv;
    private final BooleanSupplier iamEnforced;
    /** The services, with the account and Region, already told their containers get no credentials. */
    private final Set<String> warnedWithoutCredentials = ConcurrentHashMap.newKeySet();

    @Inject
    public LaunchedContainerAwsEnv(ContainerReachableEndpoint reachableEndpoint, EmulatorConfig config) {
        this(reachableEndpoint, System::getenv, () -> iamEnforced(config));
    }

    /** With IAM enforcement off, as outside CDI. */
    public LaunchedContainerAwsEnv(ContainerReachableEndpoint reachableEndpoint) {
        this(reachableEndpoint, System::getenv, () -> false);
    }

    /** Lets tests supply a host environment; Java cannot mutate its own process env. */
    LaunchedContainerAwsEnv(ContainerReachableEndpoint reachableEndpoint, UnaryOperator<String> hostEnv) {
        this(reachableEndpoint, hostEnv, () -> false);
    }

    LaunchedContainerAwsEnv(ContainerReachableEndpoint reachableEndpoint, UnaryOperator<String> hostEnv,
                            BooleanSupplier iamEnforced) {
        this.reachableEndpoint = reachableEndpoint;
        this.hostEnv = hostEnv;
        this.iamEnforced = iamEnforced;
    }

    /** Whether IAM enforcement is on, so Floci's fallback gives a launched workload no credentials. */
    public static boolean iamEnforced(EmulatorConfig config) {
        return config != null && config.services() != null && config.services().iam() != null
                && config.services().iam().enforcementEnabled();
    }

    /**
     * What a launcher says about a container it starts, for Floci's fallback credentials and its log line.
     *
     * @param service        the service that launches the container, as its log line names it
     * @param account        the account the container belongs to, for the log line; null where the launcher passes
     *                       the owning account to {@code sdkBaselineEnv}, which the log line then names, or has none
     * @param roleVended     whether the container gets credentials of a role through another channel, as an ECS
     *                       task does at its container credentials endpoint, so that it has credentials though its
     *                       environment holds none
     * @param metadataServed whether Floci answers the container's instance-metadata requests, as for an EC2
     *                       instance and an EMR node behind its cluster's relay
     */
    public record Launch(String service, String account, boolean roleVended, boolean metadataServed) {

        public static Launch of(String service) {
            return new Launch(service, null, false, false);
        }

        public Launch inAccount(String accountId) {
            return new Launch(service, accountId, roleVended, metadataServed);
        }

        public Launch withRoleVended(boolean vended) {
            return new Launch(service, account, vended, metadataServed);
        }

        public Launch withMetadataServed(boolean served) {
            return new Launch(service, account, roleVended, served);
        }
    }

    /**
     * Floci's fallback credentials for a workload a launcher starts without credentials of its own: none with IAM
     * enforcement on, and the SDK kept from asking for instance metadata; the {@code test} placeholder keys, with
     * {@code sessionToken}, otherwise.
     */
    public static List<String> placeholderCredentials(boolean iamEnforced, String sessionToken) {
        return placeholderCredentials(iamEnforced, false, sessionToken);
    }

    /**
     * {@link #placeholderCredentials(boolean, String)} for a container whose instance-metadata requests Floci answers
     * ({@code metadataServed}, as for an EC2 instance): with IAM enforcement on it gets no entry at all.
     */
    public static List<String> placeholderCredentials(boolean iamEnforced, boolean metadataServed,
                                                      String sessionToken) {
        if (iamEnforced) {
            return instanceMetadataEnv(true, metadataServed);
        }
        return List.of("AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=" + sessionToken);
    }

    /**
     * The entry for a container that gets no AWS environment, as it calls no AWS service of its own: with IAM
     * enforcement on its SDK is kept from asking for instance metadata, unless Floci serves it
     * ({@code metadataServed}); none otherwise.
     */
    public static List<String> instanceMetadataEnv(boolean iamEnforced, boolean metadataServed) {
        return iamEnforced && !metadataServed ? List.of(NO_INSTANCE_METADATA) : List.of();
    }

    /**
     * Says, under IAM enforcement, that {@code service}'s {@code workload} is launched without AWS credentials though
     * it names {@code roleArn}, because Floci does not vend that role's session for {@code service} yet. Once per
     * launch; nothing with enforcement off or no role named.
     */
    public static void warnRoleNotVended(boolean iamEnforced, String service, String workload, String roleArn) {
        if (iamEnforced && roleArn != null && !roleArn.isBlank()) {
            LOG.warnv("{0} {1} names the role {2}, whose session Floci does not vend for {0} yet: it gets no AWS"
                    + " credentials under IAM enforcement", service, workload, roleArn);
        }
    }

    /** {@link #warnRoleNotVended(boolean, String, String, String)} with this instance's IAM enforcement. */
    public void warnRoleNotVended(String service, String workload, String roleArn) {
        warnRoleNotVended(iamEnforced.getAsBoolean(), service, workload, roleArn);
    }

    /**
     * The baseline {@code "KEY=value"} AWS SDK environment entries for a launched container:
     * region, credentials, and the Floci endpoint the SDK should target.
     *
     * @param region            the AWS region the container should use
     * @param awsConfigMountDir  in-container directory of a mounted AWS config/credentials
     *                           directory (as in {@code ~/.aws}); when present the SDK discovers
     *                           credentials from there. Empty = inject host or placeholder credentials.
     * @param launch            what the launcher says about the container
     */
    public List<String> sdkBaselineEnv(String region, Optional<String> awsConfigMountDir, Launch launch) {
        return sdkBaselineEnv(region, awsConfigMountDir, reachableEndpoint.baseUrl(), Optional.empty(), null, launch);
    }

    /**
     * The Floci base URL this env points a launched container at, i.e. the value of the
     * {@code AWS_ENDPOINT_URL} entry above. Callers that configure something other than an
     * AWS SDK (a Fluent Bit output in a FireLens router, say) reuse it so both agree on how
     * the container reaches Floci.
     */
    public String flociEndpoint() {
        return flociEndpoint(true);
    }

    /** {@link #flociEndpoint()} for a client that signs for the Region its endpoint's name has. */
    public String flociEndpoint(String service, String region) {
        return reachableEndpoint.baseUrl(service, region);
    }

    /** Selects an endpoint compatible with the container's DNS configuration. */
    public String flociEndpoint(boolean useEmbeddedDns) {
        return reachableEndpoint.baseUrl(useEmbeddedDns);
    }

    /** Uses the configured TLS transport for a workload receiving Floci's CA trust bundle. */
    public String flociEndpointWithTls(boolean useEmbeddedDns) {
        return reachableEndpoint.baseUrlWithTls(useEmbeddedDns);
    }

    /**
     * {@link #flociEndpoint(boolean)} over https, when Floci serves TLS under a certificate that names its host:
     * what {@code ContainerBuilder.Builder.withHttpsFlociEndpoint} takes for a container that trusts Floci's CA.
     * Empty with TLS off, or for a host the certificate does not name.
     */
    public Optional<String> httpsFlociEndpoint(boolean useEmbeddedDns) {
        return reachableEndpoint.httpsBaseUrl(useEmbeddedDns);
    }

    /**
     * Builds the baseline environment with optional workload-specific session credentials.
     * Mounted AWS configuration takes precedence over both injected and fallback credentials.
     *
     * <p>Variant for a workload whose owning AWS account is known. When it falls through to
     * placeholder credentials — no mounted config, no session credentials, which is every
     * Lambda that never assumes an execution role — a 12-digit {@code ownerAccountId} is
     * injected as {@code AWS_ACCESS_KEY_ID}, and it wins over Floci's own ambient
     * {@code AWS_ACCESS_KEY_ID}. The server process's credentials describe the server, not the
     * container it launches, so they must never override a known owning account: AccountResolver
     * reads a 12-digit access-key ID as the caller's account directly, and the literal
     * {@code "test"} it would otherwise see resolves every such container to the emulator's
     * default (management) account. Account-partitioned reads and writes — EC2 security groups,
     * IAM service-linked roles — then collide or miss whenever the real resource lives elsewhere.
     */
    public List<String> sdkBaselineEnv(String region, Optional<String> awsConfigMountDir,
                                       Optional<SessionCreds> injectedCredentials, String ownerAccountId,
                                       Launch launch) {
        return sdkBaselineEnv(region, awsConfigMountDir, reachableEndpoint.baseUrl(),
                injectedCredentials, ownerAccountId, launch);
    }

    /**
     * Full variant taking the Floci endpoint the workload should target (for launchers whose workloads reach Floci
     * at an address other than the Docker-reachable one, such as Kubernetes pods reaching Floci's pod IP), optional
     * workload-specific session credentials, and the workload's owning account.
     */
    public List<String> sdkBaselineEnv(String region, Optional<String> awsConfigMountDir,
                                       String flociEndpoint, Optional<SessionCreds> injectedCredentials,
                                       String ownerAccountId, Launch launch) {
        ArrayList<String> env = new ArrayList<>();
        env.add("AWS_DEFAULT_REGION=" + region);
        env.add("AWS_REGION=" + region);
        if (mountsAwsConfig(awsConfigMountDir)) {
            // ~/.aws is mounted, so don't inject credentials. Let the SDK discover them.
            // Set explicit file paths so discovery works regardless of container HOME.
            String dir = awsConfigMountDir.get();
            env.add("AWS_SHARED_CREDENTIALS_FILE=" + dir + "/credentials");
            env.add("AWS_CONFIG_FILE=" + dir + "/config");
        } else if (injectedCredentials.isPresent() || !iamEnforced.getAsBoolean()) {
            SessionCreds credentials = injectedCredentials.orElseGet(() -> fallbackCredentials(ownerAccountId));
            env.add("AWS_ACCESS_KEY_ID=" + credentials.accessKeyId());
            env.add("AWS_SECRET_ACCESS_KEY=" + credentials.secretAccessKey());
            env.add("AWS_SESSION_TOKEN=" + credentials.sessionToken());
        } else {
            // No credentials of its own and none of a role: under IAM enforcement the workload gets none, and is kept
            // from asking for instance metadata Floci does not serve.
            if (!launch.metadataServed()) {
                env.add(NO_INSTANCE_METADATA);
            }
            warnWithoutCredentials(region, ownerAccountId, launch);
        }
        env.add("FLOCI_HOSTNAME=" + URI.create(flociEndpoint).getHost());
        env.add("FLOCI_ENDPOINT=" + flociEndpoint);
        env.add("AWS_ENDPOINT_URL=" + flociEndpoint);
        return env;
    }

    /**
     * The credentials {@link #sdkBaselineEnv} gives a launched container that has neither a mounted
     * AWS configuration nor a session of its own: for a client that takes credentials rather than
     * the environment, so both agree on them. With IAM enforcement on there are none, and each of the
     * three values is empty.
     */
    public SessionCreds fallbackCredentials(String ownerAccountId) {
        if (iamEnforced.getAsBoolean()) {
            return new SessionCreds("", "", "");
        }
        // The launched container is a distinct principal from the Floci server process, so
        // its identity comes from the workload's owning account when we know it; Floci's own
        // env vars are the fallback for launch paths that don't (ownerAccountId == null).
        String ak = hostEnv.apply("AWS_ACCESS_KEY_ID");
        String sk = hostEnv.apply("AWS_SECRET_ACCESS_KEY");
        String st = hostEnv.apply("AWS_SESSION_TOKEN");
        boolean hasOwnerAccountId = isAccountId(ownerAccountId);
        if (!hasOwnerAccountId && (ak != null || sk != null || st != null)
                && hostCredentialsWarned.compareAndSet(false, true)) {
            // The container runs workload code, so surface that it is being handed the
            // credentials Floci itself was started with (an exported key pair, aws-vault, a
            // CI runner) rather than placeholders. Mount ~/.aws via aws-config-path, or give
            // the workload a role Floci knows, to keep host credentials out of it.
            // Once per process: ephemeral containers relaunch per invocation, and a warning
            // repeated on every launch is one people learn to scroll past. Only fires when
            // Floci's own ambient credentials are actually forwarded — the owner-account
            // branch below never forwards them, so the warning would otherwise be false.
            LOG.warnf("Forwarding Floci's own AWS credentials from the environment "
                    + "(AWS_ACCESS_KEY_ID=%s...) into launched containers", abbreviate(ak));
        }
        // The numeric owner-account access key is only ever validated (by the S3, RDS and
        // ElastiCache SigV4 checks) when paired with the literal "test" secret and session
        // token — never with Floci's own ambient secret, which those checks know nothing
        // about and which would produce a credential pair nothing can verify.
        return new SessionCreds(hasOwnerAccountId ? ownerAccountId : (ak != null ? ak : "test"),
                hasOwnerAccountId ? "test" : (sk != null ? sk : "test"),
                hasOwnerAccountId ? "test" : (st != null ? st : "test"));
    }

    /**
     * Whether {@link #sdkBaselineEnv(String, Optional, String, Optional, String, Launch)} with these arguments hands
     * the workload credentials of the host: a mounted AWS config directory, or Floci's own
     * {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY} or {@code AWS_SESSION_TOKEN} where the workload has no
     * session of its own, IAM enforcement is off and no owning account stands in for them. Such a workload must keep
     * Floci's endpoint: by the real AWS names, those credentials could reach AWS.
     */
    public boolean forwardsHostCredentials(Optional<String> awsConfigMountDir,
                                           Optional<SessionCreds> injectedCredentials, String ownerAccountId) {
        if (mountsAwsConfig(awsConfigMountDir)) {
            return true;
        }
        if (injectedCredentials.isPresent() || iamEnforced.getAsBoolean() || isAccountId(ownerAccountId)) {
            return false;
        }
        return hostEnv.apply("AWS_ACCESS_KEY_ID") != null || hostEnv.apply("AWS_SECRET_ACCESS_KEY") != null
                || hostEnv.apply("AWS_SESSION_TOKEN") != null;
    }

    private static boolean mountsAwsConfig(Optional<String> awsConfigMountDir) {
        return awsConfigMountDir.isPresent() && !awsConfigMountDir.get().isBlank();
    }

    private static boolean isAccountId(String ownerAccountId) {
        return ownerAccountId != null && ACCOUNT_ID_PATTERN.matcher(ownerAccountId).matches();
    }

    /**
     * Says once per service, account and Region, not on every launch, that IAM enforcement leaves its containers
     * without AWS credentials; each launch is logged at debug level. A container whose role is vended another way
     * is not one of them.
     */
    private void warnWithoutCredentials(String region, String ownerAccountId, Launch launch) {
        if (launch.roleVended()) {
            return;
        }
        String service = launch.service() != null ? launch.service() : "A launcher";
        String account = launch.account() != null ? launch.account() : ownerAccountId;
        if (account == null || !ACCOUNT_ID_PATTERN.matcher(account).matches()) {
            account = "the default account";
        }
        if (warnedWithoutCredentials.add(service + "|" + account + "|" + region)) {
            LOG.warnv("IAM enforcement: {0} launches containers in {1}, {2}, with no AWS credentials: they bring none"
                    + " of their own and name no role Floci vends a session for", service, account, region);
        } else {
            LOG.debugv("IAM enforcement: a container {0} launches in {1}, {2}, gets no AWS credentials", service,
                    account, region);
        }
    }

    /** Enough of an access key to identify which credentials leaked, without logging the key. */
    private static String abbreviate(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return "<unset>";
        }
        return accessKeyId.length() <= 4 ? accessKeyId : accessKeyId.substring(0, 4);
    }
}
