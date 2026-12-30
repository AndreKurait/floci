package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The settings that one request of a service writes, by the names they have in the records from which an update is
 * undone. They go back together, as the request to undo it has all of them: the limits of an Auto Scaling group or a
 * billing mode and its capacity only fit together. A tag goes back alone, and so does what only says how a resource is.
 */
final class UndoneTogether {

    /**
     * By type, what goes back without the rest of its settings, mostly as another request writes it: each text has the
     * settings of one request, by their names. One that several members of a record have comes with the way to it.
     */
    private static final Map<String, List<String>> APART = Map.ofEntries(
            Map.entry("AWS::ACMPCA::CertificateAuthorityActivation", List.of("Status")),
            Map.entry("AWS::APS::Scraper", List.of("logging")),
            Map.entry("AWS::APS::Workspace", List.of("Definition", "Logs", "Queries", "WorkspaceConfiguration")),
            Map.entry("AWS::AmplifyGen3::App", List.of("settings/Backend", "environments/preview/settings",
                    "environments/preview/variables", "environments/production/settings",
                    "environments/production/variables")),
            Map.entry("AWS::AmplifyGen3::Environment", List.of("variables")),
            Map.entry("AWS::ApiGatewayV2::Api", List.of("quickCreate")),
            Map.entry("AWS::AppSync::GraphQLApi", List.of("environmentVariables")),
            // SetDesiredCapacity writes the size too, and so do the scaling policies. The cooldown fits with any size.
            Map.entry("AWS::AutoScaling::AutoScalingGroup", List.of("desiredCapacity", "cooldown", "enabledMetrics",
                    "targetGroupArns", "loadBalancerNames", "trafficSources", "lifecycleHooks",
                    "notificationConfigurations")),
            Map.entry("AWS::Backup::LogicallyAirGappedBackupVault", List.of("policy")),
            Map.entry("AWS::CloudFormation::StackSet", List.of("targets")),
            Map.entry("AWS::CloudTrail::Trail", List.of("selectors advancedSelectors HasCustomEventSelectors",
                    "insightSelectors HasInsightSelectors", "aggregationConfigurations",
                    "logging startLoggingTime stopLoggingTime")),
            Map.entry("AWS::CodeArtifact::PackageGroup", List.of("OriginConfiguration")),
            Map.entry("AWS::CodeArtifact::Repository", List.of("ExternalConnections", "PermissionsPolicyDocument")),
            Map.entry("AWS::CodeBuild::Project", List.of("projectVisibility publicProjectAlias resourceAccessRole",
                    "webhook")),
            Map.entry("AWS::Cognito::UserPool", List.of("mfaConfiguration softwareTokenMfaEnabled "
                    + "webAuthnConfiguration smsMfaConfiguration emailMfaConfiguration", "logConfigurations",
                    "uiCustomization", "riskConfiguration", "schemaAttributes")),
            Map.entry("AWS::DSQL::Cluster", List.of("policy policyVersion", "witnessRegion linkedClusterArns",
                    "recoveryPeriodInDays")),
            Map.entry("AWS::DynamoDB::GlobalTable", List.of("ttlEnabled ttlAttributeName", "capacityScaling",
                    "replicaRegions multiRegionConsistency witnessRegion", "DisassociationProtectionEnabled",
                    "pitrEnabled pitrRecoveryPeriodInDays", "kinesisDestinations", "insights",
                    "ResourcePolicy " + DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, "streamPolicy")),
            Map.entry("AWS::DynamoDB::Table", List.of("ttlEnabled ttlAttributeName",
                    "pitrEnabled pitrRecoveryPeriodInDays", "kinesisDestinations", "insights",
                    "ResourcePolicy " + DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, "streamPolicy")),
            Map.entry("AWS::EC2::IPAMPool", List.of("provisionedCidrs", "allocations")),
            // ModifyInstanceAttribute and ModifyNetworkInterfaceAttribute take one attribute.
            Map.entry("AWS::EC2::Instance", List.of("instanceType", "groups", "userData encodedUserData", "monitoring",
                    "sourceDestCheck", "ebsOptimized", "shutdownBehavior", "kernelId", "ramdiskId",
                    "disableApiTermination", "profile", "placement", "options", "hostNames", "flags")),
            Map.entry("AWS::EC2::NetworkInterface", List.of("description", "groups", "sourceDestCheck", "primaryIpv6")),
            Map.entry("AWS::EC2::VPNConnection", List.of("tunnels passwords",
                    "localIpv4NetworkCidr remoteIpv4NetworkCidr", "staticRoutes")),
            Map.entry("AWS::ECR::Repository", List.of("mutability filters", "scanOnPush", "lifecyclePolicy",
                    "repositoryPolicy")),
            Map.entry("AWS::ECR::RepositoryCreationTemplate", List.of("repositoryPolicy")),
            Map.entry("AWS::ECS::Cluster", List.of("capacityProviders defaultCapacityProviderStrategy", "settings")),
            Map.entry("AWS::EFS::FileSystem", List.of("backupStatus", "lifecyclePolicies", "policy", "protection",
                    "replication")),
            Map.entry("AWS::ElasticBeanstalk::Application", List.of("resourceLifecycle", "versions",
                    "configurationTemplates")),
            Map.entry("AWS::ElasticBeanstalk::Environment", List.of("operationsRole")),
            Map.entry("AWS::ElasticLoadBalancing::LoadBalancer", List.of("listeners policies listenerPolicies",
                    "subnets availabilityZones", "securityGroups", "instanceIds", "healthCheck")),
            Map.entry("AWS::ElasticLoadBalancingV2::ListenerRule", List.of("priority")),
            Map.entry("AWS::Events::Rule", List.of("targets")),
            Map.entry("AWS::GlobalAccelerator::Accelerator", List.of("attributes")),
            Map.entry("AWS::IAM::OIDCProvider", List.of("clientIds", "thumbprints")),
            Map.entry("AWS::KMS::Key", List.of("policy", "enabled", "rotation rotationPeriod")),
            Map.entry("AWS::KMS::ReplicaKey", List.of("policy", "enabled")),
            Map.entry("AWS::Kinesis::Stream", List.of("retentionPeriodHours", "encryptionType keyId",
                    "enhancedMonitoringMetrics", "maxRecordSizeInKiB", "recordDistributionStrategy",
                    "resourcePolicy resourcePolicies resourcePolicyGeneration", "streamStatus",
                    "statusTransitionDeadline")),
            Map.entry("AWS::KinesisFirehose::DeliveryStream", List.of("DeliveryStreamEncryptionConfiguration")),
            Map.entry("AWS::KinesisVideo::Stream", List.of("dataRetentionInHours")),
            Map.entry("AWS::Lightsail::Instance", List.of("ports", "disks")),
            Map.entry("AWS::Logs::Destination", List.of("policy")),
            Map.entry("AWS::MSK::Cluster", List.of("numberOfBrokerNodes", "currentBrokerSoftwareInfo",
                    "enhancedMonitoring loggingInfo openMonitoring", "rebalancing",
                    "clientAuthentication encryptionInfo", "storageMode storageInfo", "connectivityInfo")),
            Map.entry("AWS::Neptune::DBCluster", List.of("associatedRoleArns", "dbClusterMembers")),
            Map.entry("AWS::NetworkFirewall::Firewall", List.of("AvailabilityZoneMappings", "SubnetMappings",
                    "FirewallPolicyArn", "AvailabilityZoneChangeProtection", "SubnetChangeProtection",
                    "FirewallPolicyChangeProtection", "DeleteProtection", "EnabledAnalysisTypes",
                    "EncryptionConfiguration")),
            // UpdateDomainConfig takes the policy alone, and it says who may use the domain.
            Map.entry("AWS::OpenSearchService::Domain", List.of("engineVersion", "accessPolicies")),
            // UpdatePolicy takes the content alone, and it says what the accounts may do.
            Map.entry("AWS::Organizations::Policy", List.of("content")),
            Map.entry("AWS::PaymentCryptography::Key", List.of("policy", "enabled", "regions defaults")),
            Map.entry("AWS::RAM::ResourceShare", List.of("principals", "resourceArns")),
            Map.entry("AWS::RDS::DBProxyTargetGroup", List.of("targets")),
            Map.entry("AWS::RDS::EventSubscription", List.of("sourceIds")),
            Map.entry("AWS::RedshiftServerless::Namespace", List.of("snapshotCopies", "resourcePolicy")),
            Map.entry("AWS::ResourceGroups::Group", List.of("resourceQuery", "configuration", "members")),
            Map.entry("AWS::RolesAnywhere::CRL", List.of("enabled")),
            Map.entry("AWS::RolesAnywhere::Profile", List.of("enabled", "attributeMappings")),
            Map.entry("AWS::RolesAnywhere::TrustAnchor", List.of("enabled", "notificationSettings")),
            Map.entry("AWS::Route53::HostedZone", List.of("vpcAssociations", "queryLogging", "features", "signing")),
            Map.entry("AWS::Route53Resolver::ResolverEndpoint", List.of("IpAddresses")),
            Map.entry("AWS::S3::Bucket", List.of("versioningStatus", "corsConfiguration",
                    "publicAccessBlockConfiguration publicAccessBlockDeleted", "encryptionConfiguration",
                    "lifecycleConfiguration transitionDefaultMinimumObjectSize", "ownershipControlsConfiguration",
                    "acl", "loggingConfiguration", "websiteConfiguration", "accelerateStatus",
                    "metricsConfigurations", "analyticsConfigurations", "intelligentTieringConfigurations",
                    "inventoryConfigurations", "replicationConfiguration", "abacStatus", "defaultStorageClass",
                    "notificationConfiguration")),
            Map.entry("AWS::S3Tables::Table", List.of("maintenance")),
            Map.entry("AWS::SES::EmailIdentity", List.of("ConfigurationSetName", "FeedbackForwardingEnabled",
                    "MailFromDomain BehaviorOnMxFailure MailFromDomainStatus", "DkimEnabled",
                    "NotificationAttributes", "HeadersInNotificationsEnabled")),
            Map.entry("AWS::SES::ReceiptRule", List.of("after")),
            Map.entry("AWS::SES::Tenant", List.of("suppressionAttributes", "reputationPolicy",
                    "customerManagedStatus sendingStatus")),
            Map.entry("AWS::SSM::PatchBaseline", List.of("PatchGroups")),
            Map.entry("AWS::SSO::PermissionSet", List.of("managedPolicies", "customerManagedPolicies",
                    "inlinePolicy", "permissionsBoundary")),
            Map.entry("AWS::SageMaker::ModelPackageGroup", List.of("policy")),
            Map.entry("AWS::SecretsManager::Secret", List.of("version madeVersion", "replicas")),
            Map.entry("AWS::ServiceCatalog::CloudFormationProduct", List.of("ProvisioningArtifactIds "
                    + "ProvisioningArtifactNames ProvisioningArtifactParameters")));

