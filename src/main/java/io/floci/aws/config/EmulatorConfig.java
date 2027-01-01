package io.floci.aws.config;

import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.core.config.CoreDnsConfig;
import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.CoreInitHooksConfig;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.CoreTlsConfig;
import io.floci.core.config.FlociCoreConfig;
import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithConverter;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

@ConfigMapping(prefix = "floci")
public interface EmulatorConfig extends FlociCoreConfig {

    @Override
    @WithDefault("4566")
    int port();

    @Override
    @WithDefault("http://localhost:4566")
    String baseUrl();

    /**
     * When set, overrides the hostname in base-url for URLs returned in API responses
     * (e.g. SQS QueueUrl, SNS TopicArn). This is needed in multi-container Docker setups
     * where "localhost" in the response URL would resolve to the wrong container.
     *
     * Example: FLOCI_HOSTNAME=floci makes SQS return
     * http://floci:4566/000000000000/my-queue instead of http://localhost:4566/...
     *
     * Equivalent to LocalStack's LOCALSTACK_HOSTNAME.
     */
    @Override
    Optional<String> hostname();

    /**
     * Returns the effective base URL, taking hostname and TLS into account.
     * If hostname is set, replaces the host in baseUrl with it.
     * If TLS is enabled, switches the scheme from http:// to https://.
     */
    default String effectiveBaseUrl() {
        String url = hostname()
                .map(h -> baseUrl().replaceFirst("://[^:/]+(:\\d+)?", "://" + h + "$1"))
                .orElse(baseUrl());
        if (tls().enabled() && url.startsWith("http://")) {
            url = "https://" + url.substring(7);
        }
        return url;
    }

    /**
     * The address IoT Core's DescribeEndpoint returns for every endpoint type, also the domain
     * name of the AWS-managed domain configurations: {@code floci.services.iot.endpoint-address}
     * when set, otherwise the host and port of {@link #effectiveBaseUrl()}.
     */
    default String iotEndpointAddress() {
        return services().iot().endpointAddress()
                .map(String::strip)
                .filter(address -> !address.isEmpty())
                .orElseGet(() -> URI.create(effectiveBaseUrl()).getAuthority());
    }

    /**
     * The address containers Floci starts use to reach it, when one is configured: {@code
     * floci.docker.host-override}, or else the deprecated {@code
     * floci.services.lambda.docker-host-override}, whose first use logs a warning. Empty when
     * neither is set; a blank value is returned as configured, and callers treat it as unset.
     */
    @WithDefault("us-east-1") // partition-literal: the configurable default region
    String defaultRegion();

    @WithDefault("us-east-1a") // partition-literal: the configurable default availability zone
    String defaultAvailabilityZone();

    @WithDefault("000000000000")
    String defaultAccountId();

    PartitionsConfig partitions();

    /**
     * Which AWS partition the deployment serves. Normally derived from {@link #defaultRegion()}
     * ({@code cn-north-1} means {@code aws-cn}); {@code id} pins it explicitly, and startup
     * refuses a value that names no partition or contradicts the default region.
     */
    interface PartitionsConfig {
        Optional<String> id();

        /**
         * Refuse requests signed for a service AWS does not publish in the request's partition
         * (CloudFront in GovCloud, Lightsail in China). On AWS such a request never reaches
         * an API because its endpoint does not resolve; Floci serves every enabled service in
         * every partition unless this is set.
         */
        @WithDefault("false")
        boolean strict();

        /**
         * Accept a request whose SigV4 credential scope names a region that no partition
         * publishes or admits by its region pattern ({@code polygondwanaland-west-1}). Refused by
         * default, as moto ({@code MOTO_ALLOW_NONEXISTENT_REGION}) and LocalStack
         * ({@code ALLOW_NONSTANDARD_REGIONS}) do, because on AWS such a request never resolves a
         * host; set this to give every label its own region namespace, as Floci did before.
         */
        @WithDefault("false")
        boolean allowUnknownRegions();
    }

    /**
     * Path to a shared mock-response configuration file used by the fixed-stub AI services
     * (Textract, Comprehend, Rekognition) to return a caller-configured response instead of
     * their default canned stub. See {@link io.floci.aws.core.common.AiMockConfigLoader}.
     * Equivalent to Step Functions' {@code SFN_MOCK_CONFIG}, but shared across services since
     * mocking here is opt-in on top of an always-available default, not the only way to invoke
     * an action.
     */
    Optional<String> aiMockConfigFile();

    @Override
    StorageConfig storage();

    @Override
    DnsConfig dns();

    NetworkConfig network();

    AuthConfig auth();

    SecurityConfig security();

    ServicesConfig services();

    @Override
    DockerConfig docker();

    @Override
    InitHooksConfig initHooks();

    @Override
    TlsConfig tls();

    ProtocolsConfig protocols();

    /** The opt-in log of every request and response, one JSON object per line, for debugging. */
    RequestLogConfig requestLog();

    interface RequestLogConfig {
        /** Write each request and its response to {@link #file()}. Env: FLOCI_REQUEST_LOG_ENABLED */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where the log is written, one JSON object per line (JSONL); {@code ./floci-requests.jsonl} when unset. It
         * holds request and response bodies as plain text, which can include secrets: known secret headers and query
         * parameters are redacted, but a secret inside a body is not. Env: FLOCI_REQUEST_LOG_FILE
         */
        Optional<String> file();
    }

    interface NetworkConfig {
        SecurityGroupEnforcementConfig securityGroupEnforcement();
        VpcRoutingConfig vpcRouting();
    }

    interface VpcRoutingConfig {
        String PUBLIC_AWS_API_ADDRESS = "192.0.2.1";
        String PUBLIC_ALB_HTTPS_ADDRESS = "192.0.2.2";
        /** S3 and DynamoDB names, for a subnet whose route table a gateway endpoint for that service lists. */
        String GATEWAY_S3_ADDRESS = "192.0.2.3";
        String GATEWAY_DYNAMODB_ADDRESS = "192.0.2.4";

        @WithDefault("false")
        boolean enabled();

        /** Routes spoofed AWS API names from known VPC clients through their public NAT gateways. */
        @WithDefault("false")
        boolean publicAwsApi();

        /** Explicit IPv4 front door for the public TCP bridge and matching recursive VPC DNS answers. */
        Optional<String> publicAwsApiUpstreamHost();

        @WithDefault("80")
        int publicAwsApiUpstreamHttpPort();

        @WithDefault("443")
        int publicAwsApiUpstreamHttpsPort();

        /** Sends public HTTPS through Floci's SNI listener, retaining the selected HTTP upstream. */
        @WithDefault("false")
        boolean publicAwsApiNativeHttps();

        /** Exact additional peer names served by the selected public endpoint front door. */
        Optional<List<String>> publicAwsApiHosts();
    }

    interface SecurityGroupEnforcementConfig {
        @WithDefault("false")
        boolean enabled();

        @WithDefault("floci/network-helper:local")
        String helperImage();

        /**
         * How many protected helpers receive a security-group policy write, or a liveness inspection, at
         * once in one policy pass. Every policy names every managed peer, so each registration or
         * retirement of a protected endpoint rewrites every helper's policy; a larger value shortens that
         * pass, during which security-group, load balancer and Auto Scaling calls wait, at the cost of more
         * concurrent Docker requests. VPC route reconciliation writes helpers at the same width. Values below
         * 1 mean the default.
         */
        @WithDefault("64")
        int policyWriteConcurrency();
    }

    interface ProtocolsConfig {
        /**
         * Maximum HTTP request body size, in megabytes. Feeds
         * {@code quarkus.http.limits.max-body-size} in {@code application.yml}.
         *
         * <p>Moved here from the {@code floci} root in 2.x. The former flat key
         * {@code floci.max-request-size} (env {@code FLOCI_MAX_REQUEST_SIZE}) still works
         * (see {@link AwsIdentity}), but is deprecated.
         */
        @WithDefault("2048")
        int maxRequestSize();

        /**
         * When enabled, requests carrying an RPC protocol signal that no
         * supported wire protocol claims are rejected per the Smithy
         * wire-protocol-selection guide (e.g. an unknown Smithy-Protocol header
         * value, a recognized-but-unimplemented rpc-v2-json request, or an
         * X-Amz-Target post with a foreign content type). When disabled such
         * requests are logged and pass through to JAX-RS matching, and are then
         * handled as the protocol of the route that serves them.
         */
        @WithDefault("false")
        boolean strictClaiming();

        /**
         * When enabled, a REST request whose SigV4 credential scope names a service
         * absent from the catalog is rejected with {@code UnknownOperationException}
         * instead of falling through JAX-RS matching into S3's path-style routes,
         * where it surfaces as a misleading {@code NoSuchBucket} (issue #1754).
         *
         * <p>On by default. Turn it off if Floci serves a route whose signing scope
         * is not yet enumerated in the catalog: the request then falls through as it
         * did before, rather than failing with a 404 that has no workaround.
         */
        @WithDefault("true")
        boolean rejectUnknownServiceScope();
    }

    interface DnsConfig extends CoreDnsConfig {
        /**
         * A local IPv4 address to bind and advertise for UDP/TCP DNS on port 53.
         * Enables the resolver for a host process as well as a container. When unset,
         * DNS starts automatically only inside a container, on its selected network.
         * Workload containers must be able to reach this address.
         * Env: {@code FLOCI_DNS_LISTEN_ADDRESS}.
         */
        Optional<String> listenAddress();

        /**
         * Suffixes served only from live resource records or a matching VPC forwarding rule.
         * Unknown names return NXDOMAIN instead of wildcard spoofing or upstream recursion.
         * Env: {@code FLOCI_DNS_AUTHORITATIVE_SUFFIXES}, comma-separated.
         */
        Optional<List<String>> authoritativeSuffixes();

        /**
         * Whether the listeners the containers Floci launches resolve through forward names Floci does not own to the
         * upstream resolvers ({@code /etc/resolv.conf}'s, then {@link #containerFallbackServers()}), as a VPC's
         * Amazon-provided resolver resolves public names. Unset means {@code true}. With {@code false} those listeners
         * answer Floci's own names (its suffixes, resource records, the EKS private endpoint, EC2 private DNS names)
         * and refuse every other name, as the host listener does: for owned networks whose evidence must show no
         * external resolution. A Route 53 Resolver forwarding rule still sends the names it matches to its targets.
         * Env: {@code FLOCI_DNS_FORWARD_ENABLED}
         */
        Optional<Boolean> forwardEnabled();

        /**
         * Whether a name that has been deleted goes on getting its last answer until the TTL of that answer has passed,
         * as from the cache of a VPC's Amazon-provided resolver. A new or changed record answers at once either way.
         * Env: {@code FLOCI_DNS_RESOLVER_CACHE}
         */
        @WithDefault("false")
        boolean resolverCache();

        /**
         * When {@code true}, the embedded DNS server also answers A queries for every AWS
         * partition's DNS and dual-stack suffix (amazonaws.com, api.aws, amazonaws.com.cn,
         * api.amazonwebservices.com.cn, amazonaws.eu, api.amazonwebservices.eu, c2s.ic.gov,
         * api.aws.ic.gov, sc2s.sgov.gov, api.aws.scloud, cloud.adc-e.uk,
         * api.cloud-aws.adc-e.uk, csp.hci.ic.gov, api.aws.hci.ic.gov) and every subdomain
         * (any depth: {@code sts.amazonaws.com},
         * {@code organizations.us-east-1.amazonaws.com}, virtual-hosted S3 like
         * {@code bucket.s3.us-east-1.amazonaws.com}) with Floci's container IP,
         * LocalStack-style transparent endpoint injection. Tools that construct SDK
         * clients with explicit real-AWS endpoints (overriding {@code AWS_ENDPOINT_URL})
         * then land on Floci instead of escaping to real AWS.
         *
         * <p>Combine with {@code floci.tls.enabled=true} so hardcoded {@code https://}
         * endpoints are served on port 443 with a certificate covering the AWS wildcards.
         *
         * <p>Off by default: it hijacks all real-AWS traffic from spawned containers, including
         * live suffixes such as {@code api.aws} and {@code amazonaws.eu}.
         * Env: {@code FLOCI_DNS_SPOOF_AWS_ENDPOINTS}
         */
        @WithDefault("false")
        boolean spoofAwsEndpoints();

        /**
         * When Floci runs natively, the UDP port of a resolver on {@code 127.0.0.1} that answers the names the
         * embedded DNS server answers for containers, Cloud Map {@code <service>.<namespace>} and Route 53 private
         * zones among them, so the host's own resolver can be pointed at Floci for them. It refuses every other
         * name rather than forwarding it. Unset by default, which starts no listener. When Floci runs in Docker,
         * publish the container's port 53/udp instead.
         * Env: {@code FLOCI_DNS_HOST_PORT}
         */
        OptionalInt hostPort();

        /**
         * When Floci runs natively on a host with a {@code docker0} bridge, the embedded DNS server also listens on
         * that bridge's address, port 53, and the containers Floci launches resolve through it, as they do when
         * Floci runs in Docker. Port 53 needs root or {@code CAP_NET_BIND_SERVICE}; without either, Floci logs how
         * to grant it and the containers keep resolving through Docker. The EC2 metadata server's listener on that
         * address follows this switch too.
         * Env: {@code FLOCI_DNS_BRIDGE_LISTENER_ENABLED}
         */
        @WithDefault("true")
        boolean bridgeListenerEnabled();
    }

    interface SecurityConfig {
        Optional<List<String>> extraCorsAllowedOrigins();
        Optional<List<String>> extraCorsAllowedHeaders();
        Optional<List<String>> extraCorsExposeHeaders();

        @WithDefault("false")
        boolean disableCorsHeaders();

        @WithDefault("false")
        boolean allowPrivateJwtTargets();

        /**
         * Whether to grant Private Network Access preflights (respond with
         * {@code Access-Control-Allow-Private-Network: true}) when the browser asks.
         * Only takes effect after the origin already passes the CORS allow-list, so a
         * page served from a public/secure origin can reach this loopback backend.
         *
         * <p>Off by default: it lets a public origin reach the private network, so it
         * must be opted into explicitly.</p>
         */
        @WithDefault("false")
        boolean corsAllowPrivateNetwork();

        /**
         * Whether Floci may listen outside loopback (127.0.0.0/8, ::1, localhost), through
         * {@code quarkus.http.host} or the TLS proxy that uses it. Anyone who can reach such an
         * address can call Floci's APIs, so startup fails unless this is set; see
         * {@link NetworkExposureGuard}.
         */
        @WithDefault("false")
        boolean allowUnsafeNetworkExposure();
    }

    interface StorageConfig extends CoreStorageConfig {
        /** JSON file of explicit legacy Region ownership mappings; absent means preserve default ownership. */
        Optional<String> regionMigrationFile();

        /** The path on the host machine where data is stored. Useful for Docker-in-Docker. */
        @Override
        @WithDefault("${floci.storage.persistent-path}")
        String hostPersistentPath();

        ServiceStorageOverrides services();

        EfsSharingConfig efs();
    }

    /**
     * Emulates an Amazon EFS access point's POSIX ownership for the shared local Docker volumes
     * that stand in for EFS file systems. A Docker named volume is created {@code root:root 0755},
     * so a container whose image runs as a non-root {@code USER} (as ECS tasks and
     * access-point-mounted workloads typically do) then cannot create files on it. Real EFS
     * applies the access point's {@code PosixUser} to all I/O and initialises the root directory
     * per {@code RootDirectory.CreationInfo}. These settings reproduce that: Floci initialises the
     * shared volume root's owner/permissions once and can run the mounting containers under a
     * fixed identity, so the emulated file system is writable by the intended uid/gid.
     *
     * <p>Every value is empty/false by default, so a shared volume behaves exactly as before —
     * a plain named volume with no ownership change — unless explicitly configured.
     */
    interface EfsSharingConfig {
        /** The init image's default: its tag and the digest of that tag's multi-architecture index. */
        String DEFAULT_INIT_IMAGE =
                "busybox:stable@sha256:73aaf090f3d85aa34ee199857f03fa3a95c8ede2ffd4cc2cdb5b94e566b11662";

        /** Owner uid applied to the volume root (EFS {@code RootDirectory.CreationInfo.OwnerUid}). */
        OptionalInt ownerUid();

        /** Owner gid applied to the volume root (EFS {@code RootDirectory.CreationInfo.OwnerGid}). */
        OptionalInt ownerGid();

        /**
         * Octal permissions applied to the volume root (EFS {@code RootDirectory.CreationInfo.Permissions}),
         * e.g. {@code "0777"}. A 4-digit value carries the special bits exactly as AWS does — e.g.
         * {@code "2775"} sets the setgid bit so subdirectories inherit the owner gid (the standard
         * POSIX pattern for a group-shared tree). When empty, no {@code chmod} for the permission
         * bits is performed; however the init helper container still runs if {@link #ownerUid()} or
         * {@link #ownerGid()} is set. Volume-root initialisation is skipped entirely only when all of
         * {@code owner-uid}, {@code owner-gid}, and {@code root-permissions} are left at their
         * defaults (plain named volume).
         */
        Optional<String> rootPermissions();

        /** Lightweight image used for the one-off {@code chown}/{@code chmod} of the volume root. */
        @WithDefault(DEFAULT_INIT_IMAGE)
        String initImage();

        /**
         * Run containers that mount a shared volume as this {@code "uid[:gid]"}, emulating the
         * access point's {@code PosixUser} that squashes all file-system I/O to a fixed identity.
         * Empty leaves the container's image {@code USER} in effect.
         */
        Optional<String> mountUser();

        /**
         * Supplementary group id added to containers that mount a shared volume, so a process
         * running under a different primary uid can still write a group-shared tree owned by
         * {@link #ownerGid()}. Empty adds no supplementary group.
         */
        OptionalInt mountGroupAdd();
    }

    interface ServiceStorageOverrides {
        RekognitionStorageConfig rekognition();
        SsmStorageConfig ssm();
        SqsStorageConfig sqs();
        S3StorageConfig s3();
        DynamoDbStorageConfig dynamodb();
        SnsStorageConfig sns();
        LambdaStorageConfig lambda();
        CloudWatchLogsStorageConfig cloudwatchlogs();
        CloudWatchMetricsStorageConfig cloudwatchmetrics();
        SecretsManagerStorageConfig secretsmanager();
        PaymentCryptographyStorageConfig paymentcryptography();
        AcmStorageConfig acm();
        @WithName("acm-pca")
        AcmPcaStorageConfig acmPca();
        OpenSearchStorageConfig opensearch();
        AppConfigStorageConfig appconfig();
        AppConfigDataStorageConfig appconfigdata();
        ElastiCacheStorageConfig elasticache();
        MemoryDbStorageConfig memorydb();
        RdsStorageConfig rds();
        RedshiftStorageConfig redshift();
        Ec2StorageConfig ec2();
        NeptuneStorageConfig neptune();
        BackupStorageConfig backup();
        FisStorageConfig fis();
        CloudFrontStorageConfig cloudfront();
        ResourceExplorer2StorageConfig resourceexplorer2();
        AppSyncStorageConfig appsync();
        BatchStorageConfig batch();
        LightsailStorageConfig lightsail();
        CodePipelineStorageConfig codepipeline();
        S3VectorsStorageConfig s3vectors();
        S3TablesStorageConfig s3tables();
        EcsStorageConfig ecs();
        CodeBuildStorageConfig codebuild();
        ConfigStorageConfig config();
        CodeDeployStorageConfig codedeploy();
        TranscribeStorageConfig transcribe();
        TaggingStorageConfig tagging();
        ResourceGroupsStorageConfig resourceGroups();
        ElasticBeanstalkStorageConfig elasticbeanstalk();
        CloudTrailStorageConfig cloudtrail();
        RumStorageConfig rum();
        GuardDutyStorageConfig guardduty();
        EmrServerlessStorageConfig emrserverless();
        EmrContainersStorageConfig emrcontainers();

        ControlTowerStorageConfig controltower();

        ApsStorageConfig aps();

        LakeFormationStorageConfig lakeformation();
        EfsStorageConfig efs();
        SageMakerStorageConfig sagemaker();
    }

    interface RekognitionStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ApsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface SsmStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface SqsStorageConfig {
        Optional<String> mode();
    }

    interface S3StorageConfig {
        Optional<String> mode();
    }

    interface DynamoDbStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();

        /**
         * How table items are laid out on disk: {@code single-file} keeps every table in one
         * {@code dynamodb-items.json}, rewritten on any change; {@code per-table} writes one file
         * per table under {@code dynamodb-items/}, so a change rewrites only its own table.
         */
        @WithDefault("single-file")
        String itemLayout();

