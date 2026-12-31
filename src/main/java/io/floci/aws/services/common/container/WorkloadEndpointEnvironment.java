package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * When Floci answers the real AWS service names itself ({@code floci.dns.spoof-aws-endpoints}), a workload that
 * resolves names through Floci reaches a service by its regional name as it does on AWS, so no variable names Floci's
 * address in it. An {@code AWS_ENDPOINT_URL} there would send the SDK to Floci under a name that no AWS endpoint
 * carries. The variables a function, task or guest declares itself are applied after these and are never removed.
 *
 * <p>The variables stay whenever Floci cannot tell that its resolver answers the workload, and whenever the workload
 * carries credentials of the host: without Floci's resolver the SDK would resolve the real AWS names and send those
 * credentials to AWS.
 */
public final class WorkloadEndpointEnvironment {

    private static final Logger LOG = Logger.getLogger(WorkloadEndpointEnvironment.class);

    private static final List<String> EXACT = List.of("AWS_ENDPOINT_URL", "FLOCI_ENDPOINT", "FLOCI_HOSTNAME");

    /** Why a workload keeps the variables: Floci's own AWS credentials are in its environment. */
    public static final String HOST_CREDENTIALS = "host credentials forwarded";
    /** Why a workload keeps the variables: the host's AWS config directory is mounted in it. */
    public static final String MOUNTED_AWS_CONFIG = "mounted AWS config";
    /** Why a workload keeps the variables: its protected network namespace was given no resolver of Floci's. */
    public static final String NO_NAMESPACE_RESOLVER = "no Floci resolver in its network namespace";
    /** Why a workload keeps the variables: it names a DNS server of its own. */
    public static final String OWN_DNS_SERVER = "a DNS server of its own";
    /** Why a workload keeps the variables: a resolver file of its own is mounted over Floci's. */
    public static final String OWN_RESOLVER_FILE = "a resolver file of its own";

    /** The launchers and reasons already said at INFO, which later launches say at debug level. */
    private static final Set<String> KEPT_NOTICES = ConcurrentHashMap.newKeySet();
    /** The launchers whose unreachable endpoint was already warned of. */
    private static final Set<String> UNREACHABLE_NOTICES = ConcurrentHashMap.newKeySet();

    private WorkloadEndpointEnvironment() {
    }

    /**
     * Whether a workload reaches AWS services by their own names, with Floci answering them. VPC routing of the public
     * AWS API alone does not count: it carries the calls, but only DNS spoofing makes Floci's DNS answer the names,
     * which would otherwise resolve to AWS itself.
     *
     * @param resolvesThroughFloci whether the workload's resolver is Floci's: the resolver Floci set in its protected
     *                             namespace, or Floci's embedded DNS, reachable on its network, with no DNS server of
     *                             the workload's own
     */
    public static boolean reachesAwsByName(EmulatorConfig config, boolean resolvesThroughFloci) {
        return resolvesThroughFloci && config.dns().spoofAwsEndpoints();
    }

    /**
     * Whether Floci's endpoint variables are removed from a workload: it reaches AWS by name and carries none of the
     * host's credentials. A workload Floci would answer the AWS names for that keeps them says why, through
     * {@link #keptBecause}.
     *
     * @param launcher        names the launcher, as "Lambda"
     * @param withoutResolver why the workload does not resolve through Floci, as {@link #noResolverOn}; null when it
     *                        does. Asked only when Floci answers the AWS names
     * @param hostCredentials which of the host's credentials it carries, {@link #HOST_CREDENTIALS} or
     *                        {@link #MOUNTED_AWS_CONFIG}; null for none. Asked only when Floci answers the AWS names
     */
    public static boolean removesEndpointVariables(EmulatorConfig config, String launcher,
                                                   Supplier<String> withoutResolver,
                                                   Supplier<String> hostCredentials) {
        if (!reachesAwsByName(config, true)) {
            return false;
        }
        String kept = Optional.ofNullable(withoutResolver.get()).orElseGet(hostCredentials);
        if (kept == null) {
            return true;
        }
        keptBecause(launcher, kept);
        return false;
    }

    /**
     * Says why a workload of {@code launcher} that could reach AWS by name keeps Floci's endpoint variables: at INFO
     * once per launcher and reason, so an operator who expects AWS-name parity can see what stands in its way, and at
     * debug level after that.
     */
    public static void keptBecause(String launcher, String reason) {
        if (KEPT_NOTICES.add(launcher + "|" + reason)) {
            LOG.infov("{0} keeps Floci''s endpoint variables in workloads that could reach AWS by name: {1}",
                    launcher, reason);
        } else {
            LOG.debugv("{0} keeps Floci''s endpoint variables in a workload: {1}", launcher, reason);
        }
    }

    /**
     * Warns that the endpoint variables kept in a workload of {@code launcher}, in a protected namespace, name an
     * address it cannot reach: with VPC routing its namespace drops what goes to Floci's own address. Its calls then
     * time out, which says nothing of the cause. At WARN once per launcher, and at debug level after that. Silent
     * without VPC routing, and where both settings are on, as {@link #keptBecause} then said what keeps the variables.
     */
    public static void warnIfUnreachable(EmulatorConfig config, String launcher) {
        if (!config.network().vpcRouting().enabled()
                || config.network().vpcRouting().publicAwsApi() && config.dns().spoofAwsEndpoints()) {
            return;
        }
        LOG.logv(UNREACHABLE_NOTICES.add(launcher) ? Logger.Level.WARN : Logger.Level.DEBUG,
                "{0} workloads in a VPC cannot reach the AWS_ENDPOINT_URL Floci gives them, so their AWS calls time out: "
                        + "VPC routing drops their traffic to Floci''s own address. Set both "
                        + "FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true and FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true to let "
                        + "them call AWS by its own names along the routes of their subnet.", launcher);
    }

    /** Why a workload on {@code network}, Docker's default bridge when empty, has no resolver of Floci's. */
    public static String noResolverOn(Optional<String> network) {
        return "no Floci resolver on " + network.filter(name -> !name.isBlank()).orElse("the default bridge network");
    }

    /** Whether {@code assignment}, a {@code NAME=value} environment entry, sets one of Floci's endpoint variables. */
    public static boolean isEndpointVariable(String assignment) {
        int equals = assignment.indexOf('=');
        String name = equals < 0 ? assignment : assignment.substring(0, equals);
        return EXACT.contains(name) || name.startsWith("AWS_ENDPOINT_URL_");
    }

    /** Removes Floci's endpoint variables from {@code environment}, a list of {@code NAME=value} entries. */
    public static void strip(List<String> environment) {
        environment.removeIf(WorkloadEndpointEnvironment::isEndpointVariable);
    }
}