    /**
     * By type, the members of its records that have its settings as members of their own, each as the names on the way
     * to it. Elsewhere a name says nothing of requests: it may be one of a setting's own members, or a user's. A type
     * that is not here has them in the record itself, or in the one of an {@link InPlaceCfnLifecycle}.
     */
    private static final Map<String, List<String>> HOLDERS = Map.ofEntries(
            Map.entry("AWS::AmplifyGen3::App", List.of("settings", "environments preview", "environments production")),
            Map.entry("AWS::ApiGatewayV2::Api", List.of("api")),
            Map.entry("AWS::ApiGatewayV2::Stage", List.of("stage")),
            Map.entry("AWS::AppSync::GraphQLApi", List.of("members")),
            Map.entry("AWS::BedrockAgentCore::Memory", List.of("memory")),
            Map.entry("AWS::BedrockAgentCore::Runtime", List.of("runtime")),
            Map.entry("AWS::BedrockAgentCore::RuntimeEndpoint", List.of("endpoint")),
            Map.entry("AWS::CloudFormation::StackSet", List.of("stackSet")),
            Map.entry("AWS::CloudTrail::Trail", List.of("trail", "trail trail")),
            Map.entry("AWS::CloudWatch::InsightRule", List.of("previous")),
            Map.entry("AWS::Cognito::IdentityPool", List.of("pool")),
            Map.entry("AWS::DynamoDB::GlobalTable", List.of("shape", "settings", "encryption")),
            Map.entry("AWS::DynamoDB::Table", List.of("shape", "settings", "encryption")),
            Map.entry("AWS::EC2::Instance", List.of("settings")),
            Map.entry("AWS::EC2::PrefixList", List.of("prefixList")),
            Map.entry("AWS::EC2::VPNConnection", List.of("held connection")),
            Map.entry("AWS::ECR::RepositoryCreationTemplate", List.of("request")),
            Map.entry("AWS::ECS::Cluster", List.of("cluster")),
            Map.entry("AWS::ECS::Service", List.of("service", "service update")),
            Map.entry("AWS::ElasticLoadBalancing::LoadBalancer", List.of("configuration")),
            Map.entry("AWS::Events::Rule", List.of("settings")),
            Map.entry("AWS::GlobalAccelerator::Accelerator", List.of("held accelerator")),
            Map.entry("AWS::KMS::ReplicaKey", List.of("before")),
            Map.entry("AWS::Kinesis::Stream", List.of("held stream")),
            Map.entry("AWS::KinesisFirehose::DeliveryStream", List.of("held stream")),
            Map.entry("AWS::MSK::Cluster", List.of("held brokerNodeGroupInfo")),
            Map.entry("AWS::MemoryDB::Cluster", List.of("held cluster")),
            Map.entry("AWS::RedshiftServerless::Namespace", List.of("state namespace")),
            // Users name the locations.
            Map.entry("AWS::Route53::CidrCollection", List.of()),
            Map.entry("AWS::Route53::HostedZone", List.of("zone")),
            Map.entry("AWS::SES::EmailIdentity", List.of("identity")),
            Map.entry("AWS::SES::ReceiptRule", List.of("rule")),
            Map.entry("AWS::SES::Tenant", List.of("held tenant")),
            Map.entry("AWS::SSM::PatchBaseline", List.of("configuration")),
            Map.entry("AWS::SSO::PermissionSet", List.of("permissionSet")),
            // Users name the attributes.
            Map.entry("AWS::ServiceDiscovery::Instance", List.of()));
    private static final List<String> HELD = List.of("held");