        /**
         * With the {@code per-table} layout, how many files each table is split into. An item's
         * write rewrites only its own file. Changing it rewrites the files on the next start.
         */
        @WithDefault("1")
        int itemShards();
    }

    interface SnsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface LambdaStorageConfig {
        // Function runtime-management settings share the Lambda storage mode and flush interval.
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CloudWatchLogsStorageConfig {
        // Saved query definitions share the Logs storage mode and flush interval.
        Optional<String> mode();

        // Log events are the largest and most write-heavy store, so they flush less often than the rest.
        @WithDefault("15000")
        long flushIntervalMs();
    }

    interface CloudWatchMetricsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface SecretsManagerStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface PaymentCryptographyStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AcmPcaStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AcmStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface OpenSearchStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AppConfigStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AppConfigDataStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ElastiCacheStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface MemoryDbStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface RedshiftStorageConfig {
        Optional<String> mode();
    }

    interface RdsStorageConfig {
        Optional<String> mode();
    }

    interface Ec2StorageConfig {
        Optional<String> mode();
    }

    interface NeptuneStorageConfig {
        Optional<String> mode();
    }

    interface BackupStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface FisStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CloudFrontStorageConfig {
        Optional<String> mode();
    }

    interface ResourceExplorer2StorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AppSyncStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface BatchStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface LightsailStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CodePipelineStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface S3VectorsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface S3TablesStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface EcsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CodeBuildStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ConfigStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface TranscribeStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ResourceGroupsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface TaggingStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ElasticBeanstalkStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CloudTrailStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface RumStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface ControlTowerStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface GuardDutyStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface EmrServerlessStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface EmrContainersStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface LakeFormationStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface EfsStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface SageMakerStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface CodeDeployStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface AuthConfig {
        @WithDefault("false")
        boolean validateSignatures();

        /**
         * Characters that end a session token in a request: what follows the first of them is not compared with the
         * token STS issued. Without a value the whole token is compared.
         */
        Optional<String> sessionTokenDelimiters();

        @WithDefault("local-emulator-secret")
        String presignSecret();
    }

    interface ServicesConfig {

        SsmServiceConfig ssm();
        SqsServiceConfig sqs();
        S3ServiceConfig s3();
        DynamoDbServiceConfig dynamodb();
        SnsServiceConfig sns();
        LambdaServiceConfig lambda();
        ApiGatewayServiceConfig apigateway();
        IamServiceConfig iam();
        MskServiceConfig msk();
        AmazonMqServiceConfig amazonmq();
        KinesisAnalyticsServiceConfig kinesisAnalytics();
        ElastiCacheServiceConfig elasticache();
        MemoryDbServiceConfig memorydb();
        RdsServiceConfig rds();
        PiServiceConfig pi();
        RedshiftServiceConfig redshift();
        RdsDataServiceConfig rdsData();
        DsqlServiceConfig dsql();
        RedshiftDataServiceConfig redshiftData();
        RedshiftServerlessServiceConfig redshiftServerless();
        EventBridgeServiceConfig eventbridge();
        EventBridgeV2ServiceConfig eventbridgev2();
        CloudMapServiceConfig cloudmap();
        EmrServiceConfig emr();
        WafV2ServiceConfig wafv2();
        SchedulerServiceConfig scheduler();
        CloudWatchLogsServiceConfig cloudwatchlogs();
        CloudWatchMetricsServiceConfig cloudwatchmetrics();
        SecretsManagerServiceConfig secretsmanager();
        PaymentCryptographyServiceConfig paymentcryptography();
        ApiGatewayV2ServiceConfig apigatewayv2();
        KinesisServiceConfig kinesis();
        FirehoseServiceConfig firehose();
        KmsServiceConfig kms();
        CognitoServiceConfig cognito();
        StepFunctionsServiceConfig stepfunctions();
        SwfServiceConfig swf();
        CloudFormationServiceConfig cloudformation();
        AcmServiceConfig acm();
        @WithName("acm-pca")
        AcmPcaServiceConfig acmPca();
        AthenaServiceConfig athena();
        GlueServiceConfig glue();
        SesServiceConfig ses();
        OpenSearchServiceConfig opensearch();
        Ec2ServiceConfig ec2();
        EcsServiceConfig ecs();
        AppConfigServiceConfig appconfig();
        AppConfigDataServiceConfig appconfigdata();
        EcrServiceConfig ecr();
        ResourceGroupsTaggingServiceConfig tagging();
        ResourceGroupsServiceConfig resourceGroups();
        BedrockServiceConfig bedrock();
        BedrockRuntimeServiceConfig bedrockRuntime();
        EksServiceConfig eks();
        MwaaServiceConfig mwaa();
        PipesServiceConfig pipes();
        BedrockAgentCoreControlServiceConfig bedrockAgentCoreControl();
        BedrockAgentCoreServiceConfig bedrockAgentCore();
        ElbServiceConfig elb();
        ElbV2ServiceConfig elbv2();
        CodeBuildServiceConfig codebuild();
        CodeDeployServiceConfig codedeploy();
        CodePipelineServiceConfig codepipeline();
        AutoScalingServiceConfig autoscaling();
        ApplicationAutoScalingServiceConfig applicationautoscaling();
        ElasticBeanstalkServiceConfig elasticbeanstalk();
        BackupServiceConfig backup();
        FisServiceConfig fis();
        NeptuneServiceConfig neptune();
        DocDbServiceConfig docdb();
        Route53ServiceConfig route53();
        TransferServiceConfig transfer();
        TextractServiceConfig textract();
        ComprehendServiceConfig comprehend();
        RekognitionServiceConfig rekognition();
        PricingServiceConfig pricing();
        DuckConfig duck();
        TranscribeServiceConfig transcribe();
        TranslateServiceConfig translate();
        CostExplorerServiceConfig ce();
        CurServiceConfig cur();
        BcmDataExportsServiceConfig bcmDataExports();
        OamServiceConfig oam();
        BcmPricingCalculatorServiceConfig bcmPricingCalculator();
        TimestreamInfluxDbServiceConfig timestreamInfluxdb();
        ConfigServiceConfig configservice();
        CloudTrailServiceConfig cloudtrail();
        CloudControlServiceConfig cloudcontrol();
        ResourceExplorer2ServiceConfig resourceexplorer2();
        CloudFrontServiceConfig cloudfront();
        AppSyncServiceConfig appsync();
        BatchServiceConfig batch();
        SageMakerServiceConfig sagemaker();
        LightsailServiceConfig lightsail();
        UiServiceConfig ui();
        S3VectorsServiceConfig s3vectors();
        S3TablesServiceConfig s3tables();
        IotServiceConfig iot();
        IotDataServiceConfig iotdata();
        CloudHsmV2ServiceConfig cloudhsmv2();
        OrganizationsServiceConfig organizations();
        RumServiceConfig rum();
        GuardDutyServiceConfig guardduty();
        EmrServerlessServiceConfig emrserverless();
        EmrContainersServiceConfig emrcontainers();
        Route53ResolverServiceConfig route53resolver();
        NetworkFirewallServiceConfig networkfirewall();
        ServiceCatalogServiceConfig servicecatalog();
        SsoAdminServiceConfig ssoadmin();
        SsoOidcServiceConfig ssooidc();
        Macie2ServiceConfig macie2();
        KinesisVideoServiceConfig kinesisvideo();
        ObservabilityAdminServiceConfig observabilityadmin();
        AccountServiceConfig account();
        AccessAnalyzerServiceConfig accessanalyzer();
        IdentityStoreServiceConfig identitystore();
        BudgetsServiceConfig budgets();
        Inspector2ServiceConfig inspector2();
        InspectorScanServiceConfig inspectorScan();
        SecurityHubServiceConfig securityhub();
        DetectiveServiceConfig detective();
        ServiceQuotasServiceConfig servicequotas();
        VerifiedPermissionsServiceConfig verifiedpermissions();
        RamServiceConfig ram();
        ControlCatalogServiceConfig controlcatalog();
        ControlTowerServiceConfig controltower();
        ConnectServiceConfig connect();
        AppIntegrationsServiceConfig appintegrations();
        DlmServiceConfig dlm();
        SignerServiceConfig signer();
        XrayServiceConfig xray();
        RolesAnywhereServiceConfig rolesanywhere();
        AmplifyServiceConfig amplify();

        AmplifyBackendServiceConfig amplifybackend();

        AmplifyGen3ServiceConfig amplifygen3();

        AmplifyUiBuilderServiceConfig amplifyuibuilder();
        CognitoIdentityServiceConfig cognitoidentity();
        GlobalAcceleratorServiceConfig globalaccelerator();
        DataSyncServiceConfig datasync();

        ApsServiceConfig aps();

        LakeFormationServiceConfig lakeformation();
        EfsServiceConfig efs();
        Ec2InstanceConnectServiceConfig ec2instanceconnect();
        CodeGuruReviewerServiceConfig codegurureviewer();
        CodeArtifactServiceConfig codeartifact();
        QuickSightServiceConfig quicksight();
        MarketplaceServiceConfig marketplace();
        DmsServiceConfig dms();
    }

    interface DmsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CodeArtifactServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Docker network for the registry containers behind each format (Reposilite, Verdaccio, pypiserver,
         * BaGetter, Kellnr). Empty: CodeArtifact's own backend network, which Floci makes and only the registries and
         * Floci join; a network named here must not be one workloads are on.
         */
        Optional<String> dockerNetwork();

        /** When set, Floci uses this URL and skips Reposilite sidecar container management. */
        Optional<String> mavenUrl();

        /** {@code name:secret} access token for a pre-configured {@link #mavenUrl()}. */
        Optional<String> mavenToken();

        @WithDefault("dzikoysk/reposilite:3.6.3@sha256:90de4c8e6c0e7e6aef71a4d9e8f3fabb3ac354524e0d0245a8e3fa65bc5832fc")
        String mavenImage();

        /** Optional positive memory limit for the managed Reposilite container. Env: FLOCI_SERVICES_CODEARTIFACT_MAVEN_CONTAINER_MEMORY_MB. */
        Optional<Integer> mavenContainerMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units for the managed Reposilite container. Env: FLOCI_SERVICES_CODEARTIFACT_MAVEN_CONTAINER_CPU_UNITS. */
        Optional<Integer> mavenContainerCpuUnits();

        /**
         * Image used for the per-repository Verdaccio container backing the {@code npm} format.
         * No URL/token override like {@link #mavenUrl()}: unlike Reposilite's one shared instance,
         * npm gets one container per CodeArtifact repository, so there is no single external
         * instance to point at.
         */
        @WithDefault("verdaccio/verdaccio:6.10.4@sha256:43c4067288b050422265407ea2fe747e511fcd0c407a85ec90ab9a326d9400cd")
        String npmImage();

        /** Optional positive memory limit per new Verdaccio container. Env: FLOCI_SERVICES_CODEARTIFACT_NPM_CONTAINER_MEMORY_MB. */
        Optional<Integer> npmContainerMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units per new Verdaccio container. Env: FLOCI_SERVICES_CODEARTIFACT_NPM_CONTAINER_CPU_UNITS. */
        Optional<Integer> npmContainerCpuUnits();

        /**
         * Image used for the per-repository pypiserver container backing the {@code pypi} format.
         * Same reasoning as {@link #npmImage()}: pypiserver has no native concept of multiple
         * named indexes inside one instance either, so this gets one container per CodeArtifact
         * repository too, and there is no single external instance a URL override could name.
         */
        @WithDefault("pypiserver/pypiserver:v2.4.2@sha256:6c4874820281d5045c739f049dc1077d292177d8fd5c18d306b8239439c44925")
        String pypiImage();

        /** Optional positive memory limit per new pypiserver container. Env: FLOCI_SERVICES_CODEARTIFACT_PYPI_CONTAINER_MEMORY_MB. */
        Optional<Integer> pypiContainerMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units per new pypiserver container. Env: FLOCI_SERVICES_CODEARTIFACT_PYPI_CONTAINER_CPU_UNITS. */
        Optional<Integer> pypiContainerCpuUnits();

        /**
         * Image used for the per-repository BaGetter container backing the {@code nuget} format.
         * Same reasoning as {@link #npmImage()}: BaGetter has no native concept of multiple named
         * feeds inside one instance either, so this gets one container per CodeArtifact
         * repository too, and there is no single external instance a URL override could name.
         */
        @WithDefault("bagetter/bagetter:1.6.5@sha256:ed12b9450c7fe97df7d18b0ade1e7737abbfc865807e0ff7d5f3535860266241")
        String nugetImage();

        /** Optional positive memory limit per new BaGetter container. Env: FLOCI_SERVICES_CODEARTIFACT_NUGET_CONTAINER_MEMORY_MB. */
        Optional<Integer> nugetContainerMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units per new BaGetter container. Env: FLOCI_SERVICES_CODEARTIFACT_NUGET_CONTAINER_CPU_UNITS. */
        Optional<Integer> nugetContainerCpuUnits();

        /**
         * Image used for the per-repository Kellnr container backing the {@code cargo} format.
         * Same reasoning as {@link #npmImage()}: Kellnr has no native concept of multiple named
         * registries inside one instance either, so this gets one container per CodeArtifact
         * repository too, and there is no single external instance a URL override could name.
         */
        @WithDefault("ghcr.io/kellnr/kellnr:5.14.1@sha256:1d8989771c3ce3f7d753f01f7859271c18fe18829e178666525c7e7f472f6f6f")
        String cargoImage();
    }

    interface ConnectServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AppIntegrationsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface DlmServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SignerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Records signing jobs as succeeded without producing an artifact, for callers that only
         * read job metadata. Off by default: a job that reports success must have something to
         * download, and Floci does not sign code.
         */
        @WithDefault("false")
        boolean mockSigningJobs();
    }

    interface XrayServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AmplifyBackendServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AmplifyGen3ServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** The image builds and servers run in. AWS has both on Node.js 24, and publishes no copy of its own image. */
        @WithDefault("node:24@sha256:94e2ee3f505eff24c7ce2b866a6df9285f9652c42c9beefd1070ec3effc13e1f")
        String buildImage();

        /** The PostgreSQL image of the databases of an app's backend. AWS has version 17. */
        @WithDefault("postgres:17-alpine@sha256:84962f84a57fd2e6333de040999ad81cb6497e10bbf428579955fec06c5db325")
        String databaseImage();

        /** The PostgREST image that answers the Data API of an app's backend. */
        @WithDefault("postgrest/postgrest:v14.18@sha256:c7cd7e265a85b05248abf53f4473fcec7e327c282d0bd0cf60f1551996d09fcf")
        String dataApiImage();

        /** The image that runs the sign-in of the backends; it needs Node.js and npm. */
        @WithDefault("node:24-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f")
        String authImage();

        /** When set, Floci uses this URL for the sign-in of the backends and starts no container for it. */
        Optional<String> authUrl();
    }

    interface AmplifyUiBuilderServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> dockerNetwork();

        /** The image the jobs of StartCodegenJob run in, which needs Node.js and npm. */
        @WithDefault("node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400")
        String codegenImage();
    }

    interface AmplifyServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> dockerNetwork();

        /**
         * The image the builds of StartJob run in. AWS publishes no copy of its own, so this is one with what the
         * Amplify Hosting User Guide requires of a custom build image: Git, cURL, OpenSSH, Bash, Node.js and npm.
         */
        @WithDefault("node:22@sha256:9e8b1147e80ab337b0f2f41bfac690fea276ca07260da6131096cee403152d63")
        String defaultBuildImage();
    }

    interface RolesAnywhereServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CognitoIdentityServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface GlobalAcceleratorServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface DataSyncServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SsoAdminServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * AWS-managed application provider ids ({@code applicationProvider/<id>}) that CreateApplication
         * admits besides {@code custom}, for a deployment that emulates a service creating its own
         * IAM Identity Center application. Empty by default.
         */
        Optional<List<String>> additionalApplicationProviders();
    }

    interface SsoOidcServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> localPrincipalId();
    }

    interface Macie2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface KinesisVideoServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ObservabilityAdminServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AccountServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AccessAnalyzerServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface IdentityStoreServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("floci-scim-token")
        String scimBearerToken();
    }

    interface BudgetsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface Inspector2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface InspectorScanServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SecurityHubServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface DetectiveServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ApsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Publish AMP's AWS/Prometheus CloudWatch metrics once a minute, as AMP does: every anomaly detector's, and
         * those Cortex counts for each workspace.
         * Env: FLOCI_SERVICES_APS_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * When set, the Prometheus-compatible APIs are served by the Cortex at this URL, run with
         * {@code -auth.enabled=true}, and Floci manages no Cortex container.
         * Env: FLOCI_SERVICES_APS_CORTEX_URL
         */
        Optional<String> cortexUrl();

        /**
         * The Cortex image the managed container runs, started on a workspace's first data-plane
         * request. An exact version on purpose: a cached {@code :latest} is never re-pulled.
         * Env: FLOCI_SERVICES_APS_CORTEX_IMAGE
         */
        @WithDefault("quay.io/cortexproject/cortex:v1.22.0@sha256:29627bff114372a26b5c867887d4568a0d04adb976a9babe601e3d4c4b62c961")
        String cortexImage();

        /**
         * The Prometheus image each scraper's collector runs, in agent mode, started when the scraper is created. An
         * exact version on purpose: a cached {@code :latest} is never re-pulled.
         * Env: FLOCI_SERVICES_APS_SCRAPER_IMAGE
         */
        @WithDefault("prom/prometheus:v3.17.0@sha256:a6f2ddb4d32d78318cb4b13444db5bc15121785be19b74599ae1067a9a20761c")
        String scraperImage();

        /**
         * The OpenTelemetry collector image the collector of a scraper writing to a CloudWatch dataset runs, AWS's ADOT
         * build, started when such a scraper is created. An exact version on purpose: a cached {@code :latest} is never
         * re-pulled.
         * Env: FLOCI_SERVICES_APS_CLOUDWATCH_COLLECTOR_IMAGE
         */
        @WithDefault("amazon/aws-otel-collector:v0.51.0@sha256:955e240b27d7fd3c7995fd937db4b963975948eb553f656d8c37a564e5b5e07d")
        String cloudwatchCollectorImage();

        /**
         * The kafka_exporter image a scraper's managed Kafka exporter runs, started with the collector of a scraper that
         * has one. An exact version on purpose: a cached {@code :latest} is never re-pulled.
         * Env: FLOCI_SERVICES_APS_KAFKA_EXPORTER_IMAGE
         */
        @WithDefault("danielqsj/kafka-exporter:v1.12.0@sha256:c3e9a1ee6bdaea3f912e59d6faf2acde71264fa6182823bdd4626dd67fbc3451")
        String kafkaExporterImage();

        /**
         * The elasticsearch_exporter image a scraper's managed OpenSearch exporter runs, started with the collector
         * of a scraper that has one. An exact version on purpose: a cached {@code :latest} is never re-pulled.
         * Env: FLOCI_SERVICES_APS_OPENSEARCH_EXPORTER_IMAGE
         */
        @WithDefault("prometheuscommunity/elasticsearch-exporter:v1.11.0@sha256:a056739b095df4baaa076f0b31321394233da9a240eeada2623d1b028b7ee7a6")
        String opensearchExporterImage();

        /**
         * When set, anomaly detectors are scored by the Random Cut Forest sidecar at this URL, and Floci manages no
         * sidecar container.
         * Env: FLOCI_SERVICES_APS_RCF_URL
         */
        Optional<String> rcfUrl();

        /**
         * The Random Cut Forest sidecar image (floci-io/floci-sidecars) that scores anomaly detectors, started on
         * the first detector or preview. An exact version on purpose: a cached {@code :latest} is never re-pulled.
         * Env: FLOCI_SERVICES_APS_RCF_IMAGE
         */
        @WithDefault("floci/floci-sidecar-rcf:0.2.0@sha256:7b99b155240096713f942e08d5a5cc49b795dec0625a7f863bbe16caf228e4d2")
        String rcfImage();

        /**
         * Shape of the {@code prometheusEndpoint} that DescribeWorkspace reports.
         * <ul>
         *   <li>{@code floci}: an aps-workspaces host Floci serves, named like load balancer DNS
         *       names: {@code http://aps-workspaces.<region>.localhost.floci.io:4566/workspaces/<id>/}
         *       by default ({@code floci.hostname} replaces {@code localhost.floci.io}, and scheme and
         *       port follow the effective base URL). A client that sends a signed request to the
         *       endpoint it was given reaches Floci.</li>
         *   <li>{@code aws}: the AWS form,
         *       {@code https://aps-workspaces.<region>.<dnsSuffix>/workspaces/<id>/}, with the DNS
         *       suffix of the region's partition.</li>
         * </ul>
         * The value is fixed when the workspace is created.
         * Env: FLOCI_SERVICES_APS_ENDPOINT_STRATEGY
         */
        @WithDefault("floci")
        EndpointStrategy endpointStrategy();

        enum EndpointStrategy {
            FLOCI,
            AWS
        }
    }

    interface CodeGuruReviewerServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface QuickSightServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Public origin used by browser embedding clients. */
        Optional<String> embedBaseUrl();
    }

    interface MarketplaceServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface IotServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Reject a topic rule whose SQL falls outside the subset Floci evaluates, as AWS does.
         * Off by default, so such a rule is stored and keeps firing on every matching topic
         * with the whole payload.
         */
        @WithDefault("false")
        boolean ruleSqlStrict();

        /**
         * Returned as is by DescribeEndpoint for every endpoint type when set. AWS returns a bare
         * hostname and clients add their own port: 8883 for MQTT, 443 for HTTPS and MQTT over
         * WebSocket, 8443 for HTTPS with a client certificate. Set it when those ports reach Floci
         * (8883 to the MQTT TLS listener, 443 and 8443 to the HTTPS listener). Unset, DescribeEndpoint
         * returns the host and port of the base URL. Env: FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS
         */
        Optional<String> endpointAddress();

        MqttConfig mqtt();
    }

    interface MqttConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean autoStart();

        /**
         * The one address the broker's MQTT and MQTT over TLS listeners bind. Unset, they follow Floci's API: every
         * address when {@code quarkus.http.host} is a wildcard, as in the Docker images, and otherwise loopback,
         * the API's host and the {@code docker0} bridge address the containers Floci starts reach. An address
         * outside loopback needs {@code floci.security.allow-unsafe-network-exposure}.
         * Env var: FLOCI_SERVICES_IOT_MQTT_HOST
         */
        Optional<String> host();

        @WithDefault("1883")
        int port();

        /**
         * MQTT over TLS listener, the port AWS IoT serves for X.509 device connections. Opened only
         * while {@code floci.tls.enabled} is true; {@code 0} disables it. Env: FLOCI_SERVICES_IOT_MQTT_TLS_PORT
         */
        @WithDefault("8883")
        int tlsPort();
    }

    interface IotDataServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface RumServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ControlCatalogServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ControlTowerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean seedLandingZone();
    }

    interface GuardDutyServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface EmrContainersServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * How long a job run stays RUNNING before it completes in the {@code immediate} runner mode; 0, the default,
         * completes a job run as soon as it is submitted.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_JOB_RUN_DURATION_SECONDS
         */
        @WithDefault("0")
        int jobRunDurationSeconds();

        /**
         * {@code immediate} follows the job run states without running anything; {@code docker} runs each job run's
         * Spark job, its {@code spark-submit} or {@code spark-sql}, in a container of its release's EMR on EKS image.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_RUNNER_MODE
         */
        @WithDefault("immediate")
        String runnerMode();

        /**
         * The Docker network a {@code docker} job run's container joins; the global default when omitted.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_DOCKER_NETWORK
         */
        Optional<String> dockerNetwork();

        /**
         * The image a {@code docker} job run uses when it names no custom image, with {@code %s} standing for its
         * release's container image tag, {@code emr-7.2.0:20240610} for {@code emr-7.2.0-20240610}, for example
         * "registry.internal/emr-on-eks/spark/%s". If omitted, Floci uses the release's base image on Amazon ECR
         * Public.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_IMAGE_TEMPLATE
         */
        Optional<String> imageTemplate();

        /**
         * The image a managed endpoint's Jupyter Enterprise Gateway and its kernels run in, in the {@code docker}
         * runner mode, with {@code %s} standing for its release's container image tag, for example
         * "registry.internal/emr-on-eks/notebook-spark/%s". If omitted, Floci uses the release's
         * {@code notebook-spark} image on Amazon ECR Public.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_GATEWAY_IMAGE_TEMPLATE
         */
        Optional<String> gatewayImageTemplate();

        /**
         * When true, Floci removes, in the {@code docker} runner mode, every EMR on EKS driver a previous run of
         * <em>this same</em> Floci left on the daemon before its first job run starts. Turn it off when two Floci
         * instances share a daemon with the same port and no resource namespace.
         *
         * Env var: FLOCI_SERVICES_EMRCONTAINERS_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();
    }

    interface EmrServerlessServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** How long a BATCH job run stays RUNNING before it succeeds; 0 = a run succeeds as soon as it starts. */
        @WithDefault("0")
        int jobRunDurationSeconds();

        /**
         * {@code immediate} follows the job run states without running anything; {@code docker} runs
         * each Spark job run's {@code spark-submit}, and each Hive job run's {@code hive}, in a container of the
         * application's custom image, or else of the release's EMR Serverless image; {@code refuse} admits each
         * job run and ends it FAILED at once, saying that job execution is not available, for deployments that
         * must not report a run that did not execute.
         */
        @WithDefault("immediate")
        String runnerMode();

        Optional<String> dockerNetwork();

        /**
         * The image a {@code docker} job run uses when its application names no custom image, with
         * {@code %s} standing for the application's release label, for example
         * "registry.internal/emr-serverless/spark/%s:20250425". If omitted, Floci uses the release's public
         * image on Amazon ECR Public.
         */
        Optional<String> imageTemplate();

        /**
         * The image a {@code docker} Hive job run uses when its application names no custom image, as
         * {@link #imageTemplate()} is for a Spark run, for example
         * "registry.internal/emr-serverless/hive/%s:20250425". If omitted, Floci uses the release's public
         * Hive image on Amazon ECR Public.
         */
        Optional<String> hiveImageTemplate();

        /**
         * How many executors a {@code docker} Spark job run may have at once, each in a container of its own, as each
         * has a worker of its own on EMR Serverless; 0, the default, runs a job's executors in its driver's container, in
         * Spark's local mode. The application's maximum capacity limits them too.
         *
         * Env var: FLOCI_SERVICES_EMRSERVERLESS_EXECUTOR_CONTAINERS
         */
        @WithDefault("0")
        int executorContainers();

        /**
         * When true, a {@code docker} job run's driver and executors run for its application's architecture,
         * {@code X86_64} on linux/amd64 and {@code ARM64} on linux/arm64; when false, the default, or for an
         * application that names none, on the Docker host's own platform. Off by default, as Lambda's
         * {@code honour-architectures}: tools such as Terraform name {@code X86_64} unless told otherwise, and a
         * foreign platform needs the Docker host to emulate it (Docker Desktop, or {@code binfmt_misc} with QEMU).
         *
         * Env var: FLOCI_SERVICES_EMRSERVERLESS_HONOUR_ARCHITECTURES
         */
        @WithDefault("false")
        boolean honourArchitectures();

        /**
         * When true, Floci removes, in the {@code docker} runner mode, every EMR Serverless driver a
         * previous run of <em>this same</em> Floci left on the daemon (matched by the
         * {@code io.floci.owner} label) before its first job run starts. Turn it off when two Floci
         * instances share a daemon with the same port and no resource namespace, so one does not
         * remove the other's drivers.
         *
         * Env var: FLOCI_SERVICES_EMRSERVERLESS_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();
    }

    interface Route53ResolverServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface NetworkFirewallServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ServiceCatalogServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ServiceQuotasServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("5")
        int standardOnDemandVcpus();

        @WithDefault("60")
        int rulesPerSecurityGroup();
    }

    interface VerifiedPermissionsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When set, Floci uses this URL and skips Cedar sidecar container management. */
        Optional<String> cedarUrl();

        @WithDefault("floci/floci-sidecar-cedar:1.1.0@sha256:3e7bfb96e5df1215fbbfb3d98be7374d598008e323b63656efc268f904325070")
        String cedarImage();
    }

    interface RamServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface LakeFormationServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface Ec2InstanceConnectServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface EfsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface LightsailServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudControlServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Worker threads that run CreateResource and UpdateResource provisioning.
         * Env: FLOCI_SERVICES_CLOUDCONTROL_CREATE_WORKER_THREADS
         */
        @WithDefault("4")
        int createWorkerThreads();

        /**
         * Creates and updates that may wait for a worker; past that a new one is refused with
         * ThrottlingException. Env: FLOCI_SERVICES_CLOUDCONTROL_CREATE_QUEUE_CAPACITY
         */
        @WithDefault("64")
        int createQueueCapacity();
    }
    interface S3VectorsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Delivers server access logs for the vector buckets whose {@code PutVectorBucketLogging} configuration enables
         * them, as objects in the target bucket. When off, the configuration is stored and returned but nothing is
         * delivered.
         * Env: FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_ENABLED
         */
        @WithDefault("true")
        boolean serverAccessLogsEnabled();

        /**
         * How often pending server access log records are delivered. S3 Vectors delivers most of them within a few
         * hours, on a best-effort basis; the default here is that of S3's own server access logs.
         * Env: FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS
         */
        @WithDefault("60")
        int serverAccessLogsFlushIntervalSeconds();
    }

    interface S3TablesServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface TransferServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BackupServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("3")
        int jobCompletionDelaySeconds();
    }

    interface FisServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Whether the {@code aws:fis:inject-api-*} actions take any service namespace instead of only the
         * {@code ec2} and {@code kinesis} ones AWS supports, so they can inject errors into the other services Floci
         * emulates ({@code FLOCI_SERVICES_FIS_INJECT_API_ANY_SERVICE}).
         */
        @WithDefault("false")
        boolean injectApiAnyService();
    }

    interface Route53ServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> defaultNameserver1();

        Optional<String> defaultNameserver2();

        Optional<String> defaultNameserver3();

        Optional<String> defaultNameserver4();

        /**
         * Optional control-plane processing window for VPC association mutations. A positive
         * value makes documented Route 53 retryable overlap errors reproducible; zero preserves
         * the default immediate-completion behavior.
         */
        @WithDefault("0")
        long vpcAssociationControlPlaneDelayMs();

        /**
         * Whether an alias of a public zone may lead to a record of another public hosted zone, also one of another
         * account. The Route 53 API Reference allows only the alias's own zone, so this is off by default.
         */
        @WithDefault("false")
        boolean aliasesAcrossZones();
    }

    interface ConfigServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudTrailServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** How often the writer flushes pending records into the destination
         *  bucket. Real AWS delivers data events with ~5-minute lag; the
         *  default here is 60s so dev/CI feedback loops stay fast. */
        @WithDefault("60")
        int flushIntervalSeconds();
    }

    interface ResourceExplorer2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AutoScalingServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Maximum number of direct reservation IDs accepted in an ASG capacity target. */
        @WithDefault("1")
        int maxCapacityReservationIds();

        Optional<List<String>> multipleCapacityReservationScopes();

        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Whether a DeleteAutoScalingGroup with ForceDelete answers only once none of the group's instances uses a
         * network interface any more. AWS answers at once and keeps the interfaces in use for some seconds, so that a
         * client that looks for them right away waits for its next look.
         */
        @WithDefault("false")
        boolean forceDeleteAwaitsInstances();

        /**
         * Whether an UpdateAutoScalingGroup answers only once the group has its desired number of instances in service.
         * AWS answers at once, so that a client that looks at the group right away waits for its next look.
         */
        @WithDefault("false")
        boolean updateAwaitsInstances();

        /**
         * Names SuspendProcesses and ResumeProcesses take beside the nine scaling processes, for a client that sends
         * names of its own. Such a process is only recorded and described.
         */
        Optional<List<String>> additionalScalingProcesses();
    }

    interface ApplicationAutoScalingServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("1")
        long scheduledActionIntervalSeconds();
    }

    interface ElasticBeanstalkServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CodeBuildServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> dockerNetwork();

        /**
         * Allow builds whose project or StartBuild override sets {@code privilegedMode} to run their
         * container with host-level privilege. Off by default: such a container can take over the
         * Docker host, so a build asking for it is refused until an operator opts in.
         */
        @WithDefault("false")
        boolean allowPrivilegedContainers();
    }

    interface BatchServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("immediate")
        String runnerMode();

        Optional<String> dockerNetwork();

        /**
         * Allowlist of parent directories of the Docker host for the host volumes
         * (volumes[].host.sourcePath) and devices (linuxParameters.devices[].hostPath) of jobs in docker
         * mode. A host path must resolve under one of these roots. Empty (the default) fails every job
         * that names a host path unless {@link #allowUnsafeHostVolumes()} is set.
         */
        Optional<List<String>> hostVolumeRoots();

        /**
         * When true, jobs may name any absolute host path. Traversal segments, the bare root "/", and the
         * Docker socket (or any ancestor directory that contains it) are still always rejected.
         */
        @WithDefault("false")
        boolean allowUnsafeHostVolumes();

        /** Allow the containers of jobs whose definition says privileged to run with Docker privilege on the host. */
        @WithDefault("false")
        boolean allowPrivilegedContainers();
    }

    interface SageMakerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        Optional<String> dockerNetwork();

        /** Whether, and how, this host lends its accelerators to training containers. */
        GpuConfig gpu();
    }

    /**
     * Whether, and how, this host lends its accelerators to the containers of one service.
     * SageMaker training jobs and EC2 instances each carry their own copy, so turning GPUs on
     * for one never hands them to the other.
     *
     * <p>How many GPUs an instance type has is an AWS fact and lives in the service's shipped
     * catalog; this covers only the local decision of which devices Floci may use.
     */
    interface GpuConfig {
        /**
         * Off by default, so an existing deployment keeps launching CPU-only
         * containers exactly as before.
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * How the device request is expressed on the wire, because daemons disagree.
         *
         * <p>Defaults to {@code cdi}: Podman resolves only that form, and accepts the
         * {@code count} form while attaching no device
         * (containers/podman#22645). Preferring CDI means a misconfiguration fails
         * the container start instead of silently running on CPU. Use {@code count}
         * or {@code device-ids} against Docker.
         */
        @WithDefault("cdi")
        GpuRequestMode mode();

        /**
         * The devices Floci may hand out: CDI names such as
         * {@code nvidia.com/gpu=GPU-<uuid>} for {@code cdi} mode, or daemon device ids
         * for {@code device-ids} mode.
         *
         * <p>Unset allows no device, so a GPU request in those modes is refused rather than
         * started. Defaulting to "every device the daemon exposes" would be the wrong
         * behaviour on a machine sharing GPUs with other workloads.
         *
         * <p>Ignored in {@code count} mode, where the daemon does the choosing.
         *
         * <p>Optional rather than a defaulted list because SmallRye rejects an empty
         * string as a collection default: unset simply means no device is allowed.
         */
        Optional<List<String>> devices();
    }

    enum GpuRequestMode {
        CDI,
        DEVICE_IDS,
        COUNT
    }

    interface CodeDeployServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CodePipelineServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** How often, in milliseconds, S3 sources are polled for a new object revision. */
        @WithDefault("500")
        long sourcePollIntervalMs();

        /** How often, in milliseconds, execution workers check for progress. */
        @WithDefault("100")
        long workerPollIntervalMs();
    }

    interface SsmServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean directCommandExecutionEnabled();

        @WithDefault("5")
        int maxParameterHistory();

        @WithDefault("1000")
        long resourceDataSyncIntervalMs();
    }

    interface SqsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("30")
        int defaultVisibilityTimeout();

        @WithDefault("1048576")
        int maxMessageSize();

        @WithDefault("false")
        boolean clearFifoDeduplicationCacheOnPurge();

        @WithDefault("local-emulator-secret")
        String receiptHandleSecret();

        /**
         * Publish the AWS/SQS CloudWatch metrics of every active queue once a minute, as SQS does.
         * Env: FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Shape of the QueueUrl returned by CreateQueue, GetQueueUrl, ListQueues and
         * ListDeadLetterSourceQueues.
         * <ul>
         *   <li>{@code floci}: floci's own endpoint form, {@code <base-url>/<account>/<name>}.</li>
         *   <li>{@code aws}: the AWS form, {@code https://sqs.<region>.<dnsSuffix>/<account>/<name>},
         *       with the DNS suffix of the region's partition.</li>
         * </ul>
         * Either form is accepted on input under either setting, since queue lookups key off the
         * URL path and ignore the host.
         */
        @WithDefault("floci")
        EndpointStrategy endpointStrategy();

        enum EndpointStrategy {
            FLOCI,
            AWS
        }
    }

    interface S3ServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean enforceAuth();

        @WithDefault("3600")
        int defaultPresignExpirySeconds();

        /**
         * When true, S3 bucket/object existence resolution spans every account's partition,
         * modelling AWS's globally-unique bucket namespace (a bucket owned by one account is
         * reachable cross-account). Listing (ListBuckets/ListObjects) stays owner-scoped.
         * Default false preserves per-account bucket isolation.
         *
         * <p><strong>Why this widening is deliberate, and what it costs.</strong> Floci's default
         * is to partition every resource by the caller's account, which is the right model for
         * services whose names are account-scoped in AWS. S3 bucket names are not: they are unique
         * across all accounts and partitions, a bucket lives in exactly one owning account, and
         * whether another account may touch it is decided by policy, not by the name being
         * unreachable. Emulating that with a hard per-account partition makes two accounts able to
         * hold different buckets under one name — a state AWS cannot reach — and makes a legitimate
         * cross-account call (LZA's central logging bucket, a custom-resource Lambda calling back
         * under the management account) fail with {@code NoSuchBucket} instead of being authorized
         * or denied on its merits. This flag opts into the AWS-faithful namespace instead.
         *
         * <p>The trade-off is that account partitioning stops being a second, implicit line of
         * defence for S3: with the flag on, a caller that names another account's bucket resolves
         * it, and only IAM/bucket-policy evaluation stands between the caller and the object —
         * exactly as in AWS, but stricter than Floci's default elsewhere. Mutations are written
         * back to the bucket's <em>owning</em> account rather than forked into the caller's, and
         * listing stays owner-scoped, so the flag never reassigns ownership or leaks a bucket
         * inventory. It is off by default: turn it on when emulating a multi-account estate whose
         * real behaviour depends on the global namespace, and leave it off when the per-account
         * partition is the isolation you are relying on. Account-scoped S3 state — notably the
         * account-level Block Public Access configuration — is never widened by this flag.
         */
        @WithDefault("false")
        boolean globalBucketNamespace();

        /**
         * Answer a SigV4 request signed for a Region other than its bucket's with S3's
         * {@code 301 PermanentRedirect} and the bucket's Region in {@code x-amz-bucket-region}.
         * When off, every bucket is served from every Region.
         * Env: FLOCI_SERVICES_S3_REGION_REDIRECT
         */
        @WithDefault("true")
        boolean regionRedirect();

        /** Seconds before RestoreObject reports a completed temporary copy. */
        @WithDefault("0")
        long restoreCompletionDelaySeconds();

        /**
         * Run the background sweep that applies bucket lifecycle expiration rules: Expiration,
         * NoncurrentVersionExpiration and AbortIncompleteMultipartUpload. When off, rules are
         * stored and reported in {@code x-amz-expiration} but nothing expires.
         * Env: FLOCI_SERVICES_S3_LIFECYCLE_SWEEP_ENABLED
         */
        @WithDefault("true")
        boolean lifecycleSweepEnabled();

        /**
         * How often the lifecycle sweep runs. S3 itself applies lifecycle about once a day, to
         * expiry times rounded to midnight UTC, so the interval only bounds how late Floci is.
         * Env: FLOCI_SERVICES_S3_LIFECYCLE_SWEEP_INTERVAL_SECONDS
         */
        @WithDefault("60")
        long lifecycleSweepIntervalSeconds();

        /**
         * Delivers server access logs for the buckets whose {@code PutBucketLogging} configuration enables them, as
         * objects in the target bucket. When off, the configuration is stored and returned but nothing is delivered.
         * Env: FLOCI_SERVICES_S3_SERVER_ACCESS_LOGS_ENABLED
         */
        @WithDefault("true")
        boolean serverAccessLogsEnabled();

        /**
         * Publishes the AWS/S3 request metrics of the buckets that have a metrics configuration, to CloudWatch once a
         * minute. When off, the configuration is stored and returned but no request is counted.
         * Env: FLOCI_SERVICES_S3_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * How often pending server access log records are delivered. S3 delivers them within a few hours, on a
         * best-effort basis; the default here keeps dev and CI feedback fast, as CloudTrail's flush interval does.
         * Env: FLOCI_SERVICES_S3_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS
         */
        @WithDefault("60")
        int serverAccessLogsFlushIntervalSeconds();
    }

    interface DynamoDbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Seconds a vector index added by UpdateTable spends in the resource allocation phase,
         * where the table reads UPDATING, the index reads CREATING with Backfilling false, and a
         * delete of that index is refused.
         * Env: FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_ALLOCATION_SECONDS
         */
        @WithDefault("4")
        int vectorIndexAllocationSeconds();

        /**
         * Seconds the same index then spends backfilling, where the table reads ACTIVE and the
         * index reads CREATING with Backfilling true. A vector index created by CreateTable skips
         * both phases and is ACTIVE at once, which is what AWS reports there.
         * Env: FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_BACKFILL_SECONDS
         */
        @WithDefault("10")
        int vectorIndexBackfillSeconds();

        /**
         * Milliseconds CreateTable or a restore keeps a table CREATING. 0 makes it ACTIVE at once.
         * Env: FLOCI_SERVICES_DYNAMODB_TABLE_CREATING_MS
         */
        @WithDefault("0")
        long tableCreatingMs();

        /**
         * Milliseconds DeleteTable keeps a table DELETING. 0 removes it at once.
         * Env: FLOCI_SERVICES_DYNAMODB_TABLE_DELETING_MS
         */
        @WithDefault("0")
        long tableDeletingMs();

        /**
         * Milliseconds an UpdateTable that changes throughput, billing mode, stream or table class
         * keeps the table UPDATING. 0 keeps it ACTIVE.
         * Env: FLOCI_SERVICES_DYNAMODB_TABLE_UPDATING_MS
         */
        @WithDefault("0")
        long tableUpdatingMs();

        /**
         * Milliseconds a global secondary index added by UpdateTable stays in resource allocation. 0 skips it.
         * Env: FLOCI_SERVICES_DYNAMODB_GSI_ALLOCATION_MS
         */
        @WithDefault("0")
        long gsiAllocationMs();

        /**
         * Milliseconds a global secondary index added by UpdateTable stays backfilling. 0 skips it.
         * Env: FLOCI_SERVICES_DYNAMODB_GSI_BACKFILL_MS
         */
        @WithDefault("0")
        long gsiBackfillMs();

        /**
         * Milliseconds after an UpdateTimeToLive change before the table takes another. AWS waits one hour.
         * 0 takes changes at once.
         * Env: FLOCI_SERVICES_DYNAMODB_TTL_CHANGE_INTERVAL_MS
         */
        @WithDefault("0")
        long ttlChangeIntervalMs();

        /**
         * Seconds LatestRestorableDateTime of point-in-time recovery trails the current time. AWS
         * keeps it about five minutes behind.
         * Env: FLOCI_SERVICES_DYNAMODB_LATEST_RESTORABLE_LAG_SECONDS
         */
        @WithDefault("300")
        int latestRestorableLagSeconds();

        /**
         * MiB of point-in-time recovery history each table keeps, 0 for no limit. Past that, the oldest changes are
         * dropped, and EarliestRestorableDateTime moves along. AWS keeps every change for the whole recovery period.
         * Env: FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB
         */
        @WithDefault("64")
        int pointInTimeHistoryMb();

        /**
         * The number of changes that limited the history before {@link #pointInTimeHistoryMb}. 0 or less still keeps
         * all of the recovery period. Any other value only logs a warning.
         * Env: FLOCI_SERVICES_DYNAMODB_MAX_POINT_IN_TIME_CHANGES
         */
        OptionalInt maxPointInTimeChanges();

        /**
         * Seconds for which a caller who was allowed to use the KMS key of a table is not checked for it again. AWS
         * asks KMS once every five minutes for each caller, which 300 gives. 0 checks each request, so a permission
         * that is taken away stops the next one.
         * Env: FLOCI_SERVICES_DYNAMODB_TABLE_KEY_REFRESH_SECONDS
         */
        @WithDefault("0")
        int tableKeyRefreshSeconds();

        /**
         * Open shards in each DynamoDB stream of the native engine. An item's changes always go to the shard its
         * partition key picks, so they stay in order. AWS gives each table partition a shard of its own.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_COUNT
         */
        @WithDefault("1")
        int streamShardCount();

        /**
         * Seconds a stream shard of the native engine stays open before it closes and a child shard, which names it
         * as its parent, takes its keys. 0 keeps shards open until the stream is disabled.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_ROLLOVER_SECONDS
         */
        @WithDefault("0")
        long streamShardRolloverSeconds();

        /**
         * Expire a stream shard iterator 15 minutes after it is returned, as AWS does.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_ITERATOR_EXPIRY_ENABLED
         */
        @WithDefault("false")
        boolean streamIteratorExpiryEnabled();

        /**
         * Keep stream records, and shards after they close, for 24 hours as AWS does, and refuse a shard iterator
         * for a sequence number the shard no longer holds or never held.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED
         */
        @WithDefault("false")
        boolean streamRetentionEnabled();

        /**
         * The most records a DynamoDB stream of the native engine keeps across its shards; the oldest goes first.
         * AWS limits a stream by age rather than by count, so raise this when a consumer can fall far behind.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS
         */
        @WithDefault("1000")
        int streamMaxRecords();

        /**
         * Labels for the first stream of single tables, for templates in which a stream is named by its literal ARN,
         * which ends with the label: {@code ACCOUNT/REGION/TABLE=LABEL} entries. Any other stream is labelled with
         * the time it is enabled, as on AWS. The native backend only.
         * Env: FLOCI_SERVICES_DYNAMODB_STREAM_LABELS
         */
        Optional<List<String>> streamLabels();

        /**
         * Emulates the transaction conflicts DynamoDB reports under contention: a TransactWriteItems keeps its
         * items busy for a few milliseconds, so a PutItem, UpdateItem or DeleteItem on one fails with
         * TransactionConflictException and another TransactWriteItems or a TransactGetItems is cancelled with
         * TransactionConflict. Off, overlapping transactions serialize instead. The native backend only.
         * Env: FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED.
         */
        @WithDefault("false")
        boolean transactionConflictsEnabled();

        /**
         * The write units each partition key of a table or a global secondary index can use per second. A write to a
         * key with none left is throttled as on AWS, whose limit is 1000 per partition. 0 turns the limit off. The
         * native backend only.
         * Env: FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND.
         */
        @WithDefault("0")
        int partitionWriteUnitsPerSecond();

        /**
         * The same for reads. AWS allows 3000 read units per second and partition.
         * Env: FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND.
         */
        @WithDefault("0")
        int partitionReadUnitsPerSecond();

        /**
         * Whether the operations that AWS answers in a new order on each call do the same: the
         * ReturnValues of PutItem, UpdateItem and DeleteItem, the Item of a failed condition check,
         * TransactGetItems and the Item of a TransactWriteItems cancellation reason. Map keys and
         * top-level attributes come back shuffled. False keeps the stored order. The native backend only.
         * Env: FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER
         */
        @WithDefault("true")
        boolean randomizeAttributeOrder();

        /** The engine behind the DynamoDB API: {@code native} or {@code local}. Env: FLOCI_SERVICES_DYNAMODB_BACKEND. */
        @WithDefault("native")
        String backend();

        /**
         * How the native backend keeps the items of its tables: {@code v1} as objects in maps, {@code v2} as bytes in
         * blocks of memory. Both answer the same, and each opens what the other saved.
         * Env: FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE.
         */
        @WithDefault("v1")
        NativeEngine nativeEngine();

        /** The engines {@link #nativeEngine()} accepts. */
        enum NativeEngine { V1, V2 }

        /** The DynamoDB Local base URL, required when backend is local. Env: FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT. */
        Optional<String> localEndpoint();

        /** Env: FLOCI_SERVICES_DYNAMODB_LOCAL_CONNECT_TIMEOUT_SECONDS. */
        @WithDefault("2")
        int localConnectTimeoutSeconds();

        /** Env: FLOCI_SERVICES_DYNAMODB_LOCAL_REQUEST_TIMEOUT_SECONDS. */
        @WithDefault("10")
        int localRequestTimeoutSeconds();
    }

    interface SnsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ApiGatewayServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Maximum #foreach loop iterations allowed in a single VTL mapping template render, as a
         *  hard backstop against runaway loops. Env: FLOCI_SERVICES_APIGATEWAY_VTL_MAX_LOOPS */
        @WithDefault("10000")
        int vtlMaxLoops();

        /** Maximum rendered output size, in characters, for a single VTL mapping template render.
         *  Env: FLOCI_SERVICES_APIGATEWAY_VTL_MAX_OUTPUT_CHARS */
        @WithDefault("1048576")
        int vtlMaxOutputChars();

        /** Wall-clock execution budget, in milliseconds, for a single VTL mapping template render.
         *  Env: FLOCI_SERVICES_APIGATEWAY_VTL_TIMEOUT_MILLIS */
        @WithDefault("5000")
        long vtlTimeoutMillis();

        /**
         * Publishes the AWS/ApiGateway metrics of the REST, HTTP and WebSocket API stages that served a request or an
         * event, to CloudWatch once a minute. When off, requests are served as before and none is counted.
         * Env: FLOCI_SERVICES_APIGATEWAY_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();
    }

    interface IamServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean enforcementEnabled();

        /** Enables bounded metadata lookup and proof verification for current AssumeRole sessions. */
        @WithDefault("false")
        boolean issuedSessionVerificationEnabled();

        /** Enables issuer-owned current Lambda execution identity observations and proof verification. */
        @WithDefault("false")
        boolean lambdaIdentityVerificationEnabled();

        /**
         * Opt-in endpoint that returns SigV4 derived signing keys (never secrets) for sessions this
         * Floci issued, to the configured callers. See {@code DerivedSigningKeyController}.
         */
        DerivedSigningKeysConfig derivedSigningKeys();

        @WithDefault("false")
        boolean seedDeployerPrincipal();

        /** Owner-only local JSON file declaring explicit per-account bootstrap administrators. */
        Optional<String> bootstrapPrincipalsFile();

        /**
         * Local tab-separated file adding service-linked role rows for service principals the built-in table
         * ({@code iam/service-linked-roles.tsv}) does not cover, in its five-column format. It cannot override a
         * built-in row; a malformed row, a repeated principal or a built-in one fails the start.
         */
        Optional<String> serviceLinkedRolesFile();

        /**
         * Access key ID of the seeded deployer's key. The default {@code floci} is shorter than
         * the 16 characters IAM requires of an AccessKeyId, so DeleteAccessKey and UpdateAccessKey
         * refuse it; an ID of 16 to 128 word characters lets the key be retired like any other.
         * Seeding refuses to start with any other value outside that format.
         */
        @WithDefault("floci")
        String seedDeployerAccessKeyId();

        /**
         * Alias to seed for the default account at startup, so callers that read the account
         * alias find one without creating it first. Unset means the account has no alias, which
         * is the AWS default.
         */
        Optional<String> accountAlias();

        /**
         * UUID to fix the default account's outbound web identity federation issuer on, so a relying
         * party can be configured with that issuer, and with the key set route the same UUID keys,
         * before it is asked to check a token. Unset, which is what AWS does for a new account, mints
         * a fresh UUID the first time the feature is enabled. IAM mints a lowercase UUID and a relying
         * party compares {@code iss} exactly, so only that form is accepted.
         */
        Optional<String> outboundFederationIssuerId();

        /**
         * Characters a role's trust policy can have, white space not counted, for an account whose quota AWS raised:
         * from the default, 2,048, to the 8,192 AWS raises it to at most. Unset means the default.
         */
        OptionalInt roleTrustPolicyLength();

        /**
         * A file holding the permissions boundaries AWS registers for a delegation partner out of
         * band, as a JSON object of partner account id to an object of boundary ARN to policy
         * document. AWS registers those by email with no API at all, and reports them on a
         * delegation request rather than taking them from one, so a request a registered partner
         * files carries what this names. Unset, which is the default, registers nothing: a request
         * reports no {@code RolePermissionRestrictionArns} and a role created with delegated
         * credentials carries only the boundary its own call asks for.
         */
        Optional<String> partnerPermissionBoundariesPath();

        /**
         * Optional local account-root ARN to service-principal membership JSON file, read at startup. A membership is a
         * name, or a name with condition keys of the service's own, with the callers and with the roles it is for.
         */
        Optional<String> servicePrincipalMembershipsPath();
    }

    /** {@code floci.services.iam.derived-signing-keys.*}; nothing but {@code enabled} is read while it is false. */
    interface DerivedSigningKeysConfig {
        @WithDefault("false")
        boolean enabled();

        /** An access key ID allowed to call the endpoint; never an IAM-store key. */
        Optional<String> callerAccessKeyId();

        /** File holding that caller's secret access key (owner-only permissions). */
        Optional<String> callerSecretAccessKeyFile();

        /**
         * Roles whose sessions may call the endpoint, beside that caller or instead of it: role ARNs whose role name
         * may hold {@code *} and {@code ?}, for a name CloudFormation generates.
         */
        Optional<List<String>> callerRoles();

        /** Exact regions a key may be derived for. */
        Optional<List<String>> allowedRegions();

        /** Exact SigV4 signing names a key may be derived for; names Floci serves are refused. */
        Optional<List<String>> allowedServices();

        /**
         * Those of {@link #allowedServices} that may be names Floci serves. Whoever gets such a key can sign for Floci,
         * too, as the session, for that day and Region: at every service, because the name in the credential scope of an
         * {@code Authorization} header is not compared with the service that the request reaches.
         */
        Optional<List<String>> allowedServedServices();

        /** {@code signing} (kSigning) and/or {@code service} (kService). */
        @WithDefault("signing")
        List<String> allowedLevels();
    }

    interface MskServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("redpandadata/redpanda:v26.3.1@sha256:260532f70fd840bf2159106bd4ef900f199c1f5ca2a23cb362642320513b90f5")
        String defaultImage();

        /**
         * The Prometheus node exporter a cluster's brokers run on port 11002 when its open monitoring enables
         * {@code nodeExporter}, as MSK's Open Monitoring does. Env: FLOCI_SERVICES_MSK_NODE_EXPORTER_IMAGE
         */
        @WithDefault("prom/node-exporter:v1.13.1@sha256:7296504d4ada44b7d7ab4431e27e9f9900d8488f8d55842f4b12ae2704e16dfe")
        String nodeExporterImage();

        @WithDefault("9300")
        int kafkaHostPortBase();

        @WithDefault("9399")
        int kafkaHostPortMax();

        @WithDefault("5000")
        long scramReconciliationIntervalMs();

        /**
         * Only applies when Floci runs in a container. The hostname each broker's host listener is advertised by, as
         * {@code <this hostname>:<port>}: a second Kafka listener, published to a host port from the kafka-host-port
         * range so clients on the Docker host can reach it. {@code localhost} when unset.
         *
         * <p>When set, GetBootstrapBrokers lists the host listener after the brokers' names in their VPC, or after
         * {@code <container-name>:9092} on a network the brokers are placed on ({@link #dockerNetwork}), so clients in
         * either place can each discover the broker. When unset or blank, only a cluster whose brokers are not served
         * in a VPC has a host listener on MSK's own network. Env: FLOCI_SERVICES_MSK_BOOTSTRAP_HOSTNAME
         */
        Optional<String> bootstrapHostname();

        /**
         * Docker network for the brokers, and for the Kafka REST bridges and relays in front of them. Empty: MSK's own
         * backend network, which Floci makes and only these containers and Floci join. Every container on a network
         * named here reaches the brokers' listeners directly, from outside the clusters' VPCs.
         * Env: FLOCI_SERVICES_MSK_DOCKER_NETWORK
         */
        Optional<String> dockerNetwork();

        /**
         * Whether a provisioned cluster's brokers are served in its VPC: each at an address of a client subnet, on
         * Kafka's port 9092 and, with open monitoring, the node exporter's 11002, under the DNS name MSK gives it.
         * It needs Docker-backed VPC networks ({@code floci.services.ec2.vpc-networks.enabled}).
         *
         * <p>Unset, the default, serves them wherever they can be. {@code true} does the same and warns about a
         * cluster whose brokers cannot be. {@code false} serves none, so only the host listener reaches a broker.
         * Env: FLOCI_SERVICES_MSK_ENDPOINTS_IN_VPC
         */
        Optional<Boolean> endpointsInVpc();

        /**
         * Whether TagResource, UntagResource and ListTagsForResource act on a configuration as well as a cluster, as
         * Floci did before following AWS, kept for state and scripts that rely on it. AWS tags no MSK configuration: it
         * refuses a configuration's ARN on those operations ("Invalid input resource arn"), which Floci does when this
         * is off, the default. Env: FLOCI_SERVICES_MSK_CONFIGURATION_TAGS
         */
        @WithDefault("false")
        boolean configurationTags();
    }

    interface AmazonMqServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("rabbitmq:3-management@sha256:e582c0bc7766f3342496d8485efb5a1df782b5ce3886ad017e2eaae442311f69")
        String defaultImage();

        /**
         * Host port range the AMQP listener (container port 5672) is published on, one
         * port per broker. Published in both topologies: no Floci-internal proxy fronts
         * the broker, so the Docker host-port binding is the only way a client outside
         * the Docker network (e.g. on the host, with Floci itself containerized) can
         * reach it (#3240). Env: FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_BASE
         */
        @WithDefault("5672")
        int amqpHostPortBase();

        /** Env: FLOCI_SERVICES_AMAZONMQ_AMQP_HOST_PORT_MAX */
        @WithDefault("5699")
        int amqpHostPortMax();

        /**
         * Host port range the RabbitMQ management console (container port 15672) is
         * published on. Env: FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_BASE
         */
        @WithDefault("15672")
        int consoleHostPortBase();

        /** Env: FLOCI_SERVICES_AMAZONMQ_CONSOLE_HOST_PORT_MAX */
        @WithDefault("15699")
        int consoleHostPortMax();
    }

    interface KinesisAnalyticsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, StartApplication comes up RUNNING immediately with no backing Flink
         *  container. Useful for tests and hosts without a Docker daemon. */
        @WithDefault("false")
        boolean mock();

        /**
         * Optional fixed image used for every application regardless of the requested
         * {@code RuntimeEnvironment} (private registry mirror, pinned patch). When unset, the image
         * is chosen from the runtime via {@code KinesisAnalyticsRuntimes.imageFor(runtimeEnvironment)}.
         */
        Optional<String> defaultImage();
    }

    interface ElastiCacheServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("6379")
        int proxyBasePort();

        @WithDefault("6399")
        int proxyMaxPort();

        @WithDefault("valkey/valkey:8@sha256:77155c89fcd7fd7a2c129f308630ca0807dc152b913897c7b03e5cfc29197dc0")
        String defaultImage();

        @WithDefault("memcached:1.6@sha256:7556bda7586467eb8af585e31bb15d105885ca3aab93e4f60c05178e3ca733ea")
        String defaultMemcachedImage();

        /**
         * Start and snapshot the backend of a Redis or Valkey replication group the way an image
         * with no shell and no CLI needs: server flags go to the container as arguments instead of
         * the {@code VALKEY_EXTRA_FLAGS} hook, and a snapshot is taken with {@code SAVE} over the
         * RESP connection and read out of the container through the Docker archive API. Off by
         * default and never inferred from the image name: the default image keeps the
         * {@code VALKEY_EXTRA_FLAGS} and CLI path. Either way a snapshot is restored by placing its
         * file in the data directory before the server starts, so no {@code DEBUG} command is involved.
         */
        @WithDefault("false")
        boolean shellLessBackend();

        /**
         * Name of the snapshot file the server loads from its data directory at startup. A restore
         * places the snapshot under this name on either path, and with {@link #shellLessBackend()} a
         * snapshot export falls back to it when the server does not report {@code dbfilename}.
         * Set it to the name the image's server uses ({@code dump.rdb} for Redis and Valkey).
         */
        @WithDefault("dump.rdb")
        String shellLessBackendDbfilename();

        /**
         * Docker network to attach ElastiCache containers to. Empty: a Valkey or Redis backend, which only Floci's
         * proxy dials, joins ElastiCache's own backend network, and a Memcached cluster, which clients reach directly,
         * joins Floci's network.
         */
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new ElastiCache backend (Valkey and Memcached) container; unset keeps the daemon default. Env: FLOCI_SERVICES_ELASTICACHE_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new ElastiCache backend (Valkey and Memcached) container, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_ELASTICACHE_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();

        /**
         * Hostname cluster-mode nodes announce in MOVED/ASK redirects and cluster topology,
         * and that is reported as the ConfigurationEndpoint. Must resolve to Floci from every
         * client location; set it when the main hostname only resolves inside Floci's Docker
         * network. Empty = the main hostname.
         */
        Optional<String> clusterAnnounceHostname();

        /**
         * Emit the OpenTelemetry metrics of node-based Valkey replication groups to CloudWatch, as ElastiCache does:
         * the vended metrics every 60 seconds while a group is available, and those a resource metrics
         * configuration selects every 15 seconds. Off by default, unlike AWS, where the vended metrics need no
         * action: every node adds a request of about 8 KB to CloudWatch's OTLP store each minute, and one of about
         * 18 KB each 15 seconds when a configuration selects every metric, which the store keeps for 14 days, and
         * reading them polls each node's server with {@code INFO}.
         */
        @WithDefault("false")
        boolean otelMetricsEnabled();
    }

    interface MemoryDbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("6400")
        int proxyBasePort();

        @WithDefault("6419")
        int proxyMaxPort();

        @WithDefault("valkey/valkey:8@sha256:77155c89fcd7fd7a2c129f308630ca0807dc152b913897c7b03e5cfc29197dc0")
        String defaultImage();

        /**
         * Docker network to attach MemoryDB containers to. Empty: MemoryDB's own backend network, which Floci makes
         * and only the backends and Floci join; a network named here must not be one workloads are on.
         */
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new MemoryDB backend container; unset keeps the daemon default. Env: FLOCI_SERVICES_MEMORYDB_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new MemoryDB backend container, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_MEMORYDB_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();
    }

    interface RedshiftServiceConfig {
        @WithDefault("true")
        boolean automatedSnapshotsEnabled();

        /**
         * Publish the AWS/Redshift CloudWatch metrics of every available cluster once a minute.
         * Env: FLOCI_SERVICES_REDSHIFT_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();
        @WithDefault("60")
        long snapshotSweepIntervalSeconds();

        /**
         * Copy snapshots of clusters with snapshot copy enabled into the destination Region.
         * Env: FLOCI_SERVICES_REDSHIFT_SNAPSHOT_COPY_ENABLED
         */
        @WithDefault("true")
        boolean snapshotCopyEnabled();

        @WithDefault("60")
        long snapshotCopySweepIntervalSeconds();

        /**
         * Run the scheduled actions of provisioned clusters, which pause or resume a cluster on a schedule.
         * Env: FLOCI_SERVICES_REDSHIFT_SCHEDULED_ACTIONS_ENABLED
         */
        @WithDefault("true")
        boolean scheduledActionsEnabled();

        @WithDefault("60")
        long scheduledActionSweepIntervalSeconds();
        @WithDefault("true")
        boolean enabled();
        @WithDefault("5439")
        int defaultPort();
        @WithDefault("postgres:15-alpine@sha256:9b8a3e9df409af98166c2faa940273f65a7a09fe4d5639c12027106aaaf3f8c1")
        String imageVersion();
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new backend. Env: FLOCI_SERVICES_REDSHIFT_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units. Env: FLOCI_SERVICES_REDSHIFT_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();

        // Port range the per-cluster auth proxies bind on the Floci host. Disjoint from
        // every other service's range (RDS uses 7001-7099).
        @WithDefault("7100")
        int proxyBasePort();
        @WithDefault("7199")
        int proxyMaxPort();

        /**
         * The one local listener address. Absent, it follows Floci's API: every address with a
         * wildcard API, as in the Docker images, otherwise loopback, the API's host and the docker0 bridge address. Outside loopback
         * it needs floci.security.allow-unsafe-network-exposure. Env: FLOCI_SERVICES_REDSHIFT_PROXY_BIND_ADDRESS.
         */
        Optional<String> proxyBindAddress();

        @WithDefault("1000")
        long pollIntervalMs();

        // Hostname clients use to reach a cluster endpoint. Empty -> resolved from
        // DockerHostResolver (falls back to "localhost").
        Optional<String> endpointHost();

        // Default lifetime for GetClusterCredentials / GetClusterCredentialsWithIAM when
        // DurationSeconds is omitted. AWS allows 900 to 3600.
        @WithDefault("900")
        int defaultCredentialDurationSeconds();

        // Bounds for the per-cluster auth proxy: how long a client has to complete the
        // startup/auth handshake, how long a backend connect attempt may take, and how many
        // concurrent connections the proxy accepts before refusing new ones.
        @WithDefault("10000")
        int proxyHandshakeTimeoutMillis();
        @WithDefault("5000")
        int proxyBackendConnectTimeoutMillis();
        @WithDefault("2000")
        int proxyMaxConnections();

        @WithDefault("1000000")
        long spectrumMaxRows();

        @WithDefault("false")
        boolean spectrumLakeFormationEnforcement();
    }

    interface PiServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface RdsServiceConfig {
        String DEFAULT_POSTGRES_IMAGE = "postgres:16-alpine@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93";
        String DEFAULT_MYSQL_IMAGE = "mysql:8.0@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b";
        String DEFAULT_MARIADB_IMAGE = "mariadb:11@sha256:2b25eed044d8a905fc485627cd479a424b44561ae5f5a39b63cc3e89edbb20d8";

        @WithDefault("true")
        boolean enabled();

        /** When true, DB clusters and instances are created instantly without a real Docker
         *  container or auth proxy (API/metadata only). Useful for CI and environments without
         *  access to the Docker socket. */
        @WithDefault("false")
        boolean mock();

        /** Interval between Performance Insights samples on a running PostgreSQL backend. */
        @WithDefault("1")
        int postgresTelemetryIntervalSeconds();

        @WithDefault("7000")
        int proxyBasePort();

        @WithDefault("7099")
        int proxyMaxPort();

        /**
         * The one local TCP listener address. Absent, it follows Floci's API: every address with a
         * wildcard API, as in the Docker images, otherwise loopback, the API's host and the docker0 bridge address. Outside loopback
         * it needs floci.security.allow-unsafe-network-exposure. Env: FLOCI_SERVICES_RDS_PROXY_BIND_ADDRESS.
         */
        Optional<String> proxyBindAddress();

        /** When true, Describe* reports the Port a client requested instead of the proxy port.
         *  The proxy still listens in the proxy port range; connect there. */
        @WithDefault("false")
        boolean advertiseRequestedPort();

        /**
         * When true, a DB instance in a subnet with a Docker-backed VPC network gets its own address there and
         * serves the Port it was created with, or its engine's default, under the endpoint name RDS gives it,
         * which Floci's DNS server answers. A DB cluster's instances serve its port the same way, and its cluster,
         * reader and custom endpoint names resolve to them; a DB proxy's endpoints serve its engine family's port
         * at their own addresses. Off, every endpoint is Floci's address and a proxy port.
         */
        @WithDefault("false")
        boolean endpointsInVpc();

        /** Empty when Floci should adapt its built-in image to the requested engine version. */
        Optional<String> defaultPostgresImage();

        /**
         * S3 bucket a snapshot export stages each table's rows and Parquet in, before the finished
         * Parquet is written to the export's own bucket. Created on first use if it doesn't exist.
         */
        @WithDefault("floci-rds-export-staging")
        String exportStagingBucket();

        /** Empty when Floci should adapt its built-in image to the requested engine version. */
        Optional<String> defaultMysqlImage();

        /** Empty when Floci should adapt its built-in image to the requested engine version. */
        Optional<String> defaultMariadbImage();

        /** Docker image used for SQL Server instances when no override is configured. */
        @WithDefault("mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04@sha256:11927f5edc5122658e90b3a80ee36e8aef779310bf771415c1d89271859c73fd")
        String defaultSqlServerImage();

        /** Hostname advertised for RDS endpoints. Uses published Docker ports when configured. */
        Optional<String> endpointHost();

        /** Whether a PostgreSQL IAM auth token must have been generated for the endpoint the
         *  instance publishes (hostname, port and region), as on RDS. On by default; turn it off
         *  when clients generate tokens for a container name or DNS alias the endpoint does not
         *  publish. MySQL and MariaDB always require it.
         *  Env: FLOCI_SERVICES_RDS_IAM_TOKEN_ENDPOINT_BINDING */
        @WithDefault("true")
        boolean iamTokenEndpointBinding();

        /** Docker network to attach DB containers to. Empty = default bridge. */
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new RDS database container, export containers included; unset keeps the daemon default. Env: FLOCI_SERVICES_RDS_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new RDS database container, export containers included, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_RDS_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();

        // Bounds for the per-instance auth proxy: how long a client has to complete the
        // startup/auth handshake, how long a backend connect attempt may take, and how many
        // concurrent connections the proxy accepts before refusing new ones.
        @WithDefault("10000")
        int proxyHandshakeTimeoutMillis();
        @WithDefault("5000")
        int proxyBackendConnectTimeoutMillis();
        @WithDefault("100")
        int proxyMaxConnections();

        /** Whether an Aurora Serverless v2 cluster with MinCapacity 0 pauses its container
         *  after SecondsUntilAutoPause without connections, as Aurora does.
         *  Env: FLOCI_SERVICES_RDS_AURORA_AUTO_PAUSE_ENABLED */
        @WithDefault("true")
        boolean auroraAutoPauseEnabled();

        /** How long the first connection to an auto-paused cluster is held while it resumes.
         *  Aurora takes about 15 seconds; 0 resumes at once.
         *  Env: FLOCI_SERVICES_RDS_AURORA_RESUME_DELAY_MILLIS */
        @WithDefault("0")
        int auroraResumeDelayMillis();
    }

    interface DsqlServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, clusters have no database and are ACTIVE at once, without Docker. */
        @WithDefault("false")
        boolean mock();

        /**
         * Port every cluster endpoint is served on, as on AWS, where a DSQL endpoint is always
         * reached on 5432. Clients connect to {@code <id>.dsql.<region>.<endpoint-suffix>} with TLS,
         * and the server name they send picks the cluster.
         */
        @WithDefault("5432")
        int port();

        /**
         * Domain under which cluster endpoints are named, {@code <id>.dsql.<region>.<suffix>}. The
         * default resolves to the loopback address on the host and to Floci inside its Docker
         * network, so an endpoint works unchanged in both.
         */
        @WithDefault("localhost.floci.io")
        String endpointSuffix();

        /** PostgreSQL image each cluster's database runs in. DSQL is PostgreSQL 16 compatible. */
        @WithDefault("postgres:16-alpine@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93")
        String image();

        /**
         * Docker network for the database containers. Defaults to DSQL's own backend network, which Floci makes and
         * only the databases and Floci join; a network named here must not be one workloads are on.
         */
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new DSQL database container; unset keeps the daemon default. Env: FLOCI_SERVICES_DSQL_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new DSQL database container, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_DSQL_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();

        /**
         * Where cluster databases live: {@code docker} runs a PostgreSQL container per cluster,
         * {@code external} uses one PostgreSQL server that already runs, see {@link External}. Any
         * other value fails Floci's start.
         */
        @WithDefault("docker")
        Backend backend();

        /** The PostgreSQL server of the {@code external} backend. */
        External external();

        /** Kinds of backend {@link #backend()} accepts. */
        enum Backend { DOCKER, EXTERNAL }

        interface External {
            /** Host of the PostgreSQL server. Required with the {@code external} backend. */
            Optional<String> host();

            @WithDefault("5432")
            int port();

            /**
             * Maintenance database Floci connects to in order to create, and later drop, each
             * cluster's own database and roles.
             */
            @WithDefault("postgres")
            String database();

            /**
             * Role Floci connects as. It must be a superuser: Floci installs event triggers and
             * creates each cluster's database and roles.
             */
            @WithDefault("postgres")
            String username();

            /** Password of {@link #username()}; none when the server trusts the connection. */
            Optional<String> password();
        }
    }

    interface RdsDataServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("180")
        long transactionTtlSeconds();

        @WithDefault("false")
        boolean databaseResumingExceptionEnabled();
    }

    interface RedshiftDataServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("24")
        int resultTtlHours();

        @WithDefault("10")
        int maxConcurrentStatements();

        @WithDefault("100")
        int queueCapacity();

        @WithDefault("10")
        int shutdownTimeoutSeconds();
    }

    interface RedshiftServerlessServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("true")
        boolean snapshotExpirationEnabled();

        @WithDefault("60")
        int snapshotExpirationSweepIntervalSeconds();

        @WithDefault("true")
        boolean snapshotCopyEnabled();

        @WithDefault("60")
        int snapshotCopySweepIntervalSeconds();

        @WithDefault("true")
        boolean scheduledActionsEnabled();

        @WithDefault("60")
        int scheduledActionSweepIntervalSeconds();
    }

    interface NeptuneServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Metadata-only clusters and snapshots, explicitly without a graph backend. */
        @WithDefault("false")
        boolean mock();

        /** Base port of the proxy port range. First cluster gets this port. */
        @WithDefault("8182")
        int proxyBasePort();

        /** Inclusive upper bound of the proxy port range. */
        @WithDefault("8282")
        int proxyMaxPort();

        /**
         * Backend graph engine and query language: {@code gremlin} (Apache TinkerPop, Gremlin
         * over WebSocket) or {@code neo4j} (Neo4j, openCypher over Bolt). Mirrors LocalStack's
         * {@code NEPTUNE_DB_TYPE}.
         */
        @WithDefault("gremlin")
        String dbType();

        /** Image used when {@code db-type=gremlin}. */
        @WithDefault("tinkerpop/gremlin-server:3.7.3@sha256:675d648b4b272c32ce556da68be6d79cfa45c104dd24fd06e49a556cee44aa9c")
        String defaultImage();

        /** Image used when {@code db-type=neo4j} (openCypher / Bolt). */
        @WithDefault("neo4j:5-community@sha256:1d8d184679210c332c1ce719bc6b4d17dbed03ee80c419d0c10296fe6ecf3fd5")
        String defaultNeo4jImage();

        /**
         * Docker network for the Gremlin Server and Neo4j containers. Empty: Neptune's own backend network, which
         * Floci makes and only the backends and Floci join; a network named here must not be one workloads are on.
         */
        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new Neptune backend container; unset keeps the daemon default. Env: FLOCI_SERVICES_NEPTUNE_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new Neptune backend container, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_NEPTUNE_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();
    }

    interface DocDbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("mongo:7.0@sha256:2e7d41a1f44c2298ee549ab9be485f1e09fc80864b39d55b2a738d7bd8651208")
        String defaultImage();

        Optional<String> dockerNetwork();

        /** Optional positive memory limit per new DocumentDB backend container; unset keeps the daemon default. Env: FLOCI_SERVICES_DOCDB_CONTAINER_MEMORY_MB. */
        Optional<Integer> containerMemoryMb();

        /** Optional positive CPU quota per new DocumentDB backend container, in 1/1024 CPU units; unset keeps the daemon default. Env: FLOCI_SERVICES_DOCDB_CONTAINER_CPU_UNITS. */
        Optional<Integer> containerCpuUnits();
    }

    interface EventBridgeServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Publishes the AWS/Events metrics of the rules that matched an event or invoked a target, to CloudWatch once
         * a minute. When off, events are matched and delivered as before and none is counted.
         * Env: FLOCI_SERVICES_EVENTBRIDGE_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();
    }

    interface EventBridgeV2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudMapServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Delay before an async operation (CreateNamespace, RegisterInstance, …)
         *  transitions from PENDING to SUCCESS. 0 = complete immediately. */
        @WithDefault("0")
        int operationCompletionDelaySeconds();
    }

    interface EmrServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Publish the AWS/ElasticMapReduce CloudWatch metrics of every running or waiting cluster every five minutes.
         * Env: FLOCI_SERVICES_EMR_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Resize the core and task nodes of every running or waiting cluster with a ManagedScalingPolicy once a minute,
         * within the policy's limits, as managed scaling does.
         * Env: FLOCI_SERVICES_EMR_MANAGED_SCALING_ENABLED
         */
        @WithDefault("true")
        boolean managedScalingEnabled();

        @WithDefault("emr-7.5.0")
        String defaultReleaseLabel();

        /**
         * How long a new cluster takes to be ready to run steps, the first half STARTING and the second
         * BOOTSTRAPPING; 0 makes it ready as soon as it is created.
         */
        @WithDefault("0")
        int clusterStartupDelaySeconds();

        /** How long a step stays RUNNING before it completes; 0 completes it as soon as it starts. */
        @WithDefault("0")
        int stepDurationSeconds();

        /** How long a cluster stays TERMINATING before it is TERMINATED; 0 ends it at once. */
        @WithDefault("0")
        int clusterTerminationDelaySeconds();

        /**
         * {@code immediate} completes each step by time without running anything; {@code docker} runs each
         * Spark step's {@code spark-submit} in a container of the release's EMR Serverless image, which a cluster
         * with Hive has Hive added to, and that cluster's Hive steps' {@code hive} too.
         */
        @WithDefault("immediate")
        String runnerMode();

        Optional<String> dockerNetwork();

        /**
         * The image a {@code docker} step uses, with {@code %s} standing for the cluster's release label,
         * for example "registry.internal/emr-serverless/spark/%s:20250425". If omitted, Floci uses the
         * release's public EMR Serverless image on Amazon ECR Public. Every cluster also runs its HDFS in
         * {@link #hiveImageTemplate()}'s image, so a mirror names both.
         */
        Optional<String> imageTemplate();

        /**
         * The EMR Serverless Hive image every {@code docker} cluster runs its HDFS in, and a cluster with Hive takes
         * Hive from, into the image its bootstrap and steps run in, as {@link #imageTemplate()} names the image Hive
         * is added to, for example "registry.internal/emr-serverless/hive/%s:20250425". If omitted, Floci uses the
         * release's public EMR Serverless Hive image on Amazon ECR Public. An emr-spark-* release has none, so its
         * clusters run their HDFS in emr-7.5.0's.
         */
        Optional<String> hiveImageTemplate();

        /**
         * The memory, in MB, a {@code docker} cluster's NodeManager offers the YARN containers its steps' Spark
         * executors run in. EMR sizes it by the instance type; Floci's node shares the machine it runs on.
         *
         * Env var: FLOCI_SERVICES_EMR_YARN_NODE_MEMORY_MB
         */
        @WithDefault("4096")
        int yarnNodeMemoryMb();

        /**
         * The virtual cores a {@code docker} cluster's NodeManager offers YARN's containers.
         *
         * Env var: FLOCI_SERVICES_EMR_YARN_NODE_VCORES
         */
        @WithDefault("4")
        int yarnNodeVcores();

        /**
         * The most core and task nodes a {@code docker} cluster runs as containers of their own, core nodes first; each
         * costs 300 to 800 MB while idle. With 0 the primary node holds its DataNode and NodeManager, as a cluster of one
         * node does.
         *
         * Env var: FLOCI_SERVICES_EMR_YARN_MAX_WORKER_NODES
         */
        @WithDefault("4")
        int yarnMaxWorkerNodes();

        /** Apache Pig for a {@code docker} cluster's Pig steps, which no AWS image carries; off unless enabled. */
        EmrPigConfig pig();

        /** Apache Sqoop for a {@code docker} cluster's Sqoop steps, which no AWS image carries; off unless enabled. */
        EmrSqoopConfig sqoop();

        /** Trino on a {@code docker} cluster's primary node, which no AWS image carries; off unless enabled. */
        EmrTrinoConfig trino();

        /** PrestoDB on a {@code docker} cluster's primary node, which no AWS image carries; off unless enabled. */
        EmrPrestoConfig presto();

        /**
         * HBase, with ZooKeeper, on a {@code docker} cluster's nodes, which no AWS image carries; off unless enabled.
         */
        EmrHbaseConfig hbase();

        /** Apache Phoenix on a {@code docker} cluster's HBase, which no AWS image carries; off unless enabled. */
        EmrPhoenixConfig phoenix();

        /** Apache Livy's server on a {@code docker} cluster, which no AWS image carries; off unless enabled. */
        EmrLivyConfig livy();

        /** Apache Zeppelin's server on a {@code docker} cluster, which no AWS image carries; off unless enabled. */
        EmrZeppelinConfig zeppelin();

        /** Apache Oozie's server on a {@code docker} cluster, which no AWS image carries; off unless enabled. */
        EmrOozieConfig oozie();

        /**
         * Hue on a {@code docker} cluster, from the Hue project's image, as no AWS image carries it; off unless
         * enabled.
         */
        EmrHueConfig hue();

        /**
         * JupyterHub on a {@code docker} cluster, from the Jupyter project's image with Floci's Sparkmagic, as no AWS
         * image carries it; off unless enabled.
         */
        EmrJupyterHubConfig jupyterhub();

        /** EMR's Flink on a {@code docker} cluster, from AWS's own Flink image, a large pull; off unless enabled. */
        EmrFlinkConfig flink();

        /**
         * When true, Floci removes, in the {@code docker} runner mode, every EMR step driver and bootstrap
         * container a previous run of <em>this same</em> Floci left on the daemon (matched by the
         * {@code io.floci.owner} label), and the images bootstrap actions left for clusters that are gone or
         * have ended, when the EMR service starts. Turn it off when two Floci instances share a daemon with
         * the same port and no resource namespace, so one does not remove the other's drivers.
         *
         * Env var: FLOCI_SERVICES_EMR_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();
    }

    interface EmrPigConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Pig has Apache Pig in the image its steps
         * run in, downloaded from {@link #urls()} when Floci makes that image, and its Pig steps run it. Off by default,
         * as the download is Apache's, not AWS's, and about 470 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_PIG_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache Pig's binary distribution from, the first that answers: Apache's download CDN,
         * which serves current releases, then its archive, which keeps every release.
         *
         * Env var: FLOCI_SERVICES_EMR_PIG_URLS
         */
        @WithDefault("https://dlcdn.apache.org/pig/pig-0.18.0/pig-0.18.0.tar.gz,"
                + "https://archive.apache.org/dist/pig/pig-0.18.0/pig-0.18.0.tar.gz")
        List<String> urls();

        /**
         * The SHA-256 of the distribution {@link #urls()} name; one downloaded with another fails the step, and no
         * image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_PIG_SHA256
         */
        @WithDefault("6845adb936a3c3bcc71451765953cae4103e410ba2f6c5a47cc9becade0a434a")
        String sha256();
    }

    interface EmrSqoopConfig {
        /**
         * When true, a {@code docker} cluster that runs YARN, whose {@code Applications} name Sqoop, of a release that
         * has it ({@code emr-7.4.0} or earlier), has Apache Sqoop in the image its steps run in, downloaded from
         * {@link #urls()} when Floci makes that image, and its Sqoop steps run it. Off by default, as the download is
         * Apache's, not AWS's.
         *
         * Env var: FLOCI_SERVICES_EMR_SQOOP_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache Sqoop's binary distribution from, the first that answers: Apache's archive,
         * which keeps the releases of a retired project such as Sqoop.
         *
         * Env var: FLOCI_SERVICES_EMR_SQOOP_URLS
         */
        @WithDefault("https://archive.apache.org/dist/sqoop/1.4.7/sqoop-1.4.7.bin__hadoop-2.6.0.tar.gz")
        List<String> urls();

        /**
         * The SHA-512 of the distribution {@link #urls()} name, which Apache signs but publishes only an MD5 of; one
         * downloaded with another fails the step, and no image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_SQOOP_SHA512
         */
        @WithDefault("b8330e5a1f8c84b406b9acc9834a53aeea6f8af30b7d4cc973788147796826640f4fbbf6c6da42f3cbd67f66f125c99"
                + "71a131c4e6aa37e3011225bbf04638426")
        String sha512();
    }

    interface EmrTrinoConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Trino runs Trino's coordinator on its
         * primary node, from {@link #image()}, and its steps run {@code trino-cli}. Off by default, as the image is the
         * Trino project's, not AWS's, about 1 GB to pull, and its container takes {@link #memoryMb()}.
         *
         * Env var: FLOCI_SERVICES_EMR_TRINO_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * The image Trino runs from, {@code %s} the Trino version of the cluster's release as the Release Guide gives
         * it, without AWS's build suffix. One with no {@code %s} serves every release.
         *
         * Env var: FLOCI_SERVICES_EMR_TRINO_IMAGE
         */
        @WithDefault("trinodb/trino:%s")
        String image();

        /**
         * The memory, in MiB, of the container Trino's coordinator runs in, 80% of which its image gives Trino's heap.
         *
         * Env var: FLOCI_SERVICES_EMR_TRINO_MEMORY_MB
         */
        @WithDefault("2048")
        int memoryMb();

        /**
         * The most Trino workers a cluster runs: one on each of its core and task nodes, as EMR's do, of those Floci
         * runs ({@code yarn-max-worker-nodes}), up to this many, core nodes first; 0 runs none, the coordinator then
         * running the queries itself.
         *
         * Env var: FLOCI_SERVICES_EMR_TRINO_MAX_WORKERS
         */
        @WithDefault("4")
        int maxWorkers();

        /**
         * The memory, in MiB, of the container each Trino worker runs in, 80% of which its image gives Trino's heap.
         *
         * Env var: FLOCI_SERVICES_EMR_TRINO_WORKER_MEMORY_MB
         */
        @WithDefault("2048")
        int workerMemoryMb();
    }

    interface EmrHueConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Hue runs it beside its primary node, from
         * the Hue project's image, its HDFS file browser and YARN job browser on the cluster's. Off by default, as the
         * image is a pull of about 600 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_HUE_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * The image Hue runs from, {@code %s} the Hue version of the cluster's release as the Release Guide gives it.
         * One with no {@code %s} serves every release. Floci starts it as root and runs its {@code startup.sh} as its
         * {@code hue} user with {@code runuser}, as the Hue project's images have both.
         *
         * Env var: FLOCI_SERVICES_EMR_HUE_IMAGE
         */
        @WithDefault("gethue/hue:%s")
        String image();

        /**
         * The memory, in MiB, of the container Hue runs in.
         *
         * Env var: FLOCI_SERVICES_EMR_HUE_MEMORY_MB
         */
        @WithDefault("1024")
        int memoryMb();
    }

    interface EmrJupyterHubConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name JupyterHub runs it beside its primary
         * node, with Sparkmagic's kernels on the cluster's Livy, which {@code floci.services.emr.livy.enabled} runs.
         * Off by default, as the image is a pull of about 900 MB, to which Floci adds Sparkmagic from conda-forge once.
         *
         * Env var: FLOCI_SERVICES_EMR_JUPYTERHUB_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * The image JupyterHub runs from, {@code %s} the JupyterHub version of the cluster's release as the Release
         * Guide gives it. One with no {@code %s} serves every release. Floci adds Sparkmagic to its default image, the
         * Jupyter project's with JupyterHub and the scientific Python libraries, and keeps that image; another image
         * runs as it is, so it needs JupyterHub, Sparkmagic, PAM, {@code openssl} and a {@code jovyan} user. Floci
         * starts it as root.
         *
         * Env var: FLOCI_SERVICES_EMR_JUPYTERHUB_IMAGE
         */
        @WithDefault("jupyter/scipy-notebook:hub-%s")
        String image();

        /**
         * The memory, in MiB, of the container JupyterHub, its users' notebook servers and their kernels run in.
         *
         * Env var: FLOCI_SERVICES_EMR_JUPYTERHUB_MEMORY_MB
         */
        @WithDefault("2048")
        int memoryMb();
    }

    interface EmrHbaseConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name HBase runs Apache HBase, downloaded once
         * per cluster image, its master and ZooKeeper on the primary node and a region server on each core node. Off by
         * default, as the download is about 365 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_HBASE_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache HBase's binary distribution for Hadoop 3 from, the first that answers: Apache's
         * archive, which keeps every release, 2.6.4 being the newest release's HBase.
         *
         * Env var: FLOCI_SERVICES_EMR_HBASE_URLS
         */
        @WithDefault("https://archive.apache.org/dist/hbase/2.6.4/hbase-2.6.4-hadoop3-bin.tar.gz")
        List<String> urls();

        /**
         * The SHA-512 of the distribution {@link #urls()} name; one downloaded with another fails the step, and no
         * image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_HBASE_SHA512
         */
        @WithDefault("eb3af96419b8e10fb5a74c291e7e689b9dfc8b988f92018ba8a7f10939118d8497aa9d966af92806600491394da5c1e3"
                + "206903f1ebb8f0547ed7d712333570c0")
        String sha512();

        /**
         * Where Floci downloads Apache ZooKeeper's binary distribution from, the first that answers: Apache's archive,
         * 3.9.3 being the newest release's ZooKeeper.
         *
         * Env var: FLOCI_SERVICES_EMR_HBASE_ZOOKEEPER_URLS
         */
        @WithDefault("https://archive.apache.org/dist/zookeeper/zookeeper-3.9.3/apache-zookeeper-3.9.3-bin.tar.gz")
        List<String> zookeeperUrls();

        /**
         * The SHA-512 of the distribution {@link #zookeeperUrls()} name.
         *
         * Env var: FLOCI_SERVICES_EMR_HBASE_ZOOKEEPER_SHA512
         */
        @WithDefault("d44d870c1691662efbf1a8baf1859c901b820dc5ff163b36e81beb27b6fbf3cd31b5f1f075697edaaf6d3e7a4cb0cc92"
                + "f924dcff64b294ef13d535589bdaf143")
        String zookeeperSha512();
    }

    interface EmrPhoenixConfig {
        /**
         * When true, with {@code floci.services.emr.hbase.enabled} on too, a {@code docker} cluster whose {@code
         * Applications} name Phoenix runs Apache Phoenix on its HBase, downloaded once per cluster image, and Phoenix's
         * Query Server on the primary node. Off by default, as the downloads are about 420 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_PHOENIX_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache Phoenix's binary distribution for HBase 2.6 from, the first that answers:
         * Apache's archive, which keeps every release, 5.3.0 being the newest release's Phoenix.
         *
         * Env var: FLOCI_SERVICES_EMR_PHOENIX_URLS
         */
        @WithDefault("https://archive.apache.org/dist/phoenix/phoenix-5.3.0/phoenix-hbase-2.6-5.3.0-bin.tar.gz")
        List<String> urls();

        /**
         * The SHA-512 of the distribution {@link #urls()} name; one downloaded with another fails the step, and no
         * image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_PHOENIX_SHA512
         */
        @WithDefault("c46b2af0aa688a5ca3517fe386706532b9e5818f0d6b85d0cd9dbbd2c3353e81093815701a16ee927bb612f6321c2c2c"
                + "7b785a0a62d353f0837c75ac177286ed")
        String sha512();

        /**
         * Where Floci downloads the binary distribution of Apache Phoenix's Query Server from, the first that answers:
         * Apache's archive, 6.0.0 being the newest release's Query Server.
         *
         * Env var: FLOCI_SERVICES_EMR_PHOENIX_QUERY_SERVER_URLS
         */
        @WithDefault("https://archive.apache.org/dist/phoenix/phoenix-queryserver-6.0.0/"
                + "phoenix-queryserver-6.0.0-bin.tar.gz")
        List<String> queryServerUrls();

        /**
         * The SHA-512 of the distribution {@link #queryServerUrls()} name.
         *
         * Env var: FLOCI_SERVICES_EMR_PHOENIX_QUERY_SERVER_SHA512
         */
        @WithDefault("6e63be6784cd3613719b41c25d6e767c44bcc1d899081d92d49afce7e5e1a7bed4351521f1b385448770a45605ec73ba"
                + "8af115f4b875d4140aa792142b840d59")
        String queryServerSha512();
    }

    interface EmrLivyConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Livy runs Apache Livy's server, its
         * sessions and batches YARN applications on the cluster, downloaded once per cluster image. Off by default, as
         * the download is about 60 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_LIVY_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache Livy's binary distribution for Scala 2.12 from, the first that answers: Apache's
         * archive, which keeps every release, 0.8.0-incubating being the newest release's Livy.
         *
         * Env var: FLOCI_SERVICES_EMR_LIVY_URLS
         */
        @WithDefault("https://archive.apache.org/dist/incubator/livy/0.8.0-incubating/"
                + "apache-livy-0.8.0-incubating_2.12-bin.zip")
        List<String> urls();

        /**
         * The SHA-512 of the distribution {@link #urls()} name; one downloaded with another fails what needs the
         * cluster's image, its steps and Livy's server, and no image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_LIVY_SHA512
         */
        @WithDefault("467c977d4c72c67c2f7fa08134b9d0eeb5123b843cba67b5840620dba521e7f8cd532e7ab00b97b3e73cd737658f89"
                + "37b0fea6e8179242a5f1a6ce29ba7b1d4f")
        String sha512();
    }

    interface EmrZeppelinConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Zeppelin runs Apache Zeppelin's server,
         * its Spark interpreter's applications YARN applications on the cluster, downloaded once per cluster image. Off
         * by default, as the download is about 585 MB.
         *
         * Env var: FLOCI_SERVICES_EMR_ZEPPELIN_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Apache Zeppelin's binary distribution with the Spark interpreter from, the first that
         * answers: Apache's archive, which keeps every release, 0.11.1 being the Zeppelin of EMR's 7.x releases.
         *
         * Env var: FLOCI_SERVICES_EMR_ZEPPELIN_URLS
         */
        @WithDefault("https://archive.apache.org/dist/zeppelin/zeppelin-0.11.1/zeppelin-0.11.1-bin-netinst.tgz")
        List<String> urls();

        /**
         * The SHA-512 of the distribution {@link #urls()} name; one downloaded with another fails what needs the
         * cluster's image, its steps and Zeppelin's server, and no image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_ZEPPELIN_SHA512
         */
        @WithDefault("b4f40e2702c901ab69465e6f3a0ef37bd8148960162de46822d51fabf2a0883e09302bb2b6aa0d91145fdc2228aac"
                + "a1918757eb15473a2a99d447fa6c317015b")
        String sha512();
    }

    interface EmrOozieConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Oozie runs Apache Oozie's server, its
         * workflows' actions YARN applications on the cluster, downloaded once per cluster image. Off by default, as
         * the downloads are about 1.2 GB.
         *
         * Env var: FLOCI_SERVICES_EMR_OOZIE_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Where Floci downloads Oozie's server from, the first that answers: Apache Bigtop's package of Oozie 5.2.1,
         * the Oozie of EMR's 6.x and 7.x releases, built for Hadoop 3, as Apache publishes Oozie's source alone.
         *
         * Env var: FLOCI_SERVICES_EMR_OOZIE_URLS
         */
        @WithDefault("https://s3.amazonaws.com/repos.bigtop.apache.org" // partition-literal: configurable; Apache Bigtop's package repository, one address from every partition
                + "/releases/3.2.1/rockylinux/8/x86_64/oozie/noarch/oozie-5.2.1-2.el8.noarch.rpm")
        List<String> urls();

        /**
         * The SHA-512 of the package {@link #urls()} name; one downloaded with another fails what needs the cluster's
         * image, its steps and Oozie's server, and no image is made of it.
         *
         * Env var: FLOCI_SERVICES_EMR_OOZIE_SHA512
         */
        @WithDefault("85f86241345f3a83d1f4f9ffa23928908d93d7cb9a87e0aa85cae784c9975bb7f4c18d8553cbc9b1dc441cf9f2000cc"
                + "2129fd9fd9ca56763b77b9d3c0297b873")
        String sha512();

        /**
         * Where Floci downloads Oozie's client from, the first that answers: Apache Bigtop's package of it, the
         * {@code oozie} command and the jars the server's links lead to.
         *
         * Env var: FLOCI_SERVICES_EMR_OOZIE_CLIENT_URLS
         */
        @WithDefault("https://s3.amazonaws.com/repos.bigtop.apache.org" // partition-literal: configurable; Apache Bigtop's package repository, one address from every partition
                + "/releases/3.2.1/rockylinux/8/x86_64/oozie/noarch/oozie-client-5.2.1-2.el8.noarch.rpm")
        List<String> clientUrls();

        /**
         * The SHA-512 of the package {@link #clientUrls()} name.
         *
         * Env var: FLOCI_SERVICES_EMR_OOZIE_CLIENT_SHA512
         */
        @WithDefault("47df2f0b4346bf5ab91749027f608112586a7bd12ca5bd1cdae238581a7fee14fb41e62e59ef802340fa023ddca96a"
                + "55b35837b58b7ef2ebf7f3f719e566becc")
        String clientSha512();
    }

    interface EmrFlinkConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Flink has EMR's Flink in the image its
         * steps and YARN run in, taken from {@link #imageTemplate()} when Floci makes that image, so its steps run
         * {@code flink-yarn-session} and {@code flink}. Off by default, as the image is about 5 GB to pull.
         *
         * Env var: FLOCI_SERVICES_EMR_FLINK_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * The image EMR's Flink comes from, {@code %s} the cluster's release label: by default AWS's Amazon EMR on EKS
         * Flink image of the release, which has it where an EMR cluster does, in {@code /usr/lib/flink}.
         *
         * Env var: FLOCI_SERVICES_EMR_FLINK_IMAGE_TEMPLATE
         */
        @WithDefault("public.ecr.aws/emr-on-eks/flink/%s-flink:latest") // partition-literal: configurable; ECR Public exists only in the commercial partition
        String imageTemplate();
    }

    interface EmrPrestoConfig {
        /**
         * When true, a {@code docker} cluster whose {@code Applications} name Presto runs PrestoDB's coordinator on its
         * primary node, from {@link #image()}, and its steps run {@code presto-cli}. Off by default, as the image is the
         * Presto project's, not AWS's, about 4.2 GB to pull, and its container takes {@link #memoryMb()}.
         *
         * Env var: FLOCI_SERVICES_EMR_PRESTO_ENABLED
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * The image PrestoDB runs from, {@code %s} the Presto version of the cluster's release as the Release Guide
         * gives it, without AWS's build suffix. One with no {@code %s} serves every release.
         *
         * Env var: FLOCI_SERVICES_EMR_PRESTO_IMAGE
         */
        @WithDefault("prestodb/presto:%s")
        String image();

        /**
         * The memory, in MiB, of the container PrestoDB's coordinator runs in, 80% of which Floci gives PrestoDB's heap.
         *
         * Env var: FLOCI_SERVICES_EMR_PRESTO_MEMORY_MB
         */
        @WithDefault("2048")
        int memoryMb();

        /**
         * The most PrestoDB workers a cluster runs: one on each of its core and task nodes, as EMR's do, of those Floci
         * runs ({@code yarn-max-worker-nodes}), up to this many, core nodes first; 0 runs none, the coordinator then
         * running the queries itself.
         *
         * Env var: FLOCI_SERVICES_EMR_PRESTO_MAX_WORKERS
         */
        @WithDefault("4")
        int maxWorkers();

        /**
         * The memory, in MiB, of the container each PrestoDB worker runs in, 80% of which Floci gives PrestoDB's heap.
         *
         * Env var: FLOCI_SERVICES_EMR_PRESTO_WORKER_MEMORY_MB
         */
        @WithDefault("2048")
        int workerMemoryMb();
    }

    interface WafV2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SchedulerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Run the background dispatcher that fires schedule targets. Setting this
         * to {@code false} keeps the scheduler API CRUD-only (the pre-invocation
         * behavior). Invocation is only attempted when the service itself is enabled.
         */
        @WithDefault("true")
        boolean invocationEnabled();

        /**
         * How often the dispatcher scans for due schedules. Must be >= 1s;
         * default 10s is a reasonable trade-off between latency and load for local use.
         */
        @WithDefault("10")
        long tickIntervalSeconds();
    }

    interface CloudWatchLogsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("10000")
        int maxEventsPerQuery();

        /**
         * Upper bound on log events kept across all groups. The store is compacted into one JSON
         * document on every flush (under persistent mode it is journaled in between), so an
         * unbounded store turns a chatty or retrying Lambda into a sustained multi-hundred-MB/s
         * disk writer. Once exceeded the oldest events are evicted, but each group keeps its newest
         * ones, an equal share of half this number.
         */
        @WithDefault("20000")
        int maxStoredEvents();

        /**
         * Artificial Logs Insights query completion delay, in milliseconds. With the default 0,
         * queries complete immediately (fast local dev). A positive value emulates the real
         * asynchronous lifecycle — StartQuery → Running → Complete after this delay — which also
         * makes StopQuery on a still-running query return {@code success=true}.
         */
        @WithDefault("0")
        long queryCompletionDelayMs();

        /**
         * Publishes what the log groups take in under AWS/Logs to CloudWatch once a minute. When off, nothing is counted.
         * Env: FLOCI_SERVICES_CLOUDWATCHLOGS_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();
    }

    interface CloudWatchMetricsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Upper bound on the entries kept per account in each namespace a service publishes by
         * itself, such as AWS/SQS, or that log events declare metrics for in the embedded metric
         * format. An entry is a datapoint, or after five minutes all datapoints of a metric in an hour.
         * They are held in memory and written out whole, and those services add some for each resource
         * every minute, so without a bound the store could outgrow the heap before the 15 days AWS keeps
         * one-minute data. The oldest are dropped first once exceeded; 0 or less keeps them all. Other
         * namespaces, where only a client's PutMetricData writes, have no such bound.
         */
        @WithDefault("100000")
        int maxStoredDatapoints();

        /**
         * How many days each datapoint is kept, whoever wrote it. AWS keeps one-hour data for 455 days. What services
         * publish by themselves goes after 15 days, and sooner when this is less. Must be at least 1.
         *
         * Env var: FLOCI_SERVICES_CLOUDWATCHMETRICS_RETENTION_DAYS
         */
        @WithDefault("455")
        int retentionDays();

        /**
         * Whether a datapoint that a client sends with several {@code Values} is one entry in the store, as those that
         * Floci publishes are, and not one for each value. Statistics and percentiles are the same.
         *
         * Env var: FLOCI_SERVICES_CLOUDWATCHMETRICS_PACK_WEIGHTED_VALUES
         */
        @WithDefault("true")
        boolean packWeightedValues();

        /**
         * Schema names other than {@code CloudWatchLogRule} that PutInsightRule and
         * {@code AWS::CloudWatch::InsightRule} accept, for templates whose Contributor Insights rules
         * read a source Floci does not have. Such a rule is stored and described, but never evaluated,
         * so it has no report. Unset accepts none.
         *
         * Env var: FLOCI_SERVICES_CLOUDWATCHMETRICS_STORED_INSIGHT_RULE_SCHEMAS (comma-separated)
         */
        Optional<List<String>> storedInsightRuleSchemas();

        /**
         * How many Contributor Insights rules an account can have in a Region. AWS raises its quota of 100 on request.
         *
         * Env var: FLOCI_SERVICES_CLOUDWATCHMETRICS_MAX_INSIGHT_RULES
         */
        @WithDefault("100")
        int maxInsightRules();

        /**
         * The prefix of condition keys that say which metric a request is about, for policies that hold a workload to
         * metrics of its own. With {@code example}, each metric of a PutMetricData, and a GetMetricStatistics, gives
         * {@code example:namespace}, {@code example:metricname}, {@code example:dimensions} (the names of its
         * dimensions) and {@code example:dimension/<Name>} (the value of one). AWS documents
         * {@code cloudwatch:namespace} alone, which Floci gives a PutMetricData always. Unset gives no other.
         *
         * Env var: FLOCI_SERVICES_CLOUDWATCHMETRICS_METRIC_CONDITION_KEY_PREFIX
         */
        Optional<String> metricConditionKeyPrefix();
    }

    interface PaymentCryptographyServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SecretsManagerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("30")
        int defaultRecoveryWindowDays();

        @WithDefault("true")
        boolean scheduledRotationEnabled();

        @WithDefault("60")
        long rotationTickSeconds();
    }

    interface ApiGatewayV2ServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Shape of the {@code ApiEndpoint} that CreateApi, GetApi, GetApis, UpdateApi and the
         * CloudFormation {@code ApiEndpoint} attribute report.
         * <ul>
         *   <li>{@code floci}: an execute-api host Floci routes, named like load balancer DNS names:
         *       {@code http://<apiId>.execute-api.<region>.localhost.floci.io:4566} by default
         *       ({@code ws://} for WebSocket APIs; {@code floci.hostname} replaces
         *       {@code localhost.floci.io}, and scheme and port follow the effective base URL, so TLS
         *       switches to {@code https}/{@code wss}). A client that calls the endpoint it was given
         *       reaches Floci.</li>
         *   <li>{@code aws}: the AWS form, {@code https://<apiId>.execute-api.<region>.<dnsSuffix>},
         *       with the DNS suffix of the region's partition.</li>
         * </ul>
         * Either host is accepted on input under either setting. The value is fixed when the API
         * is created.
         */
        @WithDefault("floci")
        EndpointStrategy endpointStrategy();

        enum EndpointStrategy {
            FLOCI,
            AWS
        }
    }

    interface KinesisServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("0")
        long creatingDelayMillis();

        @WithDefault("0")
        long updatingDelayMillis();

        /**
         * Lifetime of ListShards and ListStreams NextTokens, in milliseconds. Defaults to 300000;
         * lowering it lets tests exercise the expiry path without waiting.
         */
        @WithDefault("300000")
        long listShardsNextTokenTtlMillis();
    }

    interface FirehoseServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * How often the buffer flusher checks for streams whose buffering
         * interval (BufferingHints.IntervalInSeconds) has elapsed. AWS delivers once
         * the first buffer condition is met, so a buffer is delivered at most this
         * long after its interval ends.
         */
        @WithDefault("1")
        long tickIntervalSeconds();

        /**
         * Emulator-only volume trigger: number of buffered records that forces
         * an immediate flush, complementing the stream's BufferingHints.
         * Disabled by default (0) so out-of-the-box delivery matches real AWS;
         * set to 1 for LocalStack-style record-at-a-time delivery in local dev.
         */
        @WithDefault("0")
        int flushRecordCount();

        /**
         * S3 bucket used to stage validated NDJSON batches before DuckDB writes
         * the Parquet object for data-format-converting delivery streams.
         * Created on first use if it doesn't exist.
         */
        @WithDefault("floci-firehose-staging")
        String stagingBucket();

        /**
         * Appends a newline to each delivered record that does not already end
         * with one. On by default for newline-delimited output in local dev; set
         * false to concatenate record bytes verbatim, as AWS does.
         */
        @WithDefault("true")
        boolean appendRecordNewline();
    }

    interface KmsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * {@code <account-id>=<service principal>} entries: ListGrants and ListRetirableGrants list a grant's
         * grantee or retiring principal in that account as that AWS service principal, as KMS lists an AWS
         * service's grantees (GrantListEntry). Grants, filters and authorization keep the stored principal; a
         * request the service makes on its own behalf is allowed by such a grant as well.
         * Empty by default.
         */
        Optional<List<String>> listedGranteeServicePrincipals();

        /**
         * {@code <service>:<Operation>=<member>[.<member>...]} entries: where a JSON request for the operation gives an
         * encryption context, a map of strings, for the requests its service makes to KMS. Its pairs are compared with
         * key policies and grant constraints beside those the service sends itself. Empty by default.
         * Env: FLOCI_SERVICES_KMS_FORWARDED_ENCRYPTION_CONTEXTS
         */
        Optional<List<String>> forwardedEncryptionContexts();

        /**
         * Refuse direct CreateGrant on AWS-managed keys, matching AWS. Set false only for an explicit emulator
         * compatibility exception. IAM authorization and other managed-key restrictions still apply.
         * Env: {@code FLOCI_SERVICES_KMS_BLOCK_AWS_MANAGED_KEY_GRANTS}.
         */
        @WithDefault("true")
        boolean blockAwsManagedKeyGrants();

        /** External key stores ({@code EXTERNAL_KEY_STORE} custom key stores). */
        KmsXksConfig xks();

        /** The attestation documents a request's {@code Recipient} carries. */
        KmsAttestationConfig attestation();
    }

    interface KmsAttestationConfig {
        /**
         * A PEM file of root certificates trusted beside the AWS Nitro Attestation PKI's, for attestation documents
         * made where there is no Nitro hardware. Unset, KMS takes AWS's own documents alone, as AWS does. Env:
         * {@code FLOCI_SERVICES_KMS_ATTESTATION_TRUSTED_ROOT_CERTIFICATES_PATH}
         */
        Optional<String> trustedRootCertificatesPath();

        /**
         * The AWS service {@code kms:RecipientAttestation:PCR8:ServiceName} holds for each value of an enclave's PCR8,
         * in hexadecimal, such as {@code ecs.amazonaws.com}. Empty by default: AWS keeps this mapping and publishes no
         * value of it.
         */
        Map<String, String> pcr8ServiceNames();
    }

    interface KmsXksConfig {
        /**
         * Exact external key store proxy hostnames allowed to resolve to loopback or private addresses, such as a
         * proxy on localhost or a Docker network. Empty by default, as AWS reaches a {@code PUBLIC_ENDPOINT} proxy
         * over the internet. A listed host still never reaches a link-local or metadata address. Env:
         * {@code FLOCI_SERVICES_KMS_XKS_ALLOWED_PRIVATE_PROXY_HOSTS}
         */
        Optional<List<String>> allowedPrivateProxyHosts();

        /**
         * A base64-encoded 256-bit AES key that encrypts each external key store's proxy secret access key at rest
         * with AES-256-GCM. Unset, the secret is stored as given, as IAM stores secret access keys. Env:
         * {@code FLOCI_SERVICES_KMS_XKS_CREDENTIAL_ENCRYPTION_KEY}
         */
        Optional<String> credentialEncryptionKey();
    }

    interface CognitoServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Google federation issuer; override to use a local OIDC provider for testing. */
        @WithDefault("https://accounts.google.com")
        String googleIssuer();

        /**
         * Rejects an app client whose token validity is outside AWS's limits: access and ID tokens
         * between 5 minutes and 1 day, refresh tokens between 60 minutes and 3,650 days. Env:
         * {@code FLOCI_SERVICES_COGNITO_ENFORCE_TOKEN_VALIDITY_LIMITS}
         *
         * <p>On by default, because a client that Floci accepts and AWS refuses only fails when it is
         * deployed. Turn it off to keep tokens shorter than AWS allows, such as a one-minute access
         * token for a test of what happens when it expires.
         */
        @WithDefault("true")
        boolean enforceTokenValidityLimits();
    }

    interface StepFunctionsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Publishes the AWS/States execution metrics of the state machines that ran an execution, to CloudWatch once a
         * minute. When off, executions run as before and none is counted.
         * Env: FLOCI_SERVICES_STEPFUNCTIONS_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /** Allows invoking plain HTTP endpoints. By default, AWS only allows HTTPS. */
        @WithDefault("true")
        boolean allowPlaintextHttp();

        /**
         * Path to a Step Functions Local compatible mock configuration file
         * ({@code MockConfigFile.json}). When set, {@code StartExecution} on
         * {@code <stateMachineArn>#<testCaseName>} runs the state machine with that test
         * case's mocked service integration responses. The main application.yml defaults
         * this to the {@code SFN_MOCK_CONFIG} environment variable for drop-in
         * compatibility with Step Functions Local.
         */
        Optional<String> mockConfigFile();

        /**
         * Ceiling, in seconds, on a Wait state pause and a Retry backoff. AWS allows waits far longer
         * than this, but the emulator caps them to keep runs fast. Raise it to exercise longer waits.
         */
        @WithDefault("30")
        int maxWaitSeconds();

        /**
         * Positive millisecond ceiling for Wait states and Retry backoffs. Overrides
         * {@code max-wait-seconds}; non-positive values keep the seconds setting.
         * Execution, task and heartbeat deadlines are not shortened.
         */
        @WithDefault("0")
        long maxWaitMillis();
    }

    interface SwfServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Run the background sweep that expires activity, decision, workflow and timer
         * timeouts. Setting this to {@code false} leaves timeouts recorded but never
         * fired, which is useful for tests that drive the clock themselves.
         */
        @WithDefault("true")
        boolean timeoutSweepEnabled();

        /**
         * How often the timeout sweep runs. SWF timeouts are specified in whole seconds,
         * so a 1s sweep bounds the observable lateness of an expiry at one second.
         */
        @WithDefault("1")
        long timeoutSweepIntervalSeconds();

        /**
         * Positive millisecond sweep interval, overriding {@code timeout-sweep-interval-seconds}.
         * Changes when expired timeouts are observed, not the recorded timeout deadlines.
         */
        @WithDefault("0")
        long timeoutSweepIntervalMillis();
    }

    interface CloudFormationServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Transport used for new wait-condition handles; existing handles keep their transport. */
        @WithDefault("s3")
        String waitConditionHandleTransport();

        @WithDefault("30")
        long deletedStackRetentionSeconds();

        /**
         * How many resources of one stack are created at the same time, each once those it depends on are, as AWS
         * creates them. A resource waiting for a signal does not count while it waits. 1, the default, creates them
         * one after another; so do values below 1.
         */
        @WithDefault("1")
        int maxConcurrentResources();

        /**
         * Whether an {@code AWS::Lambda::Function} whose template names code in S3 that cannot be
         * read should fall back to the built-in stub handler instead of failing the resource.
         *
         * <p>Defaults to {@code false}, matching real CloudFormation, which fails the resource and
         * rolls the stack back. Set to {@code true} to restore the older behaviour for a stack that
         * deliberately leaves Lambda packages unbuilt — note that such a stack reports
         * {@code CREATE_COMPLETE} while serving a placeholder that returns
         * {@code {"statusCode":200}}, so it cannot be used to verify the real function.
         */
        @WithDefault("false")
        boolean allowStubLambdaCode();

        /**
         * Whether a resource whose type Floci has no provisioner for may be stubbed: a synthetic
         * physical id, an {@code arn:<partition>:stub:::} ARN attribute and {@code CREATE_COMPLETE}.
         *
         * <p>Defaults to {@code true}, because Floci implements a fraction of the CloudFormation
         * registry and failing every other type would reject templates that are valid to AWS. The
         * stub is reported at warn and carries a resource status reason saying nothing was created,
         * so a {@code CREATE_COMPLETE} stack can still be read as one where some resources exist
         * only on paper. Set to {@code false} to fail such a resource instead, which rolls the
         * stack back, for a pipeline that must not pass over a resource it never got.
         */
        @WithDefault("true")
        boolean allowStubUnsupportedResourceTypes();

        /**
         * The resource types still stubbed with {@link #allowStubUnsupportedResourceTypes} off, such as
         * {@code AWS::Fake::Thing}, so a pipeline that fails on every type it never got can pass over the few it
         * does without. Case-sensitive, as CloudFormation's type names are. A type Floci provisions is provisioned.
         * Env: FLOCI_SERVICES_CLOUDFORMATION_STUBBED_RESOURCE_TYPES
         */
        Optional<List<String>> stubbedResourceTypes();

        /**
         * Whether a stack may create or update a resource whose template sets a property Floci
         * accepts and does not apply, one listed in {@code cloudformation/writable-property-gaps.tsv}.
         *
         * <p>Defaults to {@code true}: AWS applies every such property, so failing them would reject
         * templates that are valid to AWS. The resource is provisioned without them, reported at warn,
         * and its stack event carries a status reason naming them. Set to {@code false} to fail such a
         * resource instead, before anything is created, which rolls the stack back, for a pipeline that
         * must not pass over a setting that had no effect.
         */
        @WithDefault("true")
        boolean allowIgnoredProperties();

        /**
         * Physical ids for single resources of a stack, for templates in which another stack's resources are named
         * by literal ids: {@code ACCOUNT/REGION/STACK/LOGICAL_ID=ID} entries, for {@code AWS::EC2::VPC},
         * {@code AWS::EC2::Subnet}, {@code AWS::EC2::SecurityGroup}, {@code AWS::EC2::PrefixList},
         * {@code AWS::EC2::EIP}, whose id is its address, and {@code AWS::KMS::Key}. A resource that replaces such a
         * one in an update gets a generated id.
         * Env: FLOCI_SERVICES_CLOUDFORMATION_PHYSICAL_IDS
         */
        Optional<List<String>> physicalIds();
    }

    interface AcmPcaServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AcmServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Seconds to wait before transitioning from PENDING_VALIDATION to ISSUED (0 = immediate, the default).
         * A negative value never issues a requested public certificate: AWS leaves it pending until the
         * domain is validated, which this emulator cannot observe.
         */
        @WithDefault("0")
        int validationWaitSeconds();

        /**
         * Whether ACM's expiry sweep runs: managed renewal of private certificates 60 days before they
         * expire, and the daily "Approaching Expiration" and the "Expired" EventBridge events.
         */
        @WithDefault("false")
        boolean expirySweepEnabled();

        /** Seconds between expiry sweeps; a notice is still sent at most once a day per certificate. */
        @WithDefault("3600")
        long expirySweepSeconds();

        /**
         * The prefix of certificate tags that each name a user of the certificate, for a service that Floci does not
         * emulate, or a stand-in for one: DescribeCertificate lists the value of such a tag under {@code InUseBy},
         * DeleteCertificate refuses while there is one, and no operation lists the tag itself. Policies see it as any
         * other tag of the certificate. AWS has no such tags, so unset (the default) gives none a meaning.
         * Env var: FLOCI_SERVICES_ACM_IN_USE_BY_TAG_PREFIX
         */
        Optional<String> inUseByTagPrefix();
    }

    interface CloudHsmV2ServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface OrganizationsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean scpEnforcementEnabled();

        Optional<String> managementAccountEmail();

        /**
         * Days a closed account stays in its organization before it is permanently closed and its resources are
         * deleted: the post-closure period, 90 days on AWS. {@code 0} ends it at the next sweep.
         */
        @WithDefault("90")
        int postClosurePeriodDays();
    }

    interface AthenaServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();
    }

    interface DuckConfig {
        /** When set, Floci uses this URL and skips floci-duck container management. */
        Optional<String> url();

        @WithDefault("floci/floci-duck:1.2.0@sha256:d29c8a177433cbac3168a331c73793092cfc919ead8819ab96abd8f3e5848232")
        String defaultImage();

        /**
         * The bearer token floci-duck requires ({@code Authorization: Bearer <token>}) on {@code /query} and
         * {@code /execute}: the managed container is started with it, and a floci-duck at {@link #url()} must be
         * started with it too. Unset, Floci mints one per process for the container it starts, which then requires it
         * all the same; a floci-duck at {@link #url()} is then sent none.
         * Printable ASCII with no whitespace (see {@code FlociDuckManager#token()}). The token travels over plain HTTP,
         * so a floci-duck at a remote {@link #url()} should sit behind TLS or on a trusted network.
         */
        Optional<String> token();
    }

    interface GlueServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** How long a job run stays RUNNING before it succeeds; 0 = a run succeeds as soon as it starts. */
        @WithDefault("0")
        int jobRunDurationSeconds();

        /** How long a crawl keeps the crawler RUNNING before it succeeds; 0 = a crawl finishes as soon as it starts. */
        @WithDefault("0")
        int crawlerRunDurationSeconds();

        /**
         * How a Spark ({@code glueetl}) job run executes: {@code immediate} follows Glue's state machine and runs no
         * script; {@code docker} runs the job's script in a container of {@link #image()}, which needs a Docker daemon
         * and about 7 GB of disk for the image.
         */
        @WithDefault("immediate")
        String runnerMode();

        /** The image a {@code docker} job run uses: AWS's image for running Glue 5.0 jobs locally. */
        @WithDefault("amazon/aws-glue-libs:5@sha256:a54bd25fb72c55a2f28d07656a3cda943a042f345cc25f4c2c170667be864f01")
        String image();

        Optional<String> dockerNetwork();
    }

    interface SesServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** SMTP server host for email relay. Empty = relay disabled (emails stored only). */
        Optional<String> smtpHost();

        /** SMTP server port. */
        @WithDefault("25")
        int smtpPort();

        /** SMTP authentication username. Empty = no authentication. */
        Optional<String> smtpUser();

        /** SMTP authentication password. */
        Optional<String> smtpPass();

        /** STARTTLS mode: DISABLED, OPTIONAL, or REQUIRED. */
        @WithDefault("DISABLED")
        String smtpStarttls();
    }

    interface OpenSearchServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, domains are simulated in-memory without real Docker containers. */
        @WithDefault("false")
        boolean mock();

        /**
         * Shape of the {@code Endpoint} a domain reports.
         * <ul>
         *   <li>{@code floci}: the address of the domain's container, or of its SigV4 front, {@code <host>:<port>},
         *       over plain HTTP.</li>
         *   <li>{@code aws}: the AWS form, {@code search-<name>-<id>.<region>.es.<dnsSuffix>}, with the DNS suffix of
         *       the region's partition. AWS serves it over HTTPS on port 443, and so does Floci where that name
         *       resolves to it.</li>
         * </ul>
         * Floci serves a domain at the AWS form's host on its own ports under either setting.
         *
         * Env var: FLOCI_SERVICES_OPENSEARCH_ENDPOINT_STRATEGY
         */
        @WithDefault("floci")
        EndpointStrategy endpointStrategy();

        enum EndpointStrategy {
            FLOCI,
            AWS
        }

        /**
         * Ids for the hosts of single domains, as {@code ACCOUNT/REGION/DOMAIN_NAME=ID} entries, for clients whose
         * configuration names the addresses AWS gave two accounts' domains of one name. A domain gets its id when it is
         * created.
         *
         * Env var: FLOCI_SERVICES_OPENSEARCH_DOMAIN_IDS
         */
        Optional<List<String>> domainIds();

        /**
         * Optional fixed image used for every domain regardless of the
         * requested {@code EngineVersion}. Useful for operators running a
         * private registry mirror or pinning a specific patch tag. When unset
         * (the common case), images resolve from
         * {@code OpenSearchVersions.imageFor(...)} per the requested version.
         */
        Optional<String> defaultImage();

        @WithDefault("9400")
        int proxyBasePort();

        @WithDefault("9499")
        int proxyMaxPort();

        @WithDefault("${floci.storage.persistent-path}/opensearch")
        String dataPath();

        /**
         * Optional data volume for the domain containers Floci spawns, replacing the
         * per-domain volume Floci derives by default. An absolute path is bind-mounted as
         * {@code <path>/<account-id>/<region>/<domain-name>}, nested under a {@code <namespace>} subdirectory
         * when a resource namespace is configured; any other value is a Docker volume
         * name and each domain gets its own {@code <name>-<namespace>-<account-id>-<region>-<domain-name>}
         * volume, without the namespace segment when none is configured. No two domains
         * and no two namespaced deployments sharing a Docker daemon ever share a data
         * directory. Storage named here is never removed on domain delete,
         * regardless of storage mode and prune policy: the operator named it, so its
         * lifecycle is theirs. A volume Floci creates when absent carries no Floci
         * label, so neither a floci-scoped volume prune nor a sweep of Floci-labelled
         * child resources, a testcontainers module reaping a run's labelled children,
         * removes it. When Floci itself runs in a container, an absolute path
         * resolves on the Docker daemon's host. Paths starting with / retain Linux path syntax
         * even when Floci runs on Windows. A temporary root container using the selected
         * image creates and prepares bind-directory ownership and owner write access there;
         * existing files are untouched, and preparation failure aborts domain startup.
         *
         * Env var: FLOCI_SERVICES_OPENSEARCH_DATA_VOLUME
         */
        Optional<String> dataVolume();

        @WithDefault("false")
        boolean keepRunningOnShutdown();

        /** Opt-in fine-grained access control for the domains that enable it. */
        FineGrainedAccessControlConfig fineGrainedAccessControl();

        interface FineGrainedAccessControlConfig {
            /**
             * When true, an OpenSearch domain created with {@code AdvancedSecurityOptions} enabled, with an internal
             * master user or an IAM master ARN, runs the OpenSearch Security plugin, which enforces its users, roles
             * and role mappings and serves their {@code _plugins/_security} APIs. Off by default: a domain container
             * runs with the plugin disabled, whatever its {@code AdvancedSecurityOptions} say. A domain created while
             * it was on keeps the plugin when it is turned off later, as AWS doesn't let fine-grained access control
             * be disabled.
             *
             * Env var: FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_ENABLED
             */
            @WithDefault("false")
            boolean enabled();

            /**
             * First port of the range the SigV4 fronts of fine-grained domains listen on, in Floci itself: a domain
             * created with fine-grained access control answers its {@code Endpoint} on one of them, where a request
             * signed for {@code es} reaches the Security plugin as the IAM identity that signed it.
             *
             * Env var: FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_BASE_PORT
             */
            @WithDefault("9500")
            int proxyBasePort();

            /**
             * Last port of the range the SigV4 fronts of fine-grained domains listen on.
             *
             * Env var: FLOCI_SERVICES_OPENSEARCH_FINE_GRAINED_ACCESS_CONTROL_PROXY_MAX_PORT
             */
            @WithDefault("9599")
            int proxyMaxPort();
        }
    }

    interface EcsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, tasks go straight to RUNNING without starting real Docker containers. */
        @WithDefault("false")
        boolean mock();

        /**
         * Publishes the AWS/ECS metrics CPUUtilization and MemoryUtilization of the services with running tasks, to
         * CloudWatch once a minute. A scaling policy on them changes the number of tasks then, as on AWS. When off,
         * nobody reads what the containers use.
         * Env: FLOCI_SERVICES_ECS_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Publish {@code awsvpc} task ports on the Docker host so local host processes can
         * reach them. Uses stable host ports unless {@code dynamic-awsvpc-host-ports} is enabled.
         */
        @WithDefault("false")
        boolean publishAwsvpcPortsToHost();

        /** Allocate a free host port per awsvpc task when host publishing is enabled. */
        @WithDefault("false")
        boolean dynamicAwsvpcHostPorts();

        /** Host interface for published awsvpc task ports, including firewall namespaces. */
        @WithDefault("127.0.0.1")
        String hostPortBindAddress();

        /**
         * Opt-in: the containers of an {@code awsvpc} task share one network namespace, held by a helper
         * container as the ECS agent's pause container holds it, so they reach each other on {@code localhost}
         * as on Fargate. Applies while security-group enforcement is off, which already gives a task one
         * namespace. Off by default: each container keeps a namespace and address of its own.
         */
        @WithDefault("false")
        boolean sharedTaskNetwork();

        Optional<String> dockerNetwork();

        /**
         * Additional Docker create flags applied to every ECS task container, with the grammar of
         * {@code floci.services.lambda.docker-flags} ({@code --dns}, {@code --add-host},
         * {@code -v}, {@code --env}, {@code --label}, ...). A {@code --dns} server replaces Floci's
         * embedded DNS. When set, task containers are not given Floci's SDK endpoint variables
         * ({@code AWS_ENDPOINT_URL}, {@code FLOCI_ENDPOINT}, {@code FLOCI_HOSTNAME}): they reach
         * AWS by its real names through the configured DNS, as on ECS.
         *
         * Env var: FLOCI_SERVICES_ECS_DOCKER_FLAGS
         */
        Optional<String> dockerFlags();

        /**
         * Additional existing Docker networks an ECS task container joins before it starts. The
         * primary network remains selected by docker-network or docker-flags. Not applied to
         * awsvpc tasks, whose containers share their task's network namespace.
         *
         * Env var: FLOCI_SERVICES_ECS_ADDITIONAL_DOCKER_NETWORKS (comma-separated)
         */
        Optional<List<String>> additionalDockerNetworks();

        /**
         * Extra /etc/hosts entries added to every ECS task container, as "hostname:ip" pairs; the
         * ip may be the literal "host-gateway", as in {@code docker run --add-host}. Unset by
         * default: like the ECS agent, Floci gives a task container only the {@code extraHosts}
         * its container definition declares. {@code host.docker.internal:host-gateway} restores
         * the entry Floci used to add to every task container on Linux. For an awsvpc task with
         * security-group enforcement the entries go on the task's network namespace.
         *
         * Env var: FLOCI_SERVICES_ECS_EXTRA_HOSTS (comma-separated)
         */
        Optional<List<String>> extraHosts();

        @WithDefault("512")
        int defaultMemoryMb();

        @WithDefault("256")
        int defaultCpuUnits();

        /**
         * Approved parent directories for task definition host volume bind mounts
         * (volumes[].host.sourcePath) and container devices (linuxParameters.devices[].hostPath).
         * A host path must resolve under one of these roots. Empty (the default) rejects every
         * host volume sourcePath and device hostPath unless
         * {@link #allowUnsafeHostVolumes()} is set, subject to the always-on traversal,
         * bare-root, and Docker socket blocks below.
         */
        Optional<List<String>> hostVolumeRoots();

        /**
         * When true, bypasses the {@link #hostVolumeRoots()} allowlist check for host volumes and devices,
         * allowing any absolute path. Traversal segments, the bare root "/", and the Docker
         * socket (or any ancestor directory that contains it) are still always rejected.
         */
        @WithDefault("false")
        boolean allowUnsafeHostVolumes();

        /** Allow ECS task definitions to launch Docker containers with host-level privilege. */
        @WithDefault("false")
        boolean allowPrivilegedContainers();

        /**
         * When true, Floci removes on startup, in Docker mode, every ECS container a previous run
         * of <em>this same</em> Floci left on the daemon (matched by the {@code io.floci.owner}
         * label), task-role credentials proxies included, before the service scheduler starts
         * replacement tasks. Turn it off when two Floci instances share a daemon with the same
         * port and no resource namespace, so one does not remove the other's containers.
         *
         * Env var: FLOCI_SERVICES_ECS_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();

        /**
         * Shortest health check grace period, in seconds, for every service with a load balancer. A
         * service whose {@code healthCheckGracePeriodSeconds} is shorter, or unset, waits this long
         * after a task started before it replaces the task because its load balancer health checks
         * fail. The API still reports the service's own value. For a busy host, where a container
         * can need minutes for a start that takes seconds on AWS. Zero, the default, leaves every
         * service its own grace period.
         *
         * Env var: FLOCI_SERVICES_ECS_MIN_HEALTH_CHECK_GRACE_PERIOD_SECONDS
         */
        @WithDefault("0")
        int minHealthCheckGracePeriodSeconds();

        /**
         * Longest time, in milliseconds, between two health checks of a task container until it is
         * healthy for the first time. As on ECS, Docker runs the first check only after one
         * {@code interval} of the container's {@code healthCheck}, 30 seconds by default, and a
         * container that depends on a {@code HEALTHY} one waits that long. The API still reports the
         * definition's own values, which hold from the first success or the end of the start period
         * on. Needs Docker 25 (API 1.44); older engines ignore it. Zero, the default, leaves every
         * container its own interval from the start.
         *
         * Env var: FLOCI_SERVICES_ECS_MAX_HEALTH_CHECK_START_INTERVAL_MILLIS
         */
        @WithDefault("0")
        long maxHealthCheckStartIntervalMillis();

        /**
         * Longest grace period, in seconds, between SIGTERM and SIGKILL for a task container when
         * Floci itself ends or its state is reset. A container whose {@code stopTimeout} is longer, or
         * unset and so 30 seconds, gets this one then. StopTask, deployments and scaling in keep the
         * container's own. For a Floci that has to end soon although containers of its tasks ignore
         * SIGTERM. Zero, the default, leaves every container its own grace period.
         *
         * Env var: FLOCI_SERVICES_ECS_MAX_SHUTDOWN_STOP_TIMEOUT_SECONDS
         */
        @WithDefault("0")
        int maxShutdownStopTimeoutSeconds();

        /**
         * How a task's container images are pulled when the task starts, with the values and
         * semantics of the ECS agent's {@code ECS_IMAGE_PULL_BEHAVIOR}. The default pulls on every
         * launch, so a tag moved in its registry (a rebuilt {@code :latest}) is what the next task
         * runs. Accepts {@code default}, {@code always}, {@code once} and {@code prefer-cached}.
         */
        @WithDefault("default")
        ImagePullPolicy imagePullBehavior();

        EcsTaskRoleCredentialsConfig taskRoleCredentials();
    }

    interface EcsTaskRoleCredentialsConfig {
        /**
         * Opt-in: vends real task-role credentials over the AWS container-credentials wire
         * contract. Off by default: reaching it from a task container needs a user-defined Docker
         * network that both the task and the credentials proxy join, so the default bridge is not
         * enough. Set {@code floci.services.ecs.docker-network} alongside this.
         */
        @WithDefault("false")
        boolean enabled();

        /**
         * Credential lifetime. AWS documents six hours as the default for task-role credentials,
         * rotated by the agent well before expiry; kept configurable for tests that want a short
         * TTL without waiting on the real one.
         */
        @WithDefault("21600")
        long ttlSeconds();

        /**
         * Port on the Floci host serving the credentials endpoint itself. Not the address a task
         * container talks to: real ECS SDKs hardcode 169.254.170.2, which nothing in Floci's own
         * process can bind without also owning that address on the task's Docker network. A small
         * proxy container holds that address on each task network and forwards to this port, the
         * same way Lambda and ECS containers already reach Floci's other endpoints over
         * {@code host.docker.internal}.
         */
        @WithDefault("51679")
        int port();

        /**
         * Port on the Floci host that the proxies connect to. It serves what {@link #port()} does, and version 2 of the
         * task metadata endpoint, which knows a task by its address alone: each connection begins with a PROXY preface
         * that names it. Where a proxy cannot reach this port, it connects to the other one, without version 2.
         * Env var: FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_PROXIED_PORT
         */
        @WithDefault("51680")
        int proxiedPort();

        /**
         * The one address the credentials server listens on. Unset, it listens only where the
         * per-network proxies forward to: on every address inside a container whose API listens on a
         * wildcard, as in the Docker images, whose port Floci publishes nowhere, since the proxies reach
         * Floci at its address on each Docker network it is on; and otherwise on loopback, the {@code docker0} bridge address that
         * {@code host.docker.internal} points at, Floci's own Docker network addresses when it runs
         * in a container, opened as it joins those networks, and the Docker host override when that is an
         * address of this host, never on every address. The server has no authentication of
         * its own, so an address outside loopback needs
         * {@code floci.security.allow-unsafe-network-exposure}.
         * Env var: FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST
         */
        Optional<String> host();

        /**
         * Image for the per-network credentials proxy, reusing the same minimal helper image as
         * security-group enforcement: it already carries {@code socat}, and one more single-purpose
         * use of an image Floci already builds and pulls is simpler than shipping a second one.
         */
        @WithDefault("floci/network-helper:local")
        String proxyImage();
    }

    interface ResourceGroupsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ResourceGroupsTaggingServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BedrockServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BedrockRuntimeServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Converse/InvokeModel backend: "stub" (default, hardcoded response, no
         * external calls), "proxy" (forwards Converse to an OpenAI-compatible
         * /chat/completions endpoint; see {@link BedrockProxyConfig}) or "cli"
         * (runs a configured local command per Converse request; see
         * {@link BedrockCliConfig}).
         */
        @WithDefault("stub")
        String backend();

        /**
         * Optional ordered list of model-prefix to backend routes. First matching prefix wins;
         * unmatched model IDs fall back to {@link #backend()}.
         */
        @WithDefault("")
        List<BedrockBackendRouteConfig> backendRoutes();

        BedrockProxyConfig proxy();

        BedrockCliConfig cli();

        BedrockGuardrailsConfig guardrails();
    }

    interface BedrockBackendRouteConfig {
        /** Non-blank literal prefix matched against the incoming Bedrock model ID. */
        Optional<String> modelPrefix();

        /** Target backend for matching model IDs: {@code stub}, {@code proxy}, or {@code cli}. */
        Optional<String> backend();
    }

    interface BedrockGuardrailsConfig {
        /** Applies a Converse request's {@code guardrailConfig} and an InvokeModel request's guardrail headers. */
        @WithDefault("false")
        boolean enabled();

        /**
         * {@code none} (default) or {@code cli}: with {@code cli}, a model run through the cli command reads the text
         * for the policies no pattern can check. Not {@code off}, which YAML 1.1 reads as a boolean.
         */
        @WithDefault("none")
        String semanticChecks();

        /** The model id the cli command is asked to classify with. Required, and not an ARN, when {@code cli}. */
        Optional<String> semanticChecksModelId();
    }

    interface BedrockCliConfig {
        /**
         * Executable run once per Converse request when backend=cli: an absolute path, or a
         * name found on Floci's PATH. Run directly, never through a shell. Required when
         * backend=cli.
         */
        Optional<String> command();

        /** Arguments passed to the command, in order. */
        Optional<List<String>> args();

        /**
         * How long one request may run, from starting the command to its last event, before
         * Floci stops the command and fails the request with ModelTimeoutException.
         */
        @WithDefault("300")
        int requestTimeoutSeconds();

        /**
         * How many commands may run at once. Further requests wait in arrival order, and the wait
         * counts toward request-timeout-seconds.
         */
        @WithDefault("4")
        int maxConcurrency();
    }

    interface BedrockProxyConfig {
        /**
         * Base URL of the OpenAI-compatible backend (Ollama, OpenRouter, LiteLLM,
         * vLLM), e.g. "http://localhost:11434/v1". Required when backend=proxy;
         * requests are POSTed to "{url}/chat/completions".
         */
        Optional<String> url();

        /** Sent as "Authorization: Bearer {apiKey}" when present. */
        Optional<String> apiKey();

        /**
         * Fallback OpenAI-side model id used when no explicit mapping matches
         * and passthrough is disabled.
         */
        Optional<String> defaultModel();

        /**
         * Comma-separated {@code bedrockModelId=openaiModelId} pairs, e.g.
         * {@code "anthropic.claude-3-sonnet-20240229-v1:0=claude-3-sonnet"}.
         * A delimited string rather than a native Map config property: Bedrock
         * model ids contain '.' and ':', which collide with SmallRye's per-key
         * env-var naming convention for maps.
         */
        Optional<String> modelMapping();

        /**
         * When true, and no explicit mapping matches, forward the raw Bedrock
         * model id as-is instead of requiring a mapping or defaultModel.
         */
        @WithDefault("false")
        boolean passthrough();

        /**
         * How long to wait for the backend to finish generating a response before
         * failing the request with ModelTimeoutException. Larger models on
         * CPU-backed backends (e.g. Ollama) may need more than the default.
         */
        @WithDefault("60")
        int requestTimeoutSeconds();

        /**
         * How long to collect an upstream error response body before returning the
         * known model error without its details. Bounds a backend that sends an error
         * status and then stalls, since the request timeout stops at the headers.
         */
        @WithDefault("1000")
        int errorBodyTimeoutMillis();
    }

    interface TextractServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ComprehendServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface RekognitionServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface TranslateServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface PricingServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Filesystem directory overriding the bundled pricing snapshot. When set, files at
         * {@code <path>/services.json}, {@code <path>/products/<service>/<region>.json},
         * {@code <path>/attribute-values/<service>/<attribute>.json}, and
         * {@code <path>/price-lists/<service>.json} are read in preference to the classpath copy.
         */
        Optional<String> snapshotPath();

        /**
         * Reads {@code GetProducts} from AWS's public price list files instead of the snapshot. Each file a request
         * needs is downloaded once into {@code <persistent-path>/pricing}, and again when AWS publishes a new version.
         */
        @WithDefault("false")
        boolean awsPriceList();

        /** The offer index of AWS's price list files, which names every file {@link #awsPriceList()} reads. */
        @WithDefault("https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/index.json") // partition-literal: configurable; the address AWS documents for its price list files
        String awsPriceListUrl();
    }

    interface TranscribeServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CostExplorerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Synthetic monthly USD credit applied as a {@code Credit} {@code RECORD_TYPE}
         * row in {@code GetCostAndUsage} responses. The emitted credit is capped at
         * the synthesized monthly usage so net cost never goes below zero.
         * Defaults to zero (no credit emitted).
         */
        @WithDefault("0.0")
        double creditUsdMonthly();
    }

    interface CurServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Controls when CUR Parquet artifacts are emitted:
         * <ul>
         *   <li>{@code synchronous} — emit on report definition mutations (default; suits tests)</li>
         *   <li>{@code daily} — emit once per 24h via the CUR-owned scheduled executor</li>
         *   <li>{@code off} — management plane only, no Parquet emission</li>
         * </ul>
         */
        @WithDefault("synchronous")
        String emitMode();

        /**
         * S3 bucket used to stage NDJSON row payloads before DuckDB writes the
         * final Parquet artifact. Created on first use if it doesn't exist.
         */
        @WithDefault("floci-cur-staging")
        String stagingBucket();
    }

    interface CloudFrontServiceConfig {
        /** Image used for a fresh, isolated Node process on each TestFunction call. */
        @WithDefault("node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400")
        String functionRuntimeImage();

        @WithDefault("true")
        boolean enabled();

        /**
         * Suffix of generated distribution domain names, in every partition when set. Unset, the
         * suffix follows the request's partition ({@code CloudFrontEdgeDomain#domainSuffix}).
         */
        Optional<String> domainSuffix();

        /**
         * Exact custom-origin hostnames allowed to resolve to private or otherwise non-routable
         * addresses. Empty by default to match CloudFront's public custom-origin boundary.
         */
        Optional<List<String>> allowedPrivateOriginHosts();
    }

    interface AppSyncServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Local issuer and key pins. Env: FLOCI_SERVICES_APPSYNC_TRUSTED_COGNITO_POOLS_FILE */
        Optional<String> trustedCognitoPoolsFile();

        /** Worker threads for async schema creation. Env: FLOCI_SERVICES_APPSYNC_SCHEMA_WORKER_THREADS */
        @WithDefault("4")
        int schemaWorkerThreads();

        /** Seconds to wait for in-flight schema workers on shutdown. Env: FLOCI_SERVICES_APPSYNC_SCHEMA_WORKER_SHUTDOWN_TIMEOUT_SECONDS */
        @WithDefault("30")
        int schemaWorkerShutdownTimeoutSeconds();

        /** Maximum #foreach loop iterations allowed in a single VTL resolver template render, as a
         *  hard backstop against runaway loops. Env: FLOCI_SERVICES_APPSYNC_VTL_MAX_LOOPS */
        @WithDefault("10000")
        int vtlMaxLoops();

        /** Maximum rendered output size, in characters, for a single VTL resolver template render.
         *  Env: FLOCI_SERVICES_APPSYNC_VTL_MAX_OUTPUT_CHARS */
        @WithDefault("1048576")
        int vtlMaxOutputChars();

        /** Wall-clock execution budget, in milliseconds, for a single VTL resolver template render.
         *  Env: FLOCI_SERVICES_APPSYNC_VTL_TIMEOUT_MILLIS */
        @WithDefault("5000")
        long vtlTimeoutMillis();

        /** When set, Floci uses this URL and skips GraphQL sidecar container management. */
        Optional<String> graphqlUrl();

        @WithDefault("floci/floci-sidecar-graphql:0.2.1@sha256:9c6be4d28efe3bcbaebafdde785bf806a5c6673b186c7fbdad5c60ba12521867")
        String graphqlImage();

        /**
         * Docker network for the managed GraphQL sidecar. Empty: AppSync's own backend network, which Floci makes and
         * only the sidecar and Floci join; a network named here must not be one workloads are on. With Floci in a
         * container, the sidecar calls Floci back on the backend network only when Floci's API listens on every
         * address; otherwise set this, or {@link #graphqlUrl()}.
         */
        Optional<String> graphqlDockerNetwork();

        JsRuntimeConfig jsRuntime();
    }

    /**
     * The Node sidecar that evaluates {@code APPSYNC_JS} resolver code.
     *
     * <p>A sidecar rather than an embedded engine because Floci's published image is a Mandrel
     * native executable, and Mandrel carries no Truffle languages: there is no in-process
     * JavaScript to embed. Running real Node also means a resolver bundle executes as written,
     * ES modules included, instead of through a rewrite that only approximates AppSync.
     *
     * <p>Started lazily, on the first resolver that needs it, so an API with no JS resolvers, or
     * a Floci with no Docker, costs nothing.
     */
    interface JsRuntimeConfig {
        /**
         * Env: {@code FLOCI_SERVICES_APPSYNC_JS_RUNTIME_ENABLED}. Turned off, a JS resolver fails
         * with an explanatory error instead of silently resolving to null.
         */
        @WithDefault("true")
        boolean enabled();

        /**
         * When set, Floci evaluates resolver code against this already-running server and skips
         * container management entirely. Same contract as {@code floci.services.duck.url}: useful
         * for running the sidecar by hand while working on it, and for an environment with no
         * Docker socket to reach.
         * Env: {@code FLOCI_SERVICES_APPSYNC_JS_RUNTIME_URL}
         */
        Optional<String> url();

        /** Env: {@code FLOCI_SERVICES_APPSYNC_JS_RUNTIME_IMAGE} */
        @WithDefault("node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400")
        String image();

        /** Env: {@code FLOCI_SERVICES_APPSYNC_JS_RUNTIME_CONTAINER_NAME} */
        @WithDefault("appsync-js-runtime")
        String containerName();

        /** Host port to publish, or 0 to let Docker choose one. */
        @WithDefault("0")
        int port();

        /** Seconds to wait for the sidecar to answer its health probe. */
        @WithDefault("60")
        int startTimeoutSeconds();

        /** Seconds a single resolver evaluation may take. */
        @WithDefault("30")
        int evaluationTimeoutSeconds();

        /**
         * Rejects resolver code that uses JavaScript the APPSYNC_JS runtime does not have, before
         * evaluating it. Env: {@code FLOCI_SERVICES_APPSYNC_JS_RUNTIME_ENFORCE_APPSYNC_SUBSET}
         *
         * <p>On by default, because the sidecar is real Node and would otherwise accept async
         * functions, promises, classes, try/catch, while loops and Node builtin imports, none of
         * which AWS accepts. Running code locally that cannot deploy is the one failure an emulator
         * must not have. Turn it off only if Floci rejects something AWS accepts, and please report
         * it.
         */
        @WithDefault("true")
        boolean enforceAppsyncSubset();

        /**
         * Keeps the sidecar running when Floci stops, so the next start reuses it and skips the
         * Node boot. Off by default: a stopped Floci leaving containers behind is surprising.
         */
        @WithDefault("false")
        boolean keepRunningOnShutdown();

        Optional<String> dockerNetwork();
    }

    interface OamServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Accept a link to a sink of another account that Floci does not hold, such as the central monitoring
         * account's in the template of a source account. AWS refuses a link to a sink that is not there or whose
         * policy does not admit the source account. Floci cannot tell for a sink it does not hold, so it refuses one
         * unless this is on, which records the link. Nothing is shared through it either way.
         *
         * Env var: FLOCI_SERVICES_OAM_ACCEPT_EXTERNAL_SINK_ARNS
         */
        @WithDefault("false")
        boolean acceptExternalSinkArns();
    }

    interface BcmPricingCalculatorServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface TimestreamInfluxDbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, DB instances and clusters reach AVAILABLE without a backing InfluxDB container. */
        @WithDefault("false")
        boolean mock();

        /** InfluxDB 2.x image backing DB instances. Env: FLOCI_SERVICES_TIMESTREAM_INFLUXDB_DEFAULT_IMAGE */
        @WithDefault("influxdb:2.7@sha256:b8d940ca9376f85118260f5b6bd236b8a00b1749c3350c5578d4cde8e27f31f2")
        String defaultImage();

        /** Lowest host port the InfluxDB HTTP listener (container port 8086) is published on. */
        @WithDefault("8086")
        int hostPortBase();

        /** Highest host port the InfluxDB HTTP listener is published on. */
        @WithDefault("8185")
        int hostPortMax();

        /** Seconds to wait for a started InfluxDB container to answer its health check. */
        @WithDefault("120")
        int readinessTimeoutSeconds();

        /** Docker network to attach InfluxDB containers to. Empty uses the default network. */
        Optional<String> dockerNetwork();
    }

    interface BcmDataExportsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Same semantics as {@code floci.services.cur.emit-mode} but applied to
         * BCM Data Exports {@code Export} records.
         */
        @WithDefault("synchronous")
        String emitMode();
    }

    /**
     * The web console Floci runs as a sidecar. Any console implementing the Floci console
     * contract works with no configuration beyond {@link #image()}; these keys exist to run one
     * that deviates from it. See {@code docs/ui/console-contract.md}.
     *
     * <p>Every contract key is optional on purpose. "Unset" is what lets Floci fall back to the
     * image's own {@code io.floci.console.*} labels, then to a built-in profile, then to the
     * contract defaults, so a value here is only ever needed for a console that describes itself
     * neither way.
     */
    interface UiServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("floci/floci-ui:0.12.0@sha256:43afa6d3b51a87834afc515d96aebaa7f8ac145698d0c0224351d7a68b7cb43d")
        String image();

        @WithDefault("floci-ui")
        String containerName();

        /** Single fixed host port the UI is published on (single-instance service). */
        @WithDefault("4500")
        int port();

        /**
         * Host interface {@link #port()} is published on.
         * Env: {@code FLOCI_SERVICES_UI_BIND_ADDRESS}
         *
         * <p>Unset by default, so the console is published where every container port Floci publishes is,
         * {@code floci.docker.published-port-bind-address}, which follows Floci's own listener: loopback
         * when Floci is reachable on loopback only. The console is unauthenticated and drives every
         * emulated service, so it must never be reachable where the API is not; set this to pin it to an
         * address of its own.
         *
         * <p>A blank value is a hard error rather than a silent fall back to the wildcard: an
         * operator who set the key meant to choose an address.
         */
        Optional<String> bindAddress();

        /**
         * Port the console listens on <em>inside</em> its container, published as {@link #port()}.
         * Env: {@code FLOCI_SERVICES_UI_INTERNAL_PORT}
         *
         * <p>Contract default 4500. The console is told the resolved value through {@code PORT},
         * so this only needs setting for a console with a fixed port of its own that does not
         * declare it as an {@code io.floci.console.port} label.
         */
        OptionalInt internalPort();

        /**
         * An <em>additional</em> environment variable the resolved Floci endpoint is repeated in.
         * Env: {@code FLOCI_SERVICES_UI_ENDPOINT_ENV}
         *
         * <p>Every console already receives the endpoint as {@code AWS_ENDPOINT_URL} (the contract's
         * canonical name) and as {@code FLOCI_ENDPOINT}, so this is only for a console that reads
         * neither. The endpoint's <em>value</em> cannot be set by hand in the containerized case: it
         * is Floci's own container IP, discovered at start time.
         */
        Optional<String> endpointEnv();

        /**
         * Extra environment entries for the console, each {@code KEY=VALUE}.
         * Env: {@code FLOCI_SERVICES_UI_EXTRA_ENV} (comma-separated; escape a literal comma as
         * {@code \,}).
         *
         * <p>Applied last, so an entry may also override one of the injected defaults.
         */
        Optional<List<String>> extraEnv();

        /**
         * Path the readiness probe requests on the console.
         * Env: {@code FLOCI_SERVICES_UI_STATUS_PATH}
         *
         * <p>Contract default {@code /api/health}.
         */
        Optional<String> statusPath();

        /**
         * JSON field in the health response that says whether the console can reach Floci, and the
         * values that mean it can and that it cannot.
         * Env: {@code FLOCI_SERVICES_UI_STATUS_READY_FIELD},
         * {@code FLOCI_SERVICES_UI_STATUS_READY_VALUE},
         * {@code FLOCI_SERVICES_UI_STATUS_UNAVAILABLE_VALUE}
         *
         * <p>Contract defaults {@code status}, {@code ok} and {@code unavailable}. Set the field to
         * {@code none} for a console whose health endpoint is a plain liveness check, which makes
         * any {@code 200} count as ready. An empty value cannot express that: an environment
         * variable set to nothing arrives as an absent property and would silently mean "use the
         * default field".
         */
        Optional<String> statusReadyField();

        Optional<String> statusReadyValue();

        Optional<String> statusUnavailableValue();

        @WithDefault("false")
        boolean keepRunningOnShutdown();

        Optional<String> dockerNetwork();

        /**
         * Overrides the Floci endpoint handed to the console, instead of deriving it from
         * the resolved Docker host and {@link EmulatorConfig#tls()}.
         * Env: {@code FLOCI_SERVICES_UI_ENDPOINT}
         *
         * <p>The derived value is {@code https://<floci-container-ip>:<port>} when TLS is on,
         * which a Node/Bun console's proxy rejects: Floci's self-signed certificate carries no
         * IP SAN for its own container IP, so verification fails with
         * {@code ERR_TLS_CERT_ALTNAME_INVALID} even when the CA is trusted. Floci's port does
         * HTTP/HTTPS protocol detection, so pointing the console at {@code http://<ip>:<port>}
         * reaches the same server over the private container network with TLS left enabled.
         *
         * <p>Must be an absolute {@code http://} or {@code https://} URL. A blank or malformed
         * value is a hard error rather than a silent fall back to the derived endpoint.
         */
        Optional<String> endpoint();

        /**
         * Disables TLS certificate verification in the console's HTTP client by injecting
         * {@code FLOCI_TLS_SKIP_VERIFY=1} (and {@code NODE_TLS_REJECT_UNAUTHORIZED=0} for a
         * Node/Bun console). Env: {@code FLOCI_SERVICES_UI_INSECURE_SKIP_TLS_VERIFY}
         *
         * <p>Trusting Floci's CA alone is not sufficient — it fixes the chain but not the missing
         * IP SAN — so this is the only trust knob that makes an {@code https://<container-ip>}
         * endpoint work. Scoped to the console's connection to Floci; it does not affect Floci's
         * own TLS. Prefer {@link #endpoint()} where an {@code http://} endpoint is acceptable.
         */
        @WithDefault("false")
        boolean insecureSkipTlsVerify();
    }

    /** Repository previews use the existing ECR repository store; hybrid durability remains asynchronous. */
    interface EcrServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Backing OCI registry image: the {@code registry:2} tag pinned to its multi-architecture index digest. */
        @WithDefault("registry:2@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373")
        String registryImage();

        /** Optional positive memory limit for the registry container. Env: FLOCI_SERVICES_ECR_REGISTRY_MEMORY_MB. */
        Optional<Integer> registryMemoryMb();

        /** Optional positive CPU quota in 1/1024 CPU units for the registry container. Env: FLOCI_SERVICES_ECR_REGISTRY_CPU_UNITS. */
        Optional<Integer> registryCpuUnits();

        @WithDefault("floci-ecr-registry")
        String registryContainerName();

        /**
         * A Docker volume for the registry's data in place of Floci's own. Floci never removes it, and takes over no
         * repository from it: one that is created has the images that the volume holds under its name. So Flocis that
         * each start with nothing, one after the other, need a push of the same images only once.
         * Env: FLOCI_SERVICES_ECR_REGISTRY_VOLUME.
         */
        Optional<String> registryVolume();

        /**
         * Lets {@code PutImage} take the manifest of an image that the Docker daemon has, although the repository lacks
         * its layers, so nobody has to send them. AWS answers {@code LayersNotFoundException} to that.
         * Env: FLOCI_SERVICES_ECR_ACCEPT_LOCAL_IMAGES.
         */
        @WithDefault("false")
        boolean acceptLocalImages();

        @WithDefault("5100")
        int registryBasePort();

        @WithDefault("5199")
        int registryMaxPort();

        @WithDefault("${floci.storage.persistent-path}/ecr")
        String dataPath();

        @WithDefault("false")
        boolean tlsEnabled();

        @WithDefault("true")
        boolean keepRunningOnShutdown();

        /** URI style for repositoryUri responses: "hostname" (default, *.dkr.ecr.<region>.localhost) or "path". */
        @WithDefault("hostname")
        String uriStyle();

        /** Advertise AWS registry hostnames over HTTPS/443; the caller supplies private DNS and trusted TLS routing. */
        @WithDefault("false")
        boolean nativeUri();

        /** Advertise TLS registry hostnames when Floci's global TLS listener is enabled. */
        @WithDefault("false")
        boolean tlsUri();

        /**
         * When true, an AWS-shaped ECR image URI that names an image already present on the Docker
         * daemon is used as-is instead of being rewritten to Floci's loopback registry.
         */
        @WithDefault("true")
        boolean preferLocalImages();

        Optional<String> dockerNetwork();

        /**
         * Run the background sweep that applies repository lifecycle policies, expiring the images their rules
         * select. When off, policies are checked and stored but nothing expires.
         * Env: FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_ENABLED
         */
        @WithDefault("true")
        boolean lifecycleSweepEnabled();

        /**
         * How often the lifecycle sweep runs, in seconds. ECR expires an image within 24 hours of it meeting a
         * rule, so the interval only bounds how late Floci is.
         * Env: FLOCI_SERVICES_ECR_LIFECYCLE_SWEEP_INTERVAL_SECONDS
         */
        @WithDefault("60")
        long lifecycleSweepIntervalSeconds();
    }

    interface LambdaServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Remove previous-run Docker Lambda containers at startup and retry incomplete cleanup
         * on cold starts. Disable when deployments share a daemon and the same owner identity.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();

        /**
         * Registry host (optionally with a path prefix) that Lambda runtime images are pulled
         * from, e.g. {@code public.ecr.aws} produces {@code public.ecr.aws/lambda/python:3.12}.
         * Point it at a private mirror to avoid depending on ECR Public.
         *
         * <p>Moved here from the {@code floci} root in 2.x. The former flat key
         * {@code floci.ecr-base-uri} (env {@code FLOCI_ECR_BASE_URI}) still works
         * (see {@link AwsIdentity}), but is deprecated.
         */
        @WithDefault("public.ecr.aws") // partition-literal: configurable; ECR Public exists only in the commercial partition
        String ecrBaseUri();

        /** Full image references keyed by runtime, or runtime.os.arch for a selected Docker platform. */
        Map<String, String> runtimeImages();

        @WithDefault("128")
        int defaultMemoryMb();

        @WithDefault("3")
        int defaultTimeoutSeconds();

        /**
         * Run the background sweep that fires durable execution timers. These are waits, step
         * retries, execution timeouts and retention expiry. When off, timers are recorded but never fire.
         */
        @WithDefault("true")
        boolean durableSweepEnabled();

        /** How often the durable sweep runs. Waits are whole seconds, so 1s bounds their lateness. */
        @WithDefault("1")
        long durableSweepIntervalSeconds();

        /**
         * Runtime API port pool. One port is held for the lifetime of each running Lambda
         * container, so this range is a hard ceiling on concurrent Lambda executions.
         *
         * <p>The former 9200-9299 default was exactly 100 ports, which cannot run a
         * multi-account landing zone — LZA's LoggingStack fans out ~8 custom-resource Lambdas
         * per account, so a 14-account org needs ~112 at once. Exhaustion did not read as a
         * capacity limit either: the custom resource reported FAILED and CloudFormation rolled
         * the stack back, so it surfaced as an unrelated CFN error (issue #2206).
         *
         * <p>12000-12499 rather than a widened 9200 range: 9200 is OpenSearch, 9092 Kafka,
         * 9644 the Redpanda admin port and 9400-9499 the ECS proxy pool. Those are
         * sibling-container-internal so they would not truly collide, but a pool this wide
         * stops being obvious about what it covers. 12000-12499 touches nothing.
         */
        @WithDefault("12000")
        int runtimeApiBasePort();

        @WithDefault("12499")
        int runtimeApiMaxPort();

        /**
         * The one local address for Runtime API listeners. Containers must be able to reach it. Unset, the listeners
         * follow Floci's API: every address when {@code quarkus.http.host} is a wildcard, as in the Docker images,
         * and otherwise loopback, the API's host and the {@code docker0} bridge address, where Lambda containers
         * reach {@code host.docker.internal}. An address outside loopback needs
         * {@code floci.security.allow-unsafe-network-exposure}.
         * Env var: FLOCI_SERVICES_LAMBDA_RUNTIME_API_BIND_HOST
         */
        Optional<String> runtimeApiBindHost();

        @WithDefault("./data/lambda-code")
        String codePath();

        /**
         * A directory in which unpacked packages stay by their digest, also when no function has them any more. With a
         * Docker volume of its own there, the next Floci that starts with it unpacks none of them again. Functions mount
         * them read-only from there, which takes no copy.
         * Env var: FLOCI_SERVICES_LAMBDA_PACKAGES_PATH
         */
        Optional<String> packagesPath();

        /**
         * Maximum number of entries accepted in a Lambda ZIP archive.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_ZIP_MAX_ENTRIES
         */
        @WithDefault("100000")
        int zipMaxEntries();

        @WithDefault("1000")
        long pollIntervalMs();

        /**
         * Publish the AWS/Lambda function metrics of the functions that ran, and the event source mapping metrics of
         * the mappings that set {@code MetricsConfig.Metrics} to {@code EventCount}, to CloudWatch once a minute.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Seconds before the first retry of a failed asynchronous invocation. Retry n waits n times
         * this, so the default of 60 matches AWS: one minute, then two. Zero retries back to back.
         */
        @WithDefault("60")
        int asyncRetryDelaySeconds();

        @WithDefault("false")
        boolean ephemeral();

        /**
         * When true, Docker Lambda containers use the platform declared by the function's
         * Architectures value. Disabled by default because foreign-platform containers require
         * host support such as binfmt_misc or QEMU.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_HONOUR_ARCHITECTURES
         */
        @WithDefault("false")
        boolean honourArchitectures();

        /**
         * Runtimes, such as {@code java21}, whose functions run on the Docker host's own architecture although
         * {@code honour-architectures} is on. Code for a virtual machine or an interpreter runs on any processor, and
         * an emulated one starts it many times slower. The function's configuration keeps its Architectures.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_HOST_ARCHITECTURE_RUNTIMES
         */
        Optional<List<String>> hostArchitectureRuntimes();

        @WithDefault("300")
        int containerIdleTimeoutSeconds();

        /**
         * Seconds a newly started runtime has to finish its init and request its first invocation,
         * matching the 10 second Init phase AWS allows. A function whose Timeout is longer waits
         * that long instead, as AWS re-runs a slow init inside the invoke. The function's Timeout
         * itself starts when the invocation is dispatched.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_INIT_TIMEOUT_SECONDS
         */
        @WithDefault("10")
        int initTimeoutSeconds();

        /**
         * One shutdown drain budget shared by provisioned and on-demand Lambda containers.
         * Values outside 1 through 300 seconds fail initialization.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_CONTAINER_DRAIN_TIMEOUT_SECONDS
         */
        @WithDefault("15")
        int containerDrainTimeoutSeconds();

        /**
         * Maximum idle (warm) containers kept per function. A container released when the
         * function already holds this many idle ones is stopped instead of pooled.
         *
         * <p>Unset derives {@code max(4, availableProcessors())}. Values below 1 are ignored
         * with a warning.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_PER_FUNCTION
         */
        Optional<Integer> warmPoolMaxPerFunction();

        /**
         * Maximum idle (warm) containers kept across all functions. Beyond it, the
         * least-recently-used idle containers of any function are stopped, so the container
         * that just ran (the most likely to run again) stays warm. While containers of any
         * service start, the stops wait up to 30 seconds, and up to a quarter more than this
         * number, 64 at most, can be there. The default, 128, keeps a stack of many functions from accumulating one warm
         * container per function touched. {@code 0} disables the bound; a negative value is ignored
         * with a warning and also leaves it unbounded. This bounds idle containers only, emulator-wide. Busy
         * containers are not counted: their ceiling is {@code region-concurrency-limit}, which
         * applies independently in each region, so peak container count is this cap and a quarter
         * of it, 64 at most, plus the in-flight invocations across every active region.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_WARM_POOL_MAX_TOTAL
         */
        @WithDefault("128")
        int warmPoolMaxTotal();

        /**
         * The most environments that start for the provisioned concurrency of a function, all of its versions
         * and aliases together. A configuration keeps the number it asks for: it becomes READY and reports
         * that number as allocated and available once the environments within the limit are initialized. Calls
         * that find none of them free start an environment, as calls beyond the provisioned number do. With
         * {@code 0} none starts, so an error of the function's initialization shows with its first call.
         *
         * <p>Unset starts as many as each configuration asks for. A negative value is ignored with a warning.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_MAX_PROVISIONED_ENVIRONMENTS
         */
        OptionalInt maxProvisionedEnvironments();

        /**
         * Whether the environments of provisioned concurrency start in the background. A configuration is READY then
         * as soon as it is put, with the number it asks for, so no stack waits for its environments. They start behind
         * the container launches of all services, and a call that comes earlier starts an environment as any other
         * does. One that cannot start or initialize is
         * logged and not started again; the configuration stays READY.
         *
         * <p>The environment that a SnapStart function gets when a version of it is published starts in the same way,
         * and the version is Active at once.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_PROVISIONED_CONCURRENCY_IN_BACKGROUND
         */
        @WithDefault("false")
        boolean provisionedConcurrencyInBackground();

        /**
         * Functions whose environments start as soon as they are deployed, ahead of their calls, so
         * that the first call meets no cold start. Each entry is {@code NAME[:QUALIFIER][=COUNT]}:
         * the function, with the version or alias if its calls name one, and how many environments
         * wait for calls, 1 by default. {@code *} stands for any part of a name. The first entry
         * that matches counts. They start in the background, after the environments that calls wait
         * for, and stay until their first call. When more wait than start at once, those of an
         * earlier entry go first. Unset starts none.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_PRE_INITIALIZED_FUNCTIONS (comma-separated)
         */
        Optional<List<String>> preInitializedFunctions();

        /** Docker network to attach Lambda containers to. Empty = default bridge. */
        Optional<String> dockerNetwork();

        /**
         * Additional existing Docker networks joined before a Lambda container starts.
         * The primary network remains selected by docker-network or docker-flags.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_ADDITIONAL_DOCKER_NETWORKS (comma-separated)
         */
        Optional<List<String>> additionalDockerNetworks();

        /** Additional Docker create flags applied to every Lambda execution container. */
        Optional<String> dockerFlags();

        /** Apply a CPU quota proportional to the Lambda function's configured memory. */
        @WithDefault("false")
        boolean scaleCpuWithMemory();

        /**
         * Optional command executed inside each new Lambda container before it can receive invocations.
         * Exit zero admits the container; nonzero retries within container-readiness-timeout-seconds.
         * Arguments use Docker flag quoting rules; no shell is implicitly invoked.
         */
        Optional<String> containerReadinessCommand();

        /** Overall budget for the optional container readiness command, in seconds. */
        @WithDefault("60")
        int containerReadinessTimeoutSeconds();

        /**
         * Base name prefix for the containers and code volumes Lambda spawns, replacing the
         * default {@code floci} (e.g. prefix {@code acme} names containers
         * {@code acme-<function>-<id>} and code volumes {@code acme-code-<hash>}).
         * Must be a valid Docker name segment ({@code [A-Za-z0-9][A-Za-z0-9_.-]*}); invalid
         * values are ignored with a warning. Unset or blank falls back to {@code floci}.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_CONTAINER_NAME_PREFIX
         */
        Optional<String> containerNamePrefix();

        /**
         * Maximum concurrent first-time code-volume populates. Populating streams a large
         * function's unpacked code into a helper container, so a burst of them can overwhelm
         * the Docker daemon; this caps how many run at once.
         *
         * <p>Unset derives {@code max(2, availableProcessors() / 2)}. That derivation reads the
         * JVM's view of the cgroup CPU quota, so a CPU-constrained Floci container collapses the
         * cap to 2 and concurrent cold starts of distinct functions serialize into pairs. Set
         * this to decouple the cap from the CPU allocation. Values below 1 are ignored with a
         * warning rather than deadlocking every populate.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_CODE_VOLUME_POPULATE_CONCURRENCY
         */
        Optional<Integer> codeVolumePopulateConcurrency();

        /**
         * Extra /etc/hosts entries added to every Lambda container, as "hostname:ip" pairs.
         * The ip may be the literal "host-gateway" to map to the Docker host, mirroring
         * {@code docker run --add-host hostname:host-gateway}.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_EXTRA_HOSTS (comma-separated)
         */
        Optional<List<String>> extraHosts();

        /**
         * Accept a {@code Layers} ARN naming another account, recording it on the function
         * without mounting its content. Off by default, because it broadens what CreateFunction
         * and UpdateFunctionConfiguration accept beyond what AWS does.
         *
         * <p>On the live service a foreign-account layer resolves through its resource policy:
         * an AWS-managed public layer succeeds, and everything else is AccessDeniedException.
         * Floci implements no layer permissions, so it cannot tell those apart. The default
         * answers both the way AWS answers the second, which is the faithful choice for a
         * compatibility layer. Turn this on to attach public layers such as Powertools, the
         * AppConfig extension or a vendor-published layer, at the cost of also accepting an
         * ARN AWS would refuse. The content is never fetched either way, so a function whose
         * behaviour depends on the layer will not run correctly here.
         *
         * <p>A layer ARN outside the request's partition is rejected regardless: partitions
         * are isolated, so no resource policy can make one readable.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_ACCEPT_EXTERNAL_LAYER_ARNS
         */
        @WithDefault("false")
        boolean acceptExternalLayerArns();

        /**
         * Concurrent executions ceiling applied per region. AWS Lambda's
         * "account-level" concurrency is in fact a per-region quota (default 1000);
         * Floci mirrors that semantics and partitions counters by the region
         * segment of each function ARN.
         */
        @WithDefault("1000")
        int regionConcurrencyLimit();

        /**
         * Minimum unreserved concurrency that must remain after PutFunctionConcurrency,
         * matching AWS (100). Puts that would leave less than this are rejected.
         */
        @WithDefault("100")
        int unreservedConcurrencyMin();

        /**
         * Host path to bind-mount (read-only) into Lambda containers at /opt/aws-config.
         * When set, no AWS credential env vars are injected; instead
         * AWS_SHARED_CREDENTIALS_FILE and AWS_CONFIG_FILE are set to point at
         * the mounted files, ensuring SDK discovery works regardless of container HOME.
         * When absent, a function whose execution role exists in Floci receives temporary
         * credentials for that role. Functions with an unknown role retain the compatibility
         * fallback to Floci's own AWS credential environment or test/test/test.
         * Blank values are treated as absent.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_AWS_CONFIG_PATH
         */
        Optional<String> awsConfigPath();

        /**
         * Execution backend for Lambda environments: {@code docker} (default) runs each
         * environment as a Docker container, {@code kubernetes} runs it as a pod in the
         * cluster Floci is configured against (in-cluster config or local kubeconfig), and
         * {@code process} runs a {@code provided.*} function's bootstrap as a process on the
         * machine Floci runs on, for local development without Docker.
         *
         * Env var: FLOCI_SERVICES_LAMBDA_EXECUTOR
         */
        @WithDefault("docker")
        String executor();

        KubernetesExecutor kubernetes();

        interface KubernetesExecutor {
            /**
             * Namespace Lambda pods are created in. Multiple Floci instances must use
             * separate namespaces — orphaned pods are swept by label on startup.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_NAMESPACE
             */
            @WithDefault("default")
            String namespace();

            /**
             * Extra labels applied to Lambda pods, as {@code key=value} entries.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_LABELS (comma-separated)
             */
            Optional<List<String>> labels();

            /**
             * Node selector of Lambda pods, as {@code key=value} entries with label syntax.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_NODE_SELECTOR (comma-separated)
             */
            Optional<List<String>> nodeSelector();

            /**
             * Tolerations of Lambda pods, each written as the taint it tolerates in
             * {@code kubectl taint} syntax: {@code key=value:Effect} tolerates that taint
             * (operator {@code Equal}), {@code key:Effect} tolerates every value of the key
             * (operator {@code Exists}), and an entry without {@code :Effect} tolerates every
             * effect. Effects are {@code NoSchedule}, {@code PreferNoSchedule} and
             * {@code NoExecute}.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_TOLERATIONS (comma-separated)
             */
            Optional<List<String>> tolerations();

            /**
             * Host or IP that Lambda pods use to reach Floci (the Runtime API port range
             * and the main port). When unset, Floci auto-detects its own pod address if
             * running in-cluster; when running outside the cluster this must be set to an
             * address the cluster's pods can reach.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_FLOCI_ADDRESS
             */
            Optional<String> flociAddress();

            /**
             * Image for the init container that downloads and unpacks function code into
             * the pod. Must provide sh, wget and unzip.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_INIT_IMAGE
             */
            @WithDefault("busybox:1.36@sha256:73aaf090f3d85aa34ee199857f03fa3a95c8ede2ffd4cc2cdb5b94e566b11662")
            String initImage();

            /**
             * Seconds a Lambda pod the scheduler marks Unschedulable may stay that way before
             * its cold start is failed, so a cluster autoscaler has time to add a node. The
             * grace is measured from when this launcher first observes the Unschedulable
             * reason (the PodScheduled condition's lastTransitionTime records status
             * transitions only, so a SchedulingGated to Unschedulable flip keeps the older
             * timestamp), and {@code 0}, the default, keeps failing the cold start the
             * moment the pod is reported Unschedulable.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_KUBERNETES_UNSCHEDULABLE_GRACE_SECONDS
             */
            @WithDefault("0")
            int unschedulableGraceSeconds();
        }

        HotReload hotReload();

        interface HotReload {
            /**
             * When true, the magic bucket name {@code hot-reload} triggers a bind-mount of the
             * S3Key path (a Docker-host absolute path) into the Lambda container instead of
             * extracting a ZIP. Changes on disk are visible on the next invocation without
             * re-deploying. Disabled by default — when false, {@code hot-reload} is an
             * ordinary (non-existent) bucket and returns NoSuchBucket as usual.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ENABLED
             */
            @WithDefault("false")
            boolean enabled();

            /**
             * Allow-list of absolute directories, required when hot reload is enabled. The S3Key
             * supplied to a hot-reload CreateFunction/UpdateFunctionCode must be one of these
             * directories or inside one, compared after {@code .} and {@code ..} segments are
             * resolved, and a stored hot-reload function is checked again each time it starts.
             * Unset or empty = every hot-reload path is refused.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS
             */
            Optional<List<String>> allowedPaths();
        }

        ReactiveS3Sync reactiveS3Sync();

        interface ReactiveS3Sync {
            /**
             * When true, uploading a new object to the S3 bucket and key a function was deployed
             * from re-deploys that function's {@code $LATEST} and drains its warm containers. When
             * false, the object is only stored, as in AWS.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ENABLED
             */
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, the re-deploy runs in the background so the S3 upload returns at once;
             * the function reports {@code LastUpdateStatus=InProgress} until it finishes. When
             * false, the upload returns only after the function has been re-deployed.
             *
             * Env var: FLOCI_SERVICES_LAMBDA_REACTIVE_S3_SYNC_ASYNC
             */
            @WithDefault("false")
            boolean async();
        }
    }

    interface Ec2ServiceConfig {
        /** Optional PrivateLink membership file overriding the shared IAM memberships, read at startup. */
        Optional<String> servicePrincipalsFile();

        /**
         * Immutable deployment-owned peer dependencies for protected EC2 guests.
         * A JSON array of exact hostname, private IPv4 address and TCP port objects.
         * Env: {@code FLOCI_EC2_NATIVE_PEER_DEPENDENCIES}.
         */
        @WithDefault("[]")
        String nativePeerDependencies();

        /** Trusted network helper used to prepare IMDS before guest startup. */
        @WithDefault("floci/network-helper:local")
        String metadataHelperImage();

        /**
         * Docker AppArmor profile for systemd-v1 guests and their init helpers.
         * Unset uses unconfined because docker-default denies the required mounts.
         * A custom profile must already be loaded on the workload Docker host.
         */
        Optional<String> nativeInitApparmorProfile();

        /** Optional EC2 catalog file; includeDefaultImages in that file retains the bundled catalog. */
        Optional<String> imageCatalogPath();

        /** Optional EC2 catalog file merged over the catalog in effect, adding or replacing its entries. */
        Optional<String> imageCatalogOverlayPath();

        /** Optional JSON file of additional regional AWS-managed prefix lists. */
        Optional<String> managedPrefixListCatalogPath();

        /**
         * Explicit guest environment entries, each {@code KEY=VALUE}. Duplicate keys and
         * Floci-owned identity, credential, region, endpoint and IMDS settings are rejected.
         * Env: {@code FLOCI_SERVICES_EC2_EXTRA_ENV}, comma-separated; escape a comma as {@code \,}.
         */
        Optional<List<String>> extraEnv();

        /**
         * Guest process limits, each {@code name=soft[:hard]}; omitted hard equals soft and
         * {@code -1} means unlimited. Unset keeps Docker's defaults.
         * Env: {@code FLOCI_SERVICES_EC2_ULIMITS}, comma-separated.
         */
        Optional<List<String>> ulimits();

        /**
         * Docker privileged mode for guest containers. Security-group enforcement always
         * disables it. Network and volume helpers retain their own privilege settings.
         * Env: {@code FLOCI_SERVICES_EC2_PRIVILEGED}.
         */
        @WithDefault("true")
        boolean privileged();

        /**
         * Linux capabilities to drop from guest containers, in addition to mandatory
         * security-group restrictions. Set privileged=false for capability restrictions.
         * Env: {@code FLOCI_SERVICES_EC2_CAP_DROP}, comma-separated.
         */
        Optional<List<String>> capDrop();

        /**
         * Linux capabilities to add to guest containers, for images whose own startup grants
         * file capabilities (for example {@code setcap cap_syslog+ep}) outside Docker's default
         * set. Security-group enforcement still removes NET_ADMIN and NET_RAW from these. A
         * capability may not be both added and dropped. Set privileged=false for this to matter.
         * Env: {@code FLOCI_SERVICES_EC2_CAP_ADD}, comma-separated.
         */
        Optional<List<String>> capAdd();

        /**
         * Read-only bind mounts supplied by the deployment before the guest starts.
         * Sources are absolute Linux paths on the Docker daemon host, not the Floci process host.
         * Indexed environment entries use {@code FLOCI_SERVICES_EC2_READ_ONLY_BINDS_0__SOURCE}
         * and {@code FLOCI_SERVICES_EC2_READ_ONLY_BINDS_0__TARGET}.
         */
        @WithDefault("")
        List<GuestReadOnlyBind> readOnlyBinds();

        interface GuestReadOnlyBind {
            String source();
            String target();
        }

        @WithDefault("true")
        boolean enabled();

        /** Enables RunInstances and StartInstances checks against current running vCPU usage. */
        @WithDefault("false")
        boolean enforceVcpuQuotas();

        /**
         * Memory in MiB that instances leave free on the machine Floci runs on. A launch, a start or a Capacity
         * Reservation that would leave less is refused with {@code InsufficientInstanceCapacity}. 0 refuses none.
         */
        @WithDefault("0")
        int hostMemoryReserveMb();

        /**
         * What one instance is counted with for {@link #hostMemoryReserveMb}, in MiB. 0 means the memory of its
         * instance type, which is the most that it can take.
         */
        @WithDefault("0")
        int instanceMemoryMb();

        /**
         * How much sooner than others the kernel ends an instance's processes when the machine Floci runs on has no
         * memory left, as Docker's {@code --oom-score-adj}: up to 1000 sooner, down to -1000 later. 0 changes nothing.
         */
        @WithDefault("0")
        int instanceOomScoreAdj();

        /**
         * Run instance containers with Docker privilege when security groups are not enforced, and launch images
         * that boot systemd or a kubelet. Off by default: privileged guest code controls the Docker host.
         */
        @WithDefault("false")
        boolean allowPrivilegedInstances();

        /** Enforce the VPC rules-per-security-group quota on EC2 ingress and egress authorization. */
        @WithDefault("true")
        boolean enforceSecurityGroupRuleQuota();

        /**
         * When true, DescribeInstances and IMDS report each instance's CFN- and
         * subnet-allocated private IP (AWS-faithful) instead of the Docker
         * container's bridge IP (#1983). Default false keeps the bridge IP as the
         * reported private address, which lets instances reach each other at that
         * address on the shared Docker network. Routing/IMDS always use the
         * container bridge IP regardless of this flag; only the reported
         * PrivateIpAddress changes.
         */
        @WithDefault("false")
        boolean awsFaithfulPrivateIp();

        /** Add Docker devices for supported secondary interface attachments. Default preserves record-only attachment. */
        @WithDefault("false")
        boolean hotAttachNetworkInterfaces();

        /**
         * Give EC2 guests Floci's HTTPS endpoint (FLOCI_SERVICES_EC2_GUEST_TLS_ENDPOINT). When true and TLS is
         * enabled, a guest's {@code AWS_ENDPOINT_URL} names Floci over https, as a Lambda's does, and the
         * self-signed server certificate also covers this host's interface addresses, the address a guest with
         * its own resolver is given. Requests a guest sends then arrive with {@code aws:SecureTransport} true, as
         * an instance's requests to AWS do, so a bucket policy that denies insecure transport admits them. The
         * guest must trust Floci's CA: the bundle Floci copies in at {@code /etc/floci-ca-bundle.pem} does, a
         * bundle the guest's own environment names may not. When false (the default) guests keep the HTTP endpoint.
         */
        @WithDefault("false")
        boolean guestTlsEndpoint();

        /**
         * Carry IPv6 inside guest network namespaces (FLOCI_SERVICES_EC2_GUEST_IPV6). When true, an instance whose
         * primary interface holds an IPv6 address gets a namespace with IPv6 enabled, that address on its VPC
         * interface, the VPC's IPv6 block routed on that interface and a default route to the VPC router. When
         * false (the default), addresses are still assigned and reported, and no namespace changes.
         */
        @WithDefault("false")
        boolean guestIpv6();

        /**
         * When true, each running instance gets the routes of its subnet's route table whose target is an instance
         * or a network interface, programmed in its network namespace, at launch, when it starts again, and when
         * the table or the subnet's association changes.
         */
        @WithDefault("true")
        boolean vpcRouteProgramming();

        /**
         * Whether an EC2 instance's Docker container IP is routable from the machines that
         * consume Floci's API responses (Terraform, Terratest, your shell). When true,
         * DescribeInstances / DescribeAddresses report the container IP, so the address they
         * hand out accepts connections on the service's real port (22 for SSH, and every other
         * port the guest listens on) with no port mapping involved. When false, Floci keeps
         * reporting 127.0.0.1 and reachability depends on the published high host ports.
         *
         * Unset (the default) means auto-detect: Floci opens a throwaway TCP connection towards
         * the container network and treats a refusal as proof of a route. Set it explicitly when
         * the probe cannot speak for your clients — most notably when Floci itself runs as a
         * container, where the probe measures container-to-container reachability rather than
         * host-to-container.
         *
         * Env var: FLOCI_SERVICES_EC2_CONTAINER_IPS_ROUTABLE
         */
        Optional<Boolean> containerIpsRoutable();

        /**
         * When Floci itself runs as a container, report an instance's address on Floci's own
         * Docker network as its public IP, so clients on that network (an orchestrator, a worker
         * running Ansible) reach the guest's real ports there, as they would an AWS public IP.
         *
         * Env var: FLOCI_SERVICES_EC2_PUBLIC_IP_FROM_SERVICE_NETWORK
         */
        @WithDefault("false")
        boolean publicIpFromServiceNetwork();

        /**
         * When true, Floci removes on startup any EC2 instance container left on the Docker
         * daemon by a previous run of <em>this same</em> Floci (matched by the
         * {@code io.floci.owner} label) whose instance record did not survive the restart, or
         * came back already terminated. Stopped instances are never swept — their containers are
         * exactly what StartInstances revives.
         *
         * Env var: FLOCI_SERVICES_EC2_RECONCILE_CONTAINERS_ON_STARTUP
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();

        /** Port on the Floci host for the IMDS HTTP server (169.254.169.254 equivalent). */
        @WithDefault("9169")
        int imdsPort();

        /**
         * The one address the IMDS server listens on. Unset, it follows Floci's API: everywhere when
         * {@code quarkus.http.host} is a wildcard, otherwise that host plus only the addresses Floci's relays send
         * metadata requests to, which are the {@code docker0} bridge address when Floci runs natively (unless
         * {@code floci.dns.bridge-listener-enabled} is false) and, when Floci runs in a container, its address on
         * each Docker network it is on, opened and closed as it joins and leaves them. An address outside loopback
         * needs {@code floci.security.allow-unsafe-network-exposure}, as the API's does.
         * Env var: FLOCI_SERVICES_EC2_IMDS_HOST
         */
        Optional<String> imdsHost();

        /** Lowest host port in the range published for EC2 instance SSH (port 22). */
        @WithDefault("2200")
        int sshPortRangeStart();

        /** Highest host port in the range published for EC2 instance SSH (port 22). */
        @WithDefault("2299")
        int sshPortRangeEnd();

        /** Host interface for SSH published by either EC2 network helper. */
        @WithDefault("127.0.0.1")
        String sshHostBindAddress();

        /**
         * When true, no host port is allocated or published for an instance's SSH (port 22): neither network
         * helper binds one, and the instance reports no SSH host port. SSH and EC2 Instance Connect tunnels then
         * reach the guest at its private address only. Env: {@code FLOCI_SERVICES_EC2_DISABLE_SSH_HOST_PUBLISHING}
         */
        @WithDefault("false")
        boolean disableSshHostPublishing();

        /**
         * When true, a guest VM image's container (a catalog image with {@code guestVmMemoryOverheadMib}) is given the
         * Docker host's {@code /dev/kvm} and boots its guest with KVM on the host CPU's model; it refuses to boot rather
         * than fall back when the device is not usable. When false, the guest is emulated (TCG) with no device. Other
         * guests are never given the device. Env: {@code FLOCI_SERVICES_EC2_GUEST_VM_KVM}
         */
        @WithDefault("false")
        boolean guestVmKvm();

        /**
         * The numeric group id of {@code /dev/kvm} on the Docker host, which a guest VM container gets as a supplementary
         * group with {@code guest-vm-kvm}, so its non-root user opens the device whatever its mode. When unset, the group of
         * {@code /dev/kvm} as Floci sees it is used, if it sees one. Env: {@code FLOCI_SERVICES_EC2_GUEST_VM_KVM_GROUP}
         */
        Optional<String> guestVmKvmGroup();

        /**
         * Seconds a guest VM container is given to stop on StopInstances, RebootInstances and a root volume replacement
         * before Docker kills it: its launcher asks the guest to power down and waits up to 90 seconds for it, then up
         * to 20 more for its emulator and network to exit; an emulated (TCG) guest can need most of that. Floci's own
         * shutdown keeps its short stop. A value below 1 uses the default.
         * Env: {@code FLOCI_SERVICES_EC2_GUEST_VM_STOP_SECONDS}
         */
        @WithDefault("120")
        int guestVmStopSeconds();

        /**
         * Whether {@code POST /_floci/ec2/instances/ID/age} moves an instance's launch time back, for tests of programs
         * that wait until an instance is old enough. AWS has no such call.
         */
        @WithDefault("false")
        boolean instanceAgeForTests();

        /**
         * When true, TCP ports opened by an instance's security-group ingress rules are
         * published on the host via a socat sidecar container, both at launch and on later
         * authorize-security-group-ingress. With security-group enforcement on, only ports a rule
         * opens to every address (0.0.0.0/0 or ::/0) are. Set false to publish none.
         */
        @WithDefault("true")
        boolean publishSecurityGroupPorts();

        /** Lowest host port in the range allocated for published security-group app ports. */
        @WithDefault("30000")
        int appPortRangeStart();

        /** Highest host port in the range allocated for published security-group app ports. */
        @WithDefault("30999")
        int appPortRangeEnd();

        /**
         * Upper bound on app ports published per instance. Also bounds any single ingress
         * rule's port span: wider ranges (e.g. an allow-all 0-65535 rule) are skipped so a
         * single rule cannot spawn thousands of socat sidecars or exhaust the host-port range.
         */
        @WithDefault("20")
        int maxPublishedPortsPerInstance();

        /** Image used for the socat sidecar that forwards published security-group ports. */
        @WithDefault("alpine/socat:1.8.1.3@sha256:9377a8c05fe81402d2f68885eb417d485c02c1456b9ca6b8b60ce09064252908")
        String socatImage();

        /**
         * When true, EBS volumes are backed by real storage and attached as block devices
         * inside target containers. When false or unavailable, attachment remains metadata-only.
         */
        @WithDefault("true")
        boolean volumeBlockDevices();

        /**
         * Publishes the AWS/EBS metrics of every volume that is attached to a running instance, to CloudWatch once a minute.
         * Env: FLOCI_SERVICES_EC2_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /**
         * Image used for the helper container that manages volume loop devices and storage. Floci builds its own,
         * {@code floci/ec2-volume-helper:local}, from alpine with zstd, and the published images name their network
         * helper here, which has the same tools; an image without zstd keeps EBS snapshots without data.
         */
        @WithDefault("floci/ec2-volume-helper:local")
        String volumeHelperImage();

        /** When true, instances go straight to RUNNING without launching Docker containers. */
        @WithDefault("false")
        boolean mock();

        /**
         * The automatic public IPv4 address a mock instance gets when its launch asks for one.
         * Mock instances have no container to reach, so the default gives them none: an address
         * from a real AWS range would send a client that connects to it to someone else's host.
         * {@code documentation} draws addresses from 203.0.113.0/24, a range reserved for
         * documentation that routes nowhere; {@code fixed} gives every instance
         * {@link #mockPublicAddress()}, which an Elastic IP on its primary private address then
         * shows too. Elastic IPs are allocated from 203.0.113.0/24 whatever this says, and
         * instances with containers always report the container's reachable address.
         * {@code pool} allocates model identities from {@link #mockPublicAddressPool()};
         * the caller must provide their local routing.
         *
         * Env var: FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES
         */
        @WithDefault("none")
        MockPublicAddresses mockPublicAddresses();

        /**
         * The public IPv4 address of every mock instance due an automatic one when
         * {@link #mockPublicAddresses()} is {@code fixed}: an address the caller can reach, such
         * as this host's own. Unset means 127.0.0.1.
         *
         * Env var: FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS
         */
        Optional<String> mockPublicAddress();

        /**
         * Network-aligned IPv4 CIDR of at most 256 model identities, required when
         * {@link #mockPublicAddresses()} is {@code pool}. This does not allocate Internet
         * addresses or install routing: the caller owns delivery to each modeled instance.
         *
         * Env var: FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS_POOL
         */
        Optional<String> mockPublicAddressPool();

        enum MockPublicAddresses {
            /** No automatic public address. */
            NONE,
            /** An address from 203.0.113.0/24, distinct from other live instances while one is free. */
            DOCUMENTATION,
            /** The configured {@code mock-public-address}. */
            FIXED,
            /** Distinct identities from the configured pool, with caller-owned local delivery. */
            POOL
        }

        /**
         * When true, instance containers are bounded to the CPU and memory limits defined for
         * their instance type in the instance type catalog. When false, containers are launched
         * without CPU or memory limits.
         */
        @WithDefault("true")
        boolean instanceResourceLimits();

        /**
         * Whether, and how, this host lends its accelerators to the containers of GPU instance
         * types. How many GPUs each type has is shipped in {@code ec2/instance-type-gpus.yaml}.
         */
        GpuConfig gpu();

        /** Docker-network backing for VPCs and subnets. */
        VpcNetworksConfig vpcNetworks();
    }

    /**
     * Backs each VPC with a real Docker network so instances get private addresses drawn from
     * the CIDR the caller declared, and instances in different VPCs cannot route to each other.
     */
    interface VpcNetworksConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Preserve native IPv4 ranges in independent protected VPC namespaces, including
         * overlapping ranges. Requires Docker Engine 28+, native private IPs and security-group
         * enforcement, with non-internal Docker transport bridges.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES}.
         */
        @WithDefault("false")
        boolean isolateAddressSpaces();

        /**
         * Lets {@code AttachNetworkInterface} add a device to a running guest with shared VPC address spaces.
         * Off by default to preserve record-only attachments. Isolated address spaces use
         * {@link #hotAttachAcrossAddressSpaces()} instead.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED}.
         */
        @WithDefault("false")
        boolean hotAttachEnabled();

        /**
         * With {@link #isolateAddressSpaces}, lets {@code AttachNetworkInterface} plug an interface of another
         * VPC into a running instance's protected namespace (hot attach). The device gets the interface's own
         * native address, source-based return routing and the interface's own security groups, enforced on
         * that device only. Off by default: the attachment is then record-only, as without this setting.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES}.
         */
        @WithDefault("false")
        boolean hotAttachAcrossAddressSpaces();

        /**
         * With {@link #hotAttachAcrossAddressSpaces}, loads the IPv4 rules that the guest's own
         * {@code /etc/sysconfig/iptables} has for an attached interface, before traffic passes by its device. On EC2
         * the guest's {@code iptables} service loads them; a guest under security-group enforcement may not. The
         * file's {@code ethN} means the interface with device index N. Rules for the primary interface are not
         * loaded, and none is where the guest does not enable that service. An interface whose rules cannot be loaded
         * gets no device: AttachNetworkInterface's attachment ends then, and one of a launch or a start is record-only.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_GUEST_IPTABLES_FOR_ATTACHED}.
         */
        @WithDefault("false")
        boolean guestIptablesForAttached();

        /**
         * On Docker Desktop, publish the SSH host port of an instance placed on its own VPC network. Docker Desktop
         * publishes a port only for a container created on its default bridge, so the instance is then on that
         * bridge as well, where every container on it, instances of other VPCs included, can reach it. Off by
         * default: such an instance gets no SSH host port, and stays on its VPC network alone.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_DOCKER_DESKTOP_SSH_HOST_PUBLISHING}.
         */
        @WithDefault("false")
        boolean dockerDesktopSshHostPublishing();

        /**
         * Private range that substituted CIDRs are allocated from, used when a declared VPC CIDR
         * is absent, malformed, outside RFC 1918, or already claimed on the Docker daemon. Must
         * itself be RFC 1918. The default sits high in 10/8, away from both Docker's default
         * pools (172.17-172.31, 192.168) and the low 10.x ranges corporate VPNs favour.
         * With {@link #isolateAddressSpaces}, a VPC's bridge takes a /20 of it when Docker's default pools
         * have no range left, or offer the VPC's own.
         */
        @WithDefault("10.240.0.0/12")
        String fallbackPool();

        /** Prefix length of each block handed out of {@link #fallbackPool}. */
        @WithDefault("16")
        int fallbackPrefixLength();

        /**
         * When true, VPC networks left behind by a previous run of this same Floci instance are
         * removed at startup. Scoped by the emulator's resource namespace and API port, so
         * instances sharing a Docker daemon never reconcile each other's networks.
         */
        @WithDefault("true")
        boolean reconcileOnStartup();

        /** Docker network driver for VPC networks. */
        @WithDefault("bridge")
        String driver();

        /**
         * Create internal Docker VPC networks without external connectivity through that network.
         * Other guest attachments retain their own connectivity.
         * Env: {@code FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL}.
         */
        @WithDefault("false")
        boolean internal();
    }

    interface AppConfigServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Local rollout and bake duration multiplier, greater than zero and at most one. */
        @WithDefault("1.0")
        double deploymentTimeScale();

        /**
         * Accept an environment's monitor whose {@code AlarmArn} is not the ARN of a CloudWatch alarm, such as one of
         * another alarm system. Floci cannot read it, so it never stops a deployment. AWS refuses the deployment.
         * Env: FLOCI_SERVICES_APPCONFIG_ACCEPT_EXTERNAL_MONITORS
         */
        @WithDefault("false")
        boolean acceptExternalMonitors();
    }

    interface AppConfigDataServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface PipesServiceConfig {
        @WithDefault("true")
        boolean enabled();

        KafkaRestBridgeConfig kafkaRestBridge();
    }

    /**
     * The Karapace sidecar Pipes launches, on demand, to poll a Kafka source over REST instead of
     * embedding kafka-clients in Floci itself. One container is started per distinct target
     * {@code bootstrap.servers} (a self-managed cluster, or an MSK cluster's Redpanda backing), and
     * reused across pipes that share the same source.
     */
    interface KafkaRestBridgeConfig {
        @WithDefault("ghcr.io/aiven-open/karapace:6.2.4@sha256:005eda40272a09f34e60605ae40b1c205c0a5119164b8a090a51ad7f939f79f3")
        String defaultImage();

        @WithDefault("9500")
        int hostPortBase();

        @WithDefault("9599")
        int hostPortMax();
    }

    interface BedrockAgentCoreControlServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BedrockAgentCoreServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("{\"output\":\"yes\"}")
        String invokeResponse();

        @WithDefault("false")
        boolean validateRuntimeExists();

        /**
         * Prefix on the assistant reply InvokeHarness streams back. The reply echoes the caller's
         * last user message: there is no model, and echoing makes a chat UI visibly work while
         * keeping a request that failed to parse obvious.
         */
        @WithDefault("You said: ")
        String harnessEchoPrefix();

        /** Reply used when a request carries no user message, which is a legitimate call. */
        @WithDefault("No user message was supplied.")
        String harnessEmptyReply();
    }

    /** Classic (2012-06-01) Elastic Load Balancing — a separate API from {@link ElbV2ServiceConfig}. */
    interface ElbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, no health check is ever probed and a registered instance is InService at once. */
        @WithDefault("false")
        boolean mock();

        /** Serve supported Classic frontends inside their own protected VPC namespaces. */
        @WithDefault("false")
        boolean vpcFrontends();

        @WithDefault("haproxy:3.2-alpine@sha256:5893840576071e6217cd52ebdcc14f454c6f7a631056fa6f4e0f40d3cac4215b")
        String proxyImage();
    }

    interface ElbV2ServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        /**
         * Publishes HealthyHostCount and UnHealthyHostCount of the target groups that a load balancer uses, and
         * ConsumedLCUs and ConsumedLBCapacityUnits of every Application Load Balancer, to CloudWatch once a minute.
         * Env: FLOCI_SERVICES_ELBV2_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();

        /** Reuse backend HTTP/1.x connections between ordinary forwarded requests. */
        @WithDefault("true")
        boolean backendKeepAlive();

        /**
         * Default idle-pool timeout in seconds, for HTTP/1.x and HTTP/2 connections; zero disables expiry. An HTTP/1.x
         * target's Keep-Alive may override it.
         */
        @WithDefault("60")
        int backendKeepAliveTimeoutSeconds();

        /**
         * Optional local probe interval ceiling for target groups and Classic load balancers; zero preserves their own
         * intervals, which DescribeTargetGroups and DescribeLoadBalancers answer in any case. A target that is still
         * initial becomes unhealthy, and ECS replaces a task for its failing target, only after the time the target
         * group's own interval and threshold ask for. For a Classic load balancer the ceiling holds for each instance
         * until that is in service.
         */
        @WithDefault("0")
        long maxHealthCheckIntervalMillis();

        /**
         * Accounts (12-digit ids) whose Application Load Balancers may be in a single Availability
         * Zone, for local setups that model single-zone deployments. AWS refuses an ALB in fewer than
         * two zones. Unset (the default) keeps the two-zone rule for every account.
         */
        Optional<List<String>> singleZoneAlbAccounts();

        /** AWS defaults unless explicitly overridden for local deployments. */
        @WithDefault("aws")
        AlbZoneRule albZoneRule();

        /** A region entry takes precedence over the global rule, including an explicit AWS reset. */
        Map<String, AlbZoneRule> albZoneRuleByRegion();

        /**
         * The form of the DNS name a new load balancer gets:
         * <ul>
         *   <li>{@code floci}: {@code <name>-<id>.elb.<hostname>}, under the emulator's own DNS suffix.</li>
         *   <li>{@code aws}: the AWS form, {@code [internal-]<name>-<digits>.<region>.elb.<dnsSuffix>} for an
         *       Application Load Balancer and {@code <name>-<id>.elb.<region>.<dnsSuffix>} for a Network or
         *       Gateway Load Balancer, with the DNS suffix of the region's partition. Floci's DNS answers
         *       each such name with the address it answers the {@code floci} form with.</li>
         * </ul>
         */
        @WithDefault("floci")
        DnsNameStrategy dnsNameStrategy();

        enum DnsNameStrategy {
            FLOCI,
            AWS
        }

        /**
         * When true, an Application or Network Load Balancer gets its own address in each of its subnets, where
         * it serves every listener, and Floci's DNS server answers its DNS name with those addresses, so two load
         * balancers can listen on one port. Off, every load balancer shares Floci's address and its listener ports.
         */
        @WithDefault("false")
        boolean addressesInVpc();

        /**
         * Labels that name the private addresses of an Application or Network Load Balancer when they stand in front of
         * its DNS name: with {@code private}, {@code private.<DNSName>} answers every client, in its VPC or not, with
         * the private address of the load balancer's interface in each of its subnets, from its creation on. A label
         * may hold dots. AWS has no such names, so unset (the default) gives none.
         * Env var: FLOCI_SERVICES_ELBV2_PRIVATE_NAME_LABELS (comma-separated)
         */
        Optional<List<String>> privateNameLabels();

        /**
         * The one address the listener ports load balancers share listen on. Unset, they follow Floci's API: every
         * address when {@code quarkus.http.host} is a wildcard, as in the Docker images, and otherwise loopback,
         * the API's host and the {@code docker0} bridge address the containers Floci starts reach them at. An
         * address outside loopback needs {@code floci.security.allow-unsafe-network-exposure}.
         * Env var: FLOCI_SERVICES_ELBV2_LISTENER_BIND_ADDRESS
         */
        Optional<String> listenerBindAddress();

        /**
         * Delivers access logs for the Application Load Balancers whose {@code access_logs.s3.*} attributes enable
         * them, as gzip-compressed objects in the named bucket. When off, the attributes are stored and returned but
         * nothing is delivered.
         * Env: FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED
         */
        @WithDefault("true")
        boolean accessLogsEnabled();

        /**
         * How often pending access log entries are delivered. Elastic Load Balancing publishes a log file for each
         * load balancer node every 5 minutes; the default here keeps dev and CI feedback fast, as S3 server access
         * logs' flush interval does.
         * Env: FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS
         */
        @WithDefault("60")
        int accessLogsFlushIntervalSeconds();
    }

    enum AlbZoneRule {
        AWS,
        ALLOW_SINGLE_ZONE,
        REQUIRE_TWO_ZONES
    }

    interface EksServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, clusters go straight to ACTIVE without starting real Docker containers. */
        @WithDefault("false")
        boolean mock();

        /** Optional ceiling for the single k3s node container, in MiB. Zero uses its instance type. */
        @WithDefault("0")
        int maxMemoryMib();

        /** Optional vCPU ceiling for the single k3s node container. Zero uses its instance type. */
        @WithDefault("0")
        int maxVcpus();

        /**
         * Optional EC2 catalog instance type the k3s node container is sized from, in place of its
         * first node group's type. The node group, the node's {@code node.kubernetes.io/instance-type}
         * label and the synthesized EC2 instance keep the requested type. A type absent from the
         * catalog is ignored with a warning; {@link #maxMemoryMib()} and {@link #maxVcpus()} still apply.
         */
        Optional<String> nodeInstanceType();

        @WithDefault("k3s")
        String provider();

        @WithDefault("rancher/k3s:v1.36.0-k3s1@sha256:38069dc4a22a056f427f4f37c887303697cc817f7735e57dd142e169af7f398f")
        String defaultImage();

        /**
         * Optional image template for k3s images when version is specified.
         * For example: "custom-registry.internal/k3s:v%s".
         * If omitted, Floci maps supported Kubernetes versions to stable upstream k3s images.
         */
        Optional<String> imageTemplate();

        @WithDefault("6500")
        int apiServerBasePort();

        @WithDefault("6599")
        int apiServerMaxPort();

        @WithDefault("./data/eks")
        String dataPath();

        /** Docker network to attach k3s containers to. Empty = default bridge. */
        Optional<String> dockerNetwork();

        @WithDefault("false")
        boolean keepRunningOnShutdown();

        /**
         * Whether a cluster with no node, neither a managed node group nor EKS Auto Mode compute, runs user pods on its
         * k3s node, its control plane. Env: {@code FLOCI_SERVICES_EKS_CONTROL_PLANE_RUNS_PODS_WITHOUT_NODES}
         *
         * <p>EKS runs no pod on its control plane, so such a cluster leaves its pods {@code Pending}. Floci runs them
         * on the node by default; false taints the node {@code node-role.kubernetes.io/control-plane:NoSchedule}, as
         * EKS behaves. A cluster with a managed node group, or with Auto Mode compute, is not affected.
         */
        @WithDefault("true")
        boolean controlPlaneRunsPodsWithoutNodes();

        /**
         * When true, a cluster's k3s container runs the control plane only: {@code k3s server --disable-agent}, not
         * privileged, with every capability dropped and no new privileges, so it has no node, kubelet or pod of its
         * own, and only nodes whose own kubelet registers them can join it. Env:
         * {@code FLOCI_SERVICES_EKS_AGENTLESS_CONTROL_PLANE}
         *
         * <p>Floci refuses to start with it on unless {@code control-plane-runs-pods-without-nodes} is false,
         * {@code endpoint-mode} is {@code network}, and {@code vpc-pod-network}, {@code imds} and
         * {@code imds-pod-network} are off: each of those needs the node the control plane then does not have.
         */
        @WithDefault("false")
        boolean agentlessControlPlane();

        /**
         * Controls the endpoint that {@code describe-cluster} returns in real mode:
         * <ul>
         *   <li>{@code host} (default) — {@code https://localhost:<hostPort>}, reachable from the
         *       host so {@code kubectl}/{@code aws eks} work out of the box.</li>
         *   <li>{@code network} — the container DNS name {@code https://floci-eks-<name>:6443},
         *       reachable from other containers on the Docker network (pre-#1118 behaviour). Falls
         *       back to the host endpoint when Floci runs natively.</li>
         * </ul>
         */
        @WithDefault("host")
        String endpointMode();

        /**
         * Hostname advertised for {@code endpoint-mode=host} endpoints instead of {@code localhost}, for
         * clients on other machines. It is also added to the k3s server certificate as a SAN, so the
         * endpoint still verifies against the cluster CA.
         */
        Optional<String> endpointHost();

        /**
         * When true, wires a token-authentication webhook into k3s so that the bearer token
         * produced by {@code aws eks get-token} is validated by Floci and mapped to cluster-admin.
         * This makes the native {@code aws eks update-kubeconfig} + {@code kubectl} flow work.
         */
        @WithDefault("true")
        boolean iamAuthWebhook();

        /**
         * When true (and ECR is enabled), each new k3s cluster gets a generated
         * {@code /etc/rancher/k3s/registries.yaml} that mirrors every ECR repository URI the
         * emulator can mint, and the cluster's and default account's registry hosts as AWS names
         * them, to the registry container's in-network endpoint, so pods can pull images pushed to
         * Floci ECR without any manual containerd configuration.
         */
        @WithDefault("true")
        boolean ecrRegistryMirror();

        /**
         * When true, starts k3s with {@code --flannel-backend=none --disable-network-policy
         * --disable-kube-proxy} instead of its bundled networking stack. k3s's default flannel CNI
         * and kube-proxy run embedded in the k3s server process itself (not separate, killable
         * DaemonSets), so a real CNI (e.g. Cilium) can only cleanly take over if k3s never starts
         * its own in the first place: there is no way to evict them after the fact. CoreDNS,
         * local-path-provisioner, and metrics-server are unaffected; they don't depend on which CNI
         * is in place.
         */
        @WithDefault("false")
        boolean disableCni();

        /**
         * When false (default), starts k3s with {@code --disable=local-storage} so clusters match
         * AWS EKS by starting with no default StorageClass and no host-path provisioner. When true,
         * retains k3s's bundled local-path provisioner and default StorageClass for local workloads
         * that rely on automatic volume binding without installing a CSI driver.
         *
         * <p>Like {@link #disableCni()}, k3s's local-path-provisioner runs embedded in the k3s server
         * process itself, so this flag must be set at startup rather than applied afterwards.
         */
        @WithDefault("false")
        boolean defaultStorageClass();

        /**
         * The local-path provisioner image that serves the EKS Auto Mode block storage volumes Floci made from the node's
         * disk before it ran {@link #blockStorageDriverImage()}, until they are deleted; new claims get EC2 volumes. The
         * default is the version k3s v1.36.0+k3s1 bundles.
         */
        @WithDefault("rancher/local-path-provisioner:v0.0.35@sha256:34ff0847cc47ebf69656ba44a3de9324596d0036b66ffd323b21614dd8221530")
        String blockStorageProvisionerImage();

        /**
         * The image of EKS Auto Mode's EBS CSI driver, which backs claims of {@code ebs.csi.eks.amazonaws.com} with EC2
         * volumes. Floci builds its default from the upstream driver's source under that name; another image must hold
         * the same binaries ({@code aws-ebs-csi-driver} and the CSI sidecars under {@code /bin}).
         */
        @WithDefault("floci/eks-auto-mode-ebs-csi:local")
        String blockStorageDriverImage();

        /** The image of the helper pods that {@link #blockStorageProvisionerImage()} runs to create and remove volumes. */
        @WithDefault("rancher/mirrored-library-busybox:1.37.0@sha256:101b4afd76732482eff9b95cae5f94bcf295e521fbec4e01b69c5421f3f3f3e5")
        String blockStorageHelperImage();

        /**
         * When true, exposes an IMDS link-local proxy (169.254.169.254:80) inside the cluster container's
         * network namespace that relays to Floci's EC2 metadata service.
         */
        @WithDefault("false")
        boolean imds();

        /**
         * When true, routes link-local IMDS traffic from ordinary pod network namespaces to the node's
         * link-local listener. Requires {@code imds()} to be enabled.
         */
        @WithDefault("false")
        boolean imdsPodNetwork();

        /**
         * When true, pods get addresses from IPv4 /28 prefixes of their node's subnet, which the node holds on its network
         * interface, as the Amazon VPC CNI plugin's prefix delegation assigns them, instead of k3s's own pod network. A
         * node needs an address in a Docker-backed subnet for it.
         */
        @WithDefault("false")
        boolean vpcPodNetwork();

        /**
         * How many /28 prefixes a node holds with {@link #vpcPodNetwork()}: two, as a node running pods holds under the
         * VPC CNI's default {@code WARM_PREFIX_TARGET} of one. With {@link #vpcPodNetwork()} on, Floci refuses to start
         * unless it is between 1 and 16.
         */
        @WithDefault("2")
        int vpcPodPrefixes();

        /**
         * When true, configures k3s with the cluster's per-cluster OIDC signing keypair and
         * advertises Floci's OIDC issuer URL, enabling in-cluster IAM Roles for Service Accounts (IRSA).
         */
        @WithDefault("true")
        boolean irsaSigningKey();

        /**
         * When true, registers a {@code MutatingWebhookConfiguration} in each new cluster so pods
         * whose service account has an EKS Pod Identity association are mutated at admission with a
         * projected pod identity token and the container credentials environment variables.
         *
         * <p>Requires {@link EmulatorConfig#tls()} to be enabled: Kubernetes rejects an admission
         * webhook URL that is not {@code https}. With TLS off the webhook is skipped with a warning
         * and pods start unmutated.
         */
        @WithDefault("true")
        boolean podIdentityWebhook();

        /**
         * The port of the EKS Pod Identity server, where each node's NAT rules send {@code 169.254.170.23:80}. It
         * serves only the Pod Identity credentials, never Floci's API, and is published nowhere.
         */
        @WithDefault("9170")
        int podIdentityPort();

        /**
         * The one address the EKS Pod Identity server listens on, in place of those the nodes' forwards reach Floci
         * at. Outside loopback it needs {@code floci.security.allow-unsafe-network-exposure}.
         */
        Optional<String> podIdentityHost();

        /**
         * When true, configures cluster containers with Floci's embedded DNS server so that
         * Route 53 private hosted zone records resolve from inside cluster pods.
         */
        @WithDefault("true")
        boolean embeddedDns();

        /**
         * When true, every caller is given a cluster's endpoint name, {@code https://<id>.gr7.<region>.eks.amazonaws.com},
         * as on EKS, while Floci's port 443 serves the cluster's public endpoint: {@code DescribeCluster}, the other
         * operations returning the cluster, and CloudFormation's {@code Endpoint}. A caller outside the cluster's VPC
         * then needs a resolver that asks Floci's DNS for the name. When false, a caller outside the VPC is given the
         * endpoint published on the Docker host.
         */
        @WithDefault("false")
        boolean reportEndpointName();

        /**
         * When true, programs static routes inside EKS cluster containers from emulated VPC route
         * tables associated with the cluster's subnets or VPC.
         */
        @WithDefault("true")
        boolean vpcRouteProgramming();
    }

    /**
     * MWAA (Managed Workflows for Apache Airflow), backed by a real Apache Airflow instance
     * (LocalExecutor) plus a dedicated Postgres metadata database, one pair of containers per
     * environment. See {@code services/mwaa/MwaaEnvironmentManager}.
     */
    interface MwaaServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, environments go straight to AVAILABLE without starting real Docker containers. */
        @WithDefault("false")
        boolean mock();

        /** Image for the per-environment Postgres metadata database. Not shared with RDS's config knob. */
        @WithDefault("postgres:16-alpine@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93")
        String defaultPostgresImage();

        /** Airflow versions environments may request. Combined with the image tag
         *  {@code apache/airflow:<version>-<pythonTag>}, where the Python tag matches the
         *  version real Amazon MWAA runs for that Airflow version: see
         *  {@code MwaaEnvironmentManager.pythonTagFor}. The default is every Airflow version
         *  Amazon MWAA offers, plus 2.10.5, 2.9.3 and 2.8.4, which Floci offered first. */
        @WithDefault("3.3.1,3.2.1,3.0.6,2.11.2,2.11.0,2.10.5,2.10.3,2.10.1,2.9.3,2.9.2,2.8.4,2.8.1,2.7.2")
        List<String> supportedVersions();

        /** Airflow version used when {@code CreateEnvironment} omits {@code AirflowVersion}: the latest one Amazon
         *  MWAA offers, as there. When {@link #supportedVersions} leaves it out, the latest one listed. */
        @WithDefault("3.3.1")
        String defaultVersion();

        /** Base port of the web/CLI proxy port range. First environment gets this port. */
        @WithDefault("8700")
        int proxyBasePort();

        /** Inclusive upper bound of the proxy port range. */
        @WithDefault("8799")
        int proxyMaxPort();

        @WithDefault("./data/mwaa")
        String dataPath();

        /** Docker network to attach the Postgres/Airflow containers to. Empty = default bridge. */
        Optional<String> dockerNetwork();

        @WithDefault("false")
        boolean keepRunningOnShutdown();

        /** Poll interval for syncing DAGs (and optionally requirements) from the environment's
         *  S3 {@code DagS3Path} into the Airflow container. */
        @WithDefault("30")
        int dagSyncIntervalSeconds();

        /** When true, {@code RequirementsS3Path} is installed via {@code pip install -r} on create
         *  and on every DAG-sync pass in which the requirements file's ETag changed. */
        @WithDefault("true")
        boolean installRequirements();

        /**
         * Publish the AmazonMWAA and AWS/MWAA CloudWatch metrics of every running environment once a minute.
         * Env: FLOCI_SERVICES_MWAA_CLOUDWATCH_METRICS_ENABLED
         */
        @WithDefault("true")
        boolean cloudwatchMetricsEnabled();
    }

    /** Core's init-hook keys; {@code init-hooks.dir} defaults to {@code /etc/floci/init}. */
    interface InitHooksConfig extends CoreInitHooksConfig {
    }

    /**
     * Optional TLS configuration for enabling HTTPS on the Floci server.
     * When enabled, all endpoints are reachable via {@code https://} and
     * WebSocket connections work via {@code wss://}.
     *
     * <p>Both HTTP and HTTPS are served simultaneously (LocalStack parity).
     */
    interface TlsConfig extends CoreTlsConfig {
        /** PEM certificates appended to workload trust bundles. Env: FLOCI_TLS_EXTRA_CA_CERTS */
        Optional<String> extraCaCerts();

        /**
         * PEM file of extra CA certificates that Floci's own outbound HTTPS clients trust, on top of
         * the JVM's default roots (and Floci's CA when TLS is on). Applies whether or not TLS is enabled.
         * Containers Floci launches are not affected. Env: FLOCI_TLS_EXTRA_CA_PATH
         */
        Optional<String> extraCaPath();

        /**
         * Names the trust store to a container's JVMs in {@code _JAVA_OPTIONS} instead of {@code JAVA_TOOL_OPTIONS}. A JVM
         * reads that variable after its command line, so Floci's store also replaces one that the container's command names.
         * Off by default, because it replaces what the workload chose.
         * Env: FLOCI_TLS_JAVA_TRUST_OVERRIDES_COMMAND_LINE
         */
        @WithDefault("false")
        boolean javaTrustOverridesCommandLine();

        /** Optional local TLS destination for names without an owned listener on the AWS HTTPS port. */
        @WithDefault("0")
        int awsHttpsFallbackPort();

        /** Explicit local IPv4 destination; defaults to loopback. */
        Optional<String> awsHttpsFallbackHost();

        @WithDefault("false")
        boolean awsHttpsFallbackProxyProtocol();

        /** Exact names selecting the configured TLS destination before owned listener lookup. */
        Optional<List<String>> awsHttpsFallbackHosts();
    }

    /**
     * Configuration for Docker container management shared across all services
     * that spawn Docker containers (Lambda, RDS, ElastiCache, ECS, ECR, MSK).
     */
    interface DockerConfig extends CoreDockerConfig {
        /**
         * Opt-in: allow an {@code ssh://} Docker host (from {@code docker-host}, {@code DOCKER_HOST},
         * or the active Docker context). Off by default, because each Docker connection runs an
         * {@code ssh} process on the Floci host; an {@code ssh://} endpoint is refused at startup
         * until this is set to {@code true}.
         */
        @WithDefault("false")
        boolean allowSshHost();

        /**
         * Opt-in: put the backing containers of services that have no {@code docker-network} of their own (ECR, DSQL,
         * ElastiCache, MemoryDB, MSK, Neptune, AppSync, AMP, CodeArtifact) on {@code floci.docker.network} rather than
         * on a private backend network per service. Off by default, and {@code floci.docker.network} alone does not do
         * it.
         * When on, any container on that network can connect to those backends directly, without Floci's
         * authentication or authorization. Env var: {@code FLOCI_DOCKER_BACKENDS_ON_DOCKER_NETWORK}.
         */
        @WithDefault("false")
        boolean backendsOnDockerNetwork();

        /**
         * The host address a container port Floci publishes binds when its caller names none, an IP
         * address. Unset, the default, follows Floci's own API listener: {@code 127.0.0.1} when Floci
         * listens on loopback or, in a container, when its own port is published on loopback only or
         * not at all, and every interface otherwise. A non-loopback address needs
         * {@code floci.security.allow-unsafe-network-exposure}. Env var:
         * {@code FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS}.
         */
        Optional<String> publishedPortBindAddress();

        /**
         * Size of the connection pool behind the shared Docker client. Every short Docker call
         * leases a connection from it; streams that stay open while a container or a command runs
         * live in the separate streaming pool. Once this pool is full, create, start, stop and
         * remove wait for a free connection, including the calls that would release one, so the
         * emulator stalls.
         *
         * <p>1024 rather than the former hard-coded 100. Connections are opened on demand, so a
         * small stack never approaches the limit.
         */
        @WithDefault("1024")
        int maxConnections();

        /**
         * Connection pool size for the {@code @StreamingDocker} DockerClient, sized for the
         * long-lived streams that occupy a slot for a container's entire lifetime or a long
         * command's run: container log follow, for each Lambda container its exit watcher and one
         * exec per extension, and the output of each CodeBuild phase, SSM command, ECS Exec
         * session, EKS audit follower, ECR garbage collection, user data script and EMR bootstrap
         * action.
         * Total live containers is unbounded across distinct functions (each {@code WarmPool}
         * caps only per-function), so this pool is sized generously rather than tied to any
         * single function's warm-pool cap.
         *
         * <p>3072 covers the 500 containers the runtime API port range
         * ({@link LambdaServiceConfig#runtimeApiBasePort}) allows, each with its log follow, its
         * exit watcher and two extensions (2000), and leaves about 1000 for the other containers'
         * log follows and the long-running commands above. Connections are opened on demand, so a
         * small stack never approaches the limit.
         */
        @WithDefault("3072")
        int streamingMaxConnections();

        /**
         * How long a Docker call waits for a free pooled connection before it fails with
         * {@code ConnectionRequestTimeoutException}, in seconds, for both pools. A full pool means
         * the emulator is saturated, so failing sooner beats httpclient5's default three-minute wait;
         * the transport retry never replays a lease timeout.
         */
        @WithDefault("30")
        int connectionRequestTimeoutSeconds();

        /**
         * How long opening a new connection to the Docker daemon may take before the call fails, for
         * every Docker connection pool (the control-plane, streaming and archive stat pools), as a
         * duration such as {@code 30s} or {@code 500ms}. It bounds only the connect, not the call: a
         * stream that is open stays open. Quarkus's converter reads the {@code 30s} form; it is named
         * here so a plain SmallRye config built from this mapping (in tests) reads it the same way.
         */
        @WithDefault("30s")
        @WithConverter(DurationConverter.class)
        Duration connectTimeout();

        /**
         * How long each attempt at pulling an image may take before it is given up, in seconds. A pull
         * still downloading when the limit passes is tried again, three attempts in all, so a launch that
         * needs an image can wait up to about three times this before it fails. A large image, such as an EMR Serverless runtime of 3.5 to 4.3 GB, can need longer
         * on a slow connection.
         */
        @WithDefault("300")
        int imagePullTimeoutSeconds();

        /**
         * Seconds between the log lines that report how busy the Docker connection pools are: each
         * pool's leased, available and pending connections against its limit, its open long-lived
         * streams by kind, and the docker-java stream threads. A line is written only while a pool is in
         * use, so an idle emulator logs nothing. 0 turns the lines off.
         */
        @WithDefault("60")
        int poolGaugeIntervalSeconds();

        /**
         * Consecutive Docker call attempts that must fail at the transport (an I/O error or an
         * unusable socket, never an HTTP response) before Floci pings the daemon and, when the ping
         * fails too, fails every Docker call at once until the daemon answers again. Each retry of a
         * call is an attempt, so one call the retry layer replays can reach the threshold alone; the
         * ping keeps that from opening the breaker over a daemon that answers. 0 turns this off.
         */
        @WithDefault("3")
        int breakerFailureThreshold();

        /** Seconds between the pings that check whether an unreachable Docker daemon is back. */
        @WithDefault("5")
        int breakerProbeIntervalSeconds();

        /**
         * Most container creates and starts sent to the Docker daemon at once; more wait, up to
         * {@link #launchSlotTimeoutSeconds}, for one to finish. 0 means twice the CPUs Floci
         * sees, and at least 4. Image pulls, stops, removes and every other call are not limited here.
         */
        @WithDefault("0")
        int maxConcurrentLaunches();

        /**
         * How long a container create or start waits, in seconds, while {@link #maxConcurrentLaunches}
         * others run, before it fails. Unset means as long as {@link #connectionRequestTimeoutSeconds}.
         */
        Optional<Integer> launchSlotTimeoutSeconds();

        /**
         * Whether Lambda containers' exits are seen through one Docker events subscription for the whole
         * daemon rather than one {@code /wait} stream per container, which saves each running container a
         * streaming connection and a thread. Off by default while it proves itself.
         */
        @WithDefault("false")
        boolean eventsExitDetection();

        /**
         * Most containers a service may run at once, keyed by its {@code io.floci.service} label
         * ({@code lambda}, {@code rds}, {@code elasticache}, ...). A create past it fails at once with the
         * capacity or limit error that service's API declares (Lambda's {@code TooManyRequestsException},
         * RDS's {@code InsufficientDBInstanceCapacity}). A service not listed is not limited; none is by default.
         */
        Map<String, Integer> serviceMaxContainers();

        /**
         * The memory limit of each container a service runs, in MiB, keyed by its {@code io.floci.service} label
         * ({@code rds}, {@code msk}, {@code mwaa}, {@code emr}, ...), so one container that grows is killed alone rather
         * than by the Docker host running out of memory. A container whose request sets its own limit, such as a Lambda
         * function's or an ECS task's, keeps it. A service not listed is not limited; none is by default.
         */
        Map<String, Integer> serviceMemoryMb();

        /**
         * Milliseconds between the reads of a long-lived service container's log (a database, a broker, a
         * registry), which Floci reads on a timer instead of holding a follow stream open for the
         * container's life. A line reaches the console and CloudWatch Logs up to this long after the
         * container writes it. At least 100.
         */
        @WithDefault("1000")
        int logPollIntervalMillis();

        /**
         * Opt-in: long-lived service containers send their logs to Floci through Docker's {@code gelf}
         * log driver instead of being read on a timer, so they hold no Docker connection at all. Needs a
         * daemon that can reach Floci (Docker Desktop, or a daemon on Floci's host), not Docker-in-Docker
         * or a remote daemon.
         */
        @WithDefault("false")
        boolean logDriverMode();

        /**
         * The host the daemon dials to reach Floci's log listener in the log-driver mode. Unset, it is
         * {@code host.docker.internal} on Docker Desktop and {@code 127.0.0.1} otherwise.
         */
        Optional<String> logDriverHost();

        /**
         * The port Floci's log listener takes in the log-driver mode. It is fixed because Docker keeps the
         * address in each container's log configuration and dials it on every start, including a start of a
         * container Floci adopts after a restart. The default is GELF's standard port.
         */
        @WithDefault("12201")
        int logDriverPort();

        /**
         * Optional registry/repository base for every Docker image Floci launches.
         * When set, images such as {@code postgres:16-alpine} and
         * {@code public.ecr.aws/docker/library/ubuntu:24.04} resolve under this
         * base before the container is created. An image in a registry on the Docker
         * host's loopback, Floci's own ECR among them, is launched as it is.
         */
        Optional<String> imageRegistryBase();

        /**
         * Explicit credentials for private Docker registries.
         * Each entry maps a registry hostname to a username/password pair.
         * Use when mounting the host Docker config is impractical.
         */
        @WithDefault("")
        List<RegistryCredential> registryCredentials();

        interface RegistryCredential {
            /** Registry hostname (e.g. myregistry.example.com). */
            String server();
            String username();
            String password();
        }

        /**
         * Extra Docker labels applied to every container and volume Floci creates,
         * alongside the reserved {@code floci}, {@code floci_emulator} and
         * {@code floci_namespace} labels (entries using a reserved key are ignored).
         * A list of key/value entries rather than a {@code Map} so label keys with
         * characters outside SmallRye's env-var naming convention (dots, colons,
         * mixed case) survive:
         * {@code FLOCI_DOCKER_EXTRA_LABELS_0__KEY} / {@code FLOCI_DOCKER_EXTRA_LABELS_0__VALUE}.
         */
        @WithDefault("")
        List<LabelEntry> extraLabels();

        interface LabelEntry {
            String key();
            String value();
        }
    }
}