    private static final Pattern TAGS = Pattern.compile("(?i)tag.*|.*tags|.*tagkeys");
    private static final Set<String> CONDITION = Set.of("status", "state", "version", "generation", "lastModified",
            "lastModifiedDate", "lastUpdatedTime", "updatedAt", "dateUpdated", "Status", "VersionId",
            "LastModifiedTime", "LastUpdateTimestamp");
    private static final String ALONE = "alone";
    private static final String REST = "the rest";

    private final Map<String, String> requests = new HashMap<>();
    private final Set<List<String>> holders = new HashSet<>();

    UndoneTogether(String resourceType) {
        for (String request : APART.getOrDefault(resourceType, List.of())) {
            for (String member : request.split(" ")) {
                requests.put(member, request);
            }
        }
        for (String holder : HOLDERS.getOrDefault(resourceType, HELD)) {
            List<String> path = List.of(holder.split(" "));
            IntStream.rangeClosed(1, path.size()).forEach(length -> holders.add(path.subList(0, length)));
        }
    }

    /** The paths of what {@code changed}, and of the other settings of the requests that write it. */
    Set<List<String>> with(Collection<List<String>> changed, JsonNode before, JsonNode now) {
        Set<List<String>> paths = new LinkedHashSet<>(changed);
        Set<String> written = changed.stream().map(path -> request(path, before, now)).collect(Collectors.toSet());
        written.remove(ALONE);
        add(before, now, List.of(), written, paths);
        return paths;
    }

    private void add(JsonNode before, JsonNode now, List<String> path, Set<String> written,
                     Set<List<String>> paths) {
        Set<String> names = new TreeSet<>(before.propertyNames());
        names.addAll(now.propertyNames());
        for (String name : names) {
            List<String> member = ChangedMembers.member(path, name);
            JsonNode former = before.path(name);
            JsonNode present = now.path(name);
            if (holders.contains(member) && former.isObject() && present.isObject()) {
                add(former, present, member, written, paths);
            } else if (written.contains(writing(member, former, present))) {
                paths.add(member);
            }
        }
    }

    /** What writes the setting that {@code path} leads to or into. */
    private String request(List<String> path, JsonNode before, JsonNode now) {
        JsonNode former = before;
        JsonNode present = now;
        for (int length = 1; length <= path.size(); length++) {
            List<String> member = path.subList(0, length);
            former = former.path(member.getLast());
            present = present.path(member.getLast());
            if (!holders.contains(member)) {
                return writing(member, former, present);
            }
        }
        return REST;
    }

    /** What writes the setting {@code member} leads to, which was {@code former} and is {@code present}. */
    private String writing(List<String> member, JsonNode former, JsonNode present) {
        String name = member.getLast();
        String request = requests.getOrDefault(String.join("/", member), requests.get(name));
        if (request != null) {
            return request;
        }
        if (TAGS.matcher(name).matches()
                || CONDITION.contains(name) && !former.isContainer() && !present.isContainer()) {
            return ALONE;
        }
        return REST;
    }
}
