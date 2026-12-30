package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.bcmdataexports.BcmDataExportsService;
import io.floci.aws.services.bcmdataexports.BcmDataExportsStoredResourceArns;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreStoredResourceArns;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreTagHandler;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.RedshiftStoredResourceArns;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.services.wafv2.WafV2StoredResourceArns;
import io.floci.aws.testing.CfnStackWaits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a stack operation needs of a resource's handler, decided over the generated tables. */
class CfnHandlerAccessTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE_BUCKET = "AWS::S3Tables::TableBucket";
    private static final String NAMESPACE = "AWS::S3Tables::Namespace";
    private static final String WEB_ACL = "AWS::WAFv2::WebACL";
    private static final String IP_SET = "AWS::WAFv2::IPSet";
    private static final String RULES = "AWS::APS::RuleGroupsNamespace";
    private static final String UNTAGGED = "{\"Name\": \"blocked\", \"Scope\": \"REGIONAL\"}";
    private static final String EXPORT = "AWS::BCMDataExports::Export";
    private static final String BUCKET = "arn:aws:s3tables:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":bucket/";
    private static final Map<String, List<String>> RED = Map.of("aws:RequestTag/team", List.of("red"));
    private static final List<String> TAG_KEYS = List.of("aws:TagKeys");
    private static final String ACL = "arn:aws:wafv2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":regional/webacl/";

    @Test
    void aCreateNeedsTheActionThatMakesTheResource() {
        AwsException refused = assertRefused(() -> create(statement("Allow", "s3tables:PutTableBucketEncryption"),
                TABLE_BUCKET, "{\"TableBucketName\": \"sales\"}"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("is not authorized to perform: s3tables:CreateTableBucket"),
                refused.getMessage());
        assertDoesNotThrow(() -> create(statement("Allow", "s3tables:CreateTableBucket"), TABLE_BUCKET,
                "{\"TableBucketName\": \"sales\"}"));
    }

    @Test
    void aPolicyOnAnotherResourceThanTheTemplateNamesAllowsNothing() {
        String namespace = "{\"TableBucketARN\": \"" + BUCKET + "sales\", \"Namespace\": \"eu\"}";

        assertDoesNotThrow(() -> create(on("Allow", "s3tables:CreateNamespace", BUCKET + "sales"), NAMESPACE,
                namespace));
        assertRefused(() -> create(on("Allow", "s3tables:CreateNamespace", BUCKET + "other"), NAMESPACE, namespace));
    }

    /**
     * The name CloudFormation gives a resource has no colon, so an Allow on another type in any Region and account is
     * none for a resource its template gives no name.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ElastiCache::ReplicationGroup | elasticache:CreateReplicationGroup | {"CacheSubnetGroupName": "s"} \
            | arn:aws:elasticache:*:*:subnetgroup:* | arn:aws:elasticache:*:*:replicationgroup:
            ElastiCache::ReplicationGroup | elasticache:CreateReplicationGroup | {} \
            | arn:aws:elasticache:*:*:subnetgroup:* | arn:aws:elasticache:*:*:replicationgroup:
            RDS::DBInstance | rds:CreateDBInstance | {"DBSubnetGroupName": "s"} \
            | arn:aws:rds:*:*:subgrp:* | arn:aws:rds:*:*:db:
            SageMaker::Endpoint | sagemaker:CreateEndpoint | {"EndpointConfigName": "c"} \
            | arn:aws:sagemaker:*:*:endpoint-config/* | arn:aws:sagemaker:*:*:endpoint/
            """)
    void anAllowOnAnotherTypeMakesNoResourceWithoutAName(String type, String action, String properties, String other,
                                                         String made) {
        String resource = "AWS::" + type;
        String onOther = on("Allow", action, other);

        AwsException refused = assertRefused(() -> create(onOther, resource, properties));
        assertTrue(refused.getMessage().contains("is not authorized to perform: " + action), refused.getMessage());
        assertDoesNotThrow(() -> create(onOther + "," + on("Allow", action, made + "team-*"), resource, properties));
        assertRefused(() -> create(statement("Allow", action) + "," + on("Deny", action, made + "*"), resource,
                properties));
        assertDoesNotThrow(() -> create(statement("Allow", action) + "," + on("Deny", action, made + "team-*"),
                resource, properties));
    }

    /** What a create names inside a structure of its request is what the template gives in the structure of a property. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Bedrock::ApplicationInferenceProfile | bedrock:CreateInferenceProfile | {"InferenceProfileName": "p", \
            "ModelSource": {"CopyFrom": "%s"}} | arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-micro-v1:0
            APS::Scraper | aps:CreateScraper | {"Source": {"EksConfiguration": {"ClusterArn": "%s"}}} \
            | arn:aws:eks:us-east-1:000000000000:cluster/orders
            APS::Scraper | aps:CreateScraper | {"Destination": {"AmpConfiguration": {"WorkspaceArn": "%s"}}} \
            | arn:aws:aps:us-east-1:000000000000:workspace/ws-1
            SES::ConfigurationSet | ses:CreateConfigurationSet | {"ArchivingOptions": {"ArchiveArn": "%s"}} \
            | arn:aws:ses:us-east-1:000000000000:mailmanager-archive/a-1
            Batch::JobQueue | batch:CreateJobQueue | {"JobQueueName": "q", "ComputeEnvironmentOrder": [\
            {"ComputeEnvironment": "arn:aws:batch:us-east-1:000000000000:compute-environment/first"}, \
            {"ComputeEnvironment": "%s"}]} | arn:aws:batch:us-east-1:000000000000:compute-environment/second
            DataSync::LocationNFS | datasync:CreateLocationNfs | {"OnPremConfig": {"AgentArns": ["%s"]}} \
            | arn:aws:datasync:us-east-1:000000000000:agent/agent-1
            EC2::Instance | ec2:RunInstances | {"BlockDeviceMappings": [{"DeviceName": "/dev/sda1"}, \
            {"Ebs": {"SnapshotId": "snap-1"}}]} | arn:aws:ec2:us-east-1::snapshot/snap-1
            EC2::Instance | ec2:RunInstances | {"NetworkInterfaces": [{"DeviceIndex": "0", "SubnetId": "subnet-1"}]} \
            | arn:aws:ec2:us-east-1:000000000000:subnet/subnet-1
            EC2::Instance | ec2:RunInstances | {"NetworkInterfaces": [{"DeviceIndex": "0", "GroupSet": ["sg-1"]}]} \
            | arn:aws:ec2:us-east-1:000000000000:security-group/sg-1
            EC2::NetworkInterface | ec2:CreateNetworkInterface | {"SubnetId": "subnet-1", "GroupSet": ["sg-1"]} \
            | arn:aws:ec2:us-east-1:000000000000:security-group/sg-1
            Glue::Database | glue:CreateDatabase | {"DatabaseInput": {"Name": "sales"}} \
            | arn:aws:glue:us-east-1:000000000000:database/sales
            Glue::Database | glue:CreateDatabase | {"DatabaseName": "sales", "DatabaseInput": {}} \
            | arn:aws:glue:us-east-1:000000000000:database/sales
            ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer \
            | {"Name": "edge", "Type": "network"} \
            | arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/edge/*
            Glue::SchemaVersion | glue:RegisterSchemaVersion \
            | {"Schema": {"RegistryName": "main", "SchemaName": "orders"}} \
            | arn:aws:glue:us-east-1:000000000000:registry/main
            Glue::Schema | glue:CreateSchema | {"Name": "orders", "Registry": {"Name": "main"}} \
            | arn:aws:glue:us-east-1:000000000000:registry/main
            CodePipeline::Webhook | codepipeline:PutWebhook | {"Name": "push", "TargetPipeline": "orders"} \
            | arn:aws:codepipeline:us-east-1:000000000000:orders
            Bedrock::Guardrail | bedrock:CreateGuardrail | {"CrossRegionConfig": {"GuardrailProfileArn": "%s"}} \
            | arn:aws:bedrock:us-east-1:000000000000:guardrail-profile/us.guardrail.v1:0
            EC2::VPNConnection | ec2:CreateVpnConnection | {"TransportTransitGatewayAttachmentId": "tgw-attach-1"} \
            | arn:aws:ec2:us-east-1:000000000000:transit-gateway-attachment/tgw-attach-1
            Neptune::DBParameterGroup | rds:CreateDBParameterGroup | {"Name": "graph"} \
            | arn:aws:rds:us-east-1:000000000000:pg:graph
            FIS::ExperimentTemplate | fis:CreateExperimentTemplate | {"Actions": {\
            "wait": {"ActionId": "aws:fis:wait"}, "stop": {"ActionId": "aws:ec2:stop-instances"}}} \
            | arn:aws:fis:us-east-1:000000000000:action/aws:ec2:stop-instances
            """)
    void aCreateIsCheckedOnTheResourceAStructureOfTheTemplateNames(String type, String action, String properties,
                                                                   String named) {
        String template = properties.formatted(named);
        String all = statement("Allow", action) + ",";

        assertDoesNotThrow(() -> create(all + on("Deny", action, named + "-other"), "AWS::" + type, template));
        assertTrue(assertRefused(() -> create(all + on("Deny", action, named), "AWS::" + type, template)).getMessage()
                .contains(named));
    }

    /** An account the template names beside a name owns what is checked; that account's catalog takes a policy of it. */
    @Test
    void aCreateIsCheckedInTheAccountTheTemplateNames() {
        String others = ":us-east-1:111122223333:";
        String snapshot = "arn:aws:redshift" + others + "snapshot:prod/nightly";
        String restore = "redshift:RestoreFromClusterSnapshot";
        Consumer<String> restored = statements -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements),
                new RedshiftStoredResourceArns(mock(RedshiftService.class)))).requireCreate("AWS::Redshift::Cluster",
                JacksonConfig.jsonMapper().readTree("""
                        {"SnapshotIdentifier": "nightly", "SnapshotClusterIdentifier": "prod",
                        "OwnerAccount": "111122223333"}"""), UnaryOperator.identity(), null, REGION);

        assertDoesNotThrow(() -> restored.accept(statement("Allow", restore)));
        assertTrue(assertRefused(() -> restored.accept(statement("Allow", restore) + "," + on("Deny", restore,
                snapshot))).getMessage().contains(snapshot));
        assertTrue(assertRefused(() -> create(statement("Allow", "glue:CreateDatabase"), "AWS::Glue::Database",
                "{\"CatalogId\": \"111122223333\", \"DatabaseInput\": {\"Name\": \"sales\"}}")).getMessage()
                .contains("arn:aws:glue" + others));
    }

    /** What a property names that a create needs a request of its own for is what that request is checked on too. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            EC2::Instance | ec2:AttachVolume | {"Volumes": [{"VolumeId": "vol-1"}, {"VolumeId": "%s"}]} | volume/vol-2
            Kinesis::Stream | kinesis:StartStreamEncryption \
            | {"Name": "clicks", "StreamEncryption": {"EncryptionType": "KMS", "KeyId": "%s"}} | key/k-1
            AmazonMQ::Broker | ram:AssociateResourceShare \
            | {"BrokerName": "orders", "ResourceShareArns": ["arn:aws:ram:us-east-1:000000000000:resource-share/%s"]} \
            | resource-share/s-1
            SES::Tenant | ses:CreateTenantResourceAssociation | {"TenantName": "acme", "ResourceAssociations": [\
            {"ResourceArn": "arn:aws:ses:us-east-1:000000000000:template/%s"}]} | template/welcome
            """)
    void aCreatesFurtherRequestIsCheckedOnWhatItsPropertyNames(String type, String action, String properties,
                                                               String named) {
        String template = properties.formatted(named.split("/")[1]);
        String all = statement("Allow", "*") + ",";

        assertDoesNotThrow(() -> create(all + on("Deny", action, "arn:aws:*:" + named + "-other"), "AWS::" + type,
                template));
        assertTrue(assertRefused(() -> create(all + on("Deny", action, "arn:aws:*:" + named), "AWS::" + type, template))
                .getMessage().contains(named));
    }

    /** A further request needs the right to the resource and to what its property names, and to nothing else. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Backup::LogicallyAirGappedBackupVault | backup:CreateLogicallyAirGappedBackupVault \
            | backup:PutBackupVaultNotifications | {"BackupVaultName": "orders", "Notifications": \
            {"SNSTopicArn": "arn:aws:sns:us-east-1:000000000000:jobs", "BackupVaultEvents": ["COPY_JOB_FAILED"]}} \
            | backup-vault:orders | backup-vault:orders
            SES::Tenant | ses:CreateTenant | ses:CreateTenantResourceAssociation \
            | {"TenantName": "acme", "ResourceAssociations": [\
            {"ResourceArn": "arn:aws:ses:us-east-1:000000000000:template/welcome"}]} | tenant/acme/* | template/welcome
            Lambda::Alias | lambda:CreateAlias | lambda:PutProvisionedConcurrencyConfig \
            | {"FunctionName": "web", "Name": "live", "FunctionVersion": "1", \
            "ProvisionedConcurrencyConfig": {"ProvisionedConcurrentExecutions": 1}} \
            | function:web:live | function:web:live
            Lambda::Version | lambda:PublishVersion | lambda:PutProvisionedConcurrencyConfig \
            | {"FunctionName": "web", "ProvisionedConcurrencyConfig": {"ProvisionedConcurrentExecutions": 1}} \
            | function:web:* | function:web:*
            CodePipeline::Pipeline | codepipeline:CreatePipeline | codepipeline:DisableStageTransition \
            | {"Name": "orders", "DisableInboundStageTransitions": [{"StageName": "Build"}, {"StageName": "Ship"}]} \
            | orders/Build | orders/Ship
            """)
    void aCreatesFurtherRequestNeedsNoRightToAnythingElse(String type, String create, String action, String properties,
                                                          String made, String named) {
        String arn = "arn:aws:" + action.substring(0, action.indexOf(':')) + ":us-east-1:000000000000:";
        String mayCreate = statement("Allow", create);

        assertDoesNotThrow(() -> create(mayCreate + "," + on("Allow", action, arn + made) + ","
                + on("Allow", action, arn + named), "AWS::" + type, properties));
        for (String missing : List.of(made, named)) {
            String rest = missing.equals(made) ? named : made;
            String other = missing.replaceFirst("([:/]\\*)?$", "-other$1");
            assertRefused(() -> create(mayCreate + "," + on("Allow", action, arn + other)
                    + (rest.equals(missing) ? "" : "," + on("Allow", action, arn + rest)), "AWS::" + type, properties));
        }
    }

    @Test
    void aNewWorkspacesTagsAreCheckedWhereTheCreateRequestsAre() {
        String type = "AWS::APS::Workspace";
        String tagged = "{\"Tags\": [{\"Key\": \"team\", \"Value\": \"metrics\"}]}";
        String create = statement("Allow", "aps:CreateWorkspace") + ",";
        String arn = "arn:aws:aps:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";

        assertDoesNotThrow(() -> create(create + on("Allow", "aps:TagResource", arn + "/workspaces"), type, tagged));
        assertRefused(() -> create(create + on("Allow", "aps:TagResource", arn + "workspace/*"), type, tagged));
    }

    /** The template names the workspace by its ARN and the request by its ID, which the rule group's ARN has too. */
    @Test
    void theIdOfWhatAResourceIsPartOfIsReadFromTheArnTheTemplateGives() {
        String arn = "arn:aws:aps:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String rules = """
                {"Workspace": "%sworkspace/ws-1", "Name": "rules", "Data": "groups: []"}""".formatted(arn);
        String create = "aps:CreateRuleGroupsNamespace";

        assertDoesNotThrow(() -> create(on("Allow", create, arn + "rulegroupsnamespace/ws-1/rules"), RULES, rules));
        assertRefused(() -> create(on("Allow", create, arn + "rulegroupsnamespace/ws-2/rules"), RULES, rules));
        assertRefused(() -> create(statement("Allow", create) + ","
                + on("Deny", create, arn + "rulegroupsnamespace/ws-1/*"), RULES, rules));
        String foreign = rules.replace(CfnResourceAccesses.ACCOUNT, "999999999999");
        assertRefused(() -> create(on("Allow", create, arn + "rulegroupsnamespace/ws-1/rules"), RULES, foreign));
    }

    /** The request names a multi-Region cluster too, whose ARN has a {@code ClusterName} as the cluster's has. */
    @Test
    void aClusterIsDeletedByWhoMayDeleteItAlone() {
        String arn = "arn:aws:memorydb:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":cluster/";

        assertDoesNotThrow(() -> deleteCluster(on("Allow", "memorydb:DeleteCluster", arn + "orders"), arn + "orders"));
        assertRefused(() -> deleteCluster(on("Allow", "memorydb:DeleteCluster", arn + "other"), arn + "orders"));
    }

    /**
     * Another service's ARN identifies a credential provider, so the name its template gave says which one it is. A
     * change of the provider is asked on the token vault it is kept in too, and one of its tags is not.
     */
    @ParameterizedTest
    @CsvSource({"ApiKeyCredentialProvider, ApiKeyCredentialProvider",
            "OAuth2CredentialProvider, Oauth2CredentialProvider"})
    void aCredentialProviderIsChangedOnlyByWhoMayChangeThatOne(String name, String api) {
        String type = "AWS::BedrockAgentCore::" + name;
        String path = CfnResourceAccesses.ACCOUNT + ":token-vault/default/" + name.toLowerCase(Locale.ROOT) + "/";
        String id = "arn:aws:acps:us-east-1:" + path + "crm";
        BedrockAgentCoreStoredResourceArns stored = new BedrockAgentCoreStoredResourceArns(
                mock(BedrockAgentCoreTagHandler.class), new RegionResolver(REGION, CfnResourceAccesses.ACCOUNT));
        String arn = "arn:aws:bedrock-agentcore:us-east-1:" + path;
        Map<String, String> held = held(type, id, Map.of("CredentialProviderArn", id),
                JacksonConfig.jsonMapper().createObjectNode().put("Name", "crm"));
        Map.of(Work.UPDATE, "Update" + api, Work.DELETE, "Delete" + api, Work.TAG, "TagResource",
                Work.UNTAG, "UntagResource").forEach((work, operation) -> {
            String action = "bedrock-agentcore:" + operation;
            Function<String, Optional<String>> refusal = statements -> new CfnHandlerAccess(
                    CfnResourceAccesses.enforcing(policy(statements), stored)).refusal(type, work, id, held, REGION);
            String vault = arn.substring(0, arn.indexOf("/default/")) + "/default";
            String inVault = "," + on("Allow", action, vault);

            assertEquals(Optional.empty(), refusal.apply(on("Allow", action, arn + "crm") + inVault), operation);
            assertTrue(refusal.apply(on("Allow", action, arn + "other") + inVault).orElse("")
                    .contains(arn + "crm"), operation);
            Optional<String> outside = refusal.apply(on("Allow", action, arn + "crm"));
            assertEquals(work == Work.UPDATE || work == Work.DELETE, outside.isPresent(), operation);
            assertTrue(outside.orElse(vault + " because").contains(vault + " because"), operation);
        });
    }

    private static void deleteCluster(String statements, String arn) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireChange("AWS::MemoryDB::Cluster",
                List.of(Work.DELETE), null, UnaryOperator.identity(), "orders", Map.of("ARN", arn), REGION);
    }

    /** The ARN the stack holds of a resource decides, and where it holds none nothing is refused for it. */
    @ParameterizedTest
    @CsvSource({"portal/*, true", "portal/a1b2, true", "portal/c3d4, false", "other/*, false"})
    void aDeleteIsDecidedOnTheArnTheStackHolds(String resource, boolean allowed) {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "wafv2:DeleteWebACL", ACL + resource)),
                new WafV2StoredResourceArns(mock(WafV2Service.class))));

        Optional<String> refusal = access.refusal(WEB_ACL, Work.DELETE, "portal|a1b2|REGIONAL",
                Map.of("Arn", ACL + "portal/a1b2"), REGION);

        assertEquals(allowed, refusal.isEmpty(), refusal::toString);
        assertEquals(Optional.empty(),
                access.refusal(WEB_ACL, Work.DELETE, "portal", Map.of(), REGION));
    }

    /** Tags are changed by a resource's ARN, and the stack knows some only by name. */
    @ParameterizedTest
    @CsvSource({"Glue::Job, glue, job/", "Athena::WorkGroup, athena, workgroup/",
            "FIS::ExperimentTemplate, fis, experiment-template/", "SES::ConfigurationSet, ses, configuration-set/"})
    void aNamedResourceIsTaggedOnlyByWhoMayTagThatOne(String type, String service, String prefix) {
        String arn = "arn:aws:" + service + ":us-east-1:" + CfnResourceAccesses.ACCOUNT + ":" + prefix;
        for (Work work : List.of(Work.TAG, Work.UNTAG)) {
            String action = service + ":" + (work == Work.TAG ? "TagResource" : "UntagResource");
            Function<String, Optional<String>> refusal = resource -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                    policy(on("Allow", action, resource)))).refusal("AWS::" + type, work, "orders", Map.of(), REGION);

            assertEquals(Optional.empty(), refusal.apply(arn + "orders"));
            assertTrue(refusal.apply(arn + "other").orElse("").contains(arn + "orders"), type + " " + work);
        }
    }

    /** A backup selection's own ID does not name the plan that AWS checks its delete on. */
    @Test
    void aDeleteIsDecidedOnWhatTheStackHoldsBesideTheIdentifier() {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "backup:DeleteBackupSelection",
                        "arn:aws:backup:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":backup-plan:daily"))));
        String selection = "AWS::Backup::BackupSelection";

        assertEquals(Optional.empty(), access.refusal(selection, Work.DELETE, "s1", Map.of("BackupPlanId", "daily"),
                REGION));
        assertTrue(access.refusal(selection, Work.DELETE, "s1", Map.of("BackupPlanId", "weekly"), REGION).isPresent());
        assertEquals(Optional.empty(), access.refusal(selection, Work.DELETE, "s1", Map.of(), REGION));
    }

    /** A client's ID is not the ID of its user pool, which only the template tells. */
    @Test
    void aChildIsNotTakenForWhatItIsPartOf() {
        String client = "AWS::Cognito::UserPoolClient";
        String pools = "arn:aws:cognito-idp:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":userpool/";
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "cognito-idp:*", pools + "us-east-1_office"))));

        assertEquals(Optional.empty(), access.refusal(client, Work.DELETE, "c1", Map.of("ClientId", "c1"), REGION));
        assertDoesNotThrow(() -> changeClient(access, "us-east-1_office"));
        AwsException refused = assertRefused(() -> changeClient(access, "us-east-1_home"));
        assertTrue(refused.getMessage().contains(pools + "us-east-1_home"), refused.getMessage());
    }

    /** A delete has no template, so what that said of the parent is kept with the resource. */
    @Test
    void aChildIsDeletedOnlyFromTheParentItsTemplateNamed() {
        String client = "AWS::Cognito::UserPoolClient";
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(on("Allow",
                "cognito-idp:*", "arn:aws:cognito-idp:us-east-1:" + CfnResourceAccesses.ACCOUNT
                        + ":userpool/us-east-1_office"))));

        for (String pool : List.of("us-east-1_office", "us-east-1_home")) {
            Map<String, String> held = held(client, "c1", Map.of("ClientId", "c1"),
                    JacksonConfig.jsonMapper().createObjectNode().put("UserPoolId", pool));
            assertEquals("{\"UserPoolId\":\"" + pool + "\"}", held.get(CfnHandlerAccess.IDENTIFIER_ATTR));
            assertEquals(pool.endsWith("home"),
                    access.refusal(client, Work.DELETE, "c1", held, REGION).isPresent(), pool);
        }
        assertEquals(Map.of(), held(TABLE_BUCKET, "sales", Map.of(), JacksonConfig.jsonMapper().createObjectNode()
                .put("TableBucketName", "sales")));
    }

    /** A template may name another resource by a property that the service assigns, which this one is not. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "AWS::AppSync::GraphQLApi | UPDATE | ApiId | Arn | arn:aws:appsync:us-east-1:000000000000:apis/",
            "AWS::Backup::RestoreTestingPlan | TAG | RestoreTestingPlanArn | RestoreTestingPlanArn"
                    + " | arn:aws:backup:us-east-1:000000000000:restore-testing-plan:",
            "AWS::Backup::RestoreTestingPlan | UNTAG | RestoreTestingPlanArn | RestoreTestingPlanArn"
                    + " | arn:aws:backup:us-east-1:000000000000:restore-testing-plan:",
            "AWS::CloudFront::VpcOrigin | TAG | Arn | Arn | arn:aws:cloudfront::000000000000:vpcorigin/",
            "AWS::EC2::Snapshot | TAG | SnapshotId | Arn | arn:aws:ec2:us-east-1::snapshot/",
            "AWS::EC2::VPC | UPDATE | VpcId | VpcId | arn:aws:ec2:us-east-1:000000000000:vpc/"})
    void aChangeIsDecidedOnTheResourcesOwnIdWhateverItsTemplateSays(String type, Work work, String property,
                                                                    String identifier, String arn) {
        boolean named = property.endsWith("Arn");
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode()
                .put(property, named ? arn + "other" : "other");
        Map<String, String> held = new HashMap<>(Map.of(property, named ? arn + "mine" : "mine"));
        held.put(identifier, identifier.endsWith("Arn") ? arn + "mine" : "mine");
        Consumer<String> change = resource -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", type.split("::")[1].toLowerCase(Locale.ROOT) + ":*", resource)))).requireChange(type,
                List.of(work), template, UnaryOperator.identity(), held.get(identifier), held, REGION);

        assertDoesNotThrow(() -> change.accept(arn + "mine"));
        AwsException refused = assertRefused(() -> change.accept(arn + "other"));
        assertTrue(refused.getMessage().contains(arn + "mine"), refused.getMessage());
    }

    /** A stack made earlier may have kept such a property as its template gave it. */
    @Test
    void aDeleteIsDecidedOnTheResourcesOwnIdWhateverWasKeptForIt() {
        String routes = "arn:aws:apigateway:us-east-1::/apis/api1/routes/";
        Map<String, String> held = Map.of(CfnHandlerAccess.IDENTIFIER_ATTR,
                "{\"ApiId\":\"api1\",\"RouteId\":\"other\"}");

        for (String route : List.of("mine", "other")) {
            CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                    on("Allow", "apigateway:DELETE", routes + route))));
            assertEquals("other".equals(route), access.refusal("AWS::ApiGatewayV2::Route", Work.DELETE, "mine", held,
                    REGION).isPresent(), route);
        }
    }

    /** What the stack keeps with a resource whose template is {@code template}. */
    private static Map<String, String> held(String type, String physicalId, Map<String, String> attributes,
                                            ObjectNode template) {
        StackResource resource = new StackResource();
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        resource.getAttributes().putAll(attributes);
        CfnHandlerAccess.keep(resource, CfnHandlerAccess.told(type, template, UnaryOperator.identity()));
        return resource.getAttributes();
    }

    /** The right to make a cluster is none to read a snapshot of another one into it, and the other way round. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            AWS::DocDB::DBCluster; SnapshotIdentifier; rds:RestoreDBClusterFromSnapshot; rds:CreateDBCluster
            AWS::DocDB::DBCluster; StorageType; rds:CreateDBCluster; rds:RestoreDBClusterFromSnapshot
            AWS::Neptune::DBCluster; SnapshotIdentifier; rds:RestoreDBClusterFromSnapshot; rds:CreateDBCluster
            AWS::RDS::DBCluster; SnapshotIdentifier; rds:RestoreDBClusterFromSnapshot; rds:CreateDBCluster
            AWS::RDS::DBCluster; SourceDBClusterIdentifier; rds:RestoreDBClusterToPointInTime; rds:CreateDBCluster
            AWS::RDS::DBInstance; DBSnapshotIdentifier; rds:RestoreDBInstanceFromDBSnapshot; rds:CreateDBInstance
            AWS::RDS::DBInstance; SourceDBInstanceIdentifier; rds:CreateDBInstanceReadReplica; rds:CreateDBInstance
            AWS::RDS::DBInstance; SourceDbiResourceId; rds:RestoreDBInstanceToPointInTime; rds:CreateDBInstance
            AWS::RDS::DBInstance; Engine; rds:CreateDBInstance; rds:RestoreDBInstanceFromDBSnapshot
            AWS::Redshift::Cluster; SnapshotIdentifier; redshift:RestoreFromClusterSnapshot; redshift:CreateCluster
            AWS::EC2::KeyPair; PublicKeyMaterial; ec2:ImportKeyPair; ec2:CreateKeyPair
            AWS::EC2::KeyPair; KeyType; ec2:CreateKeyPair; ec2:ImportKeyPair
            AWS::EC2::EIP; Domain; ec2:AllocateAddress; ec2:AssociateAddress
            """)
    void whatATemplateMakesAResourceFromSaysWhichActionItNeeds(String type, String property, String needed,
                                                               String other) {
        String template = "{\"" + property + "\": \"one\"}";

        assertDoesNotThrow(() -> create(statement("Allow", needed), type, template));
        AwsException refused = assertRefused(() -> create(statement("Allow", other), type, template));
        assertTrue(refused.getMessage().contains(needed), refused.getMessage());
    }

    /** The source of a read replica is that of a restore where the template gives the time to restore. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            "RestoreTime": "2026-01-01T00:00:00Z"; true
            "UseLatestRestorableTime": true; true
            "UseLatestRestorableTime": "False"; false
            "RestoreTime": " "; false
            "UseLatestRestorableTime": false; false
            """)
    void aTimeToRestoreMakesTheSourceNoneOfAReadReplica(String property, boolean restores) {
        String type = "AWS::RDS::DBInstance";
        String template = "{\"SourceDBInstanceIdentifier\": \"one\", " + property + "}";
        String replica = statement("Allow", "rds:CreateDBInstanceReadReplica");
        String restore = statement("Allow", "rds:RestoreDBInstanceToPointInTime");

        assertDoesNotThrow(() -> create(restores ? restore : replica, type, template));
        assertRefused(() -> create(restores ? replica : restore, type, template));
    }

    /** What a template says of a database is what the policy of the caller compares, as in a direct request. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            RDS::DBInstance; "Engine": "mysql", "DBInstanceClass": "db.t3.micro"; true
            RDS::DBInstance; "Engine": "mysql", "DBInstanceClass": "db.r5.large"; false
            RDS::DBInstance; "Engine": "postgres", "DBInstanceClass": "db.t3.micro"; false
            RDS::DBInstance; "Engine": "mysql", "DBInstanceClass": "db.t3.micro", "MultiAZ": true; false
            RDS::DBInstance; "Engine": "mysql", "DBInstanceClass": "db.t3.micro", "AllocatedStorage": "200"; false
            RDS::DBInstance; "Engine": "mysql", "DBInstanceClass": "db.t3.micro", "Iops": 4000; false
            DocDB::DBInstance; "DBInstanceClass": "db.t3.micro"; true
            DocDB::DBInstance; "DBInstanceClass": "db.r5.large"; false
            Neptune::DBInstance; "DBInstanceClass": "db.t3.micro"; true
            Neptune::DBInstance; "DBInstanceClass": "db.r5.large"; false
            """)
    void theDatabaseATemplateAsksForIsWhatAPolicyCompares(String type, String properties, boolean allowed) {
        String statements = """
                {"Effect": "Allow", "Action": "rds:CreateDBInstance", "Resource": "*",
                 "Condition": {"StringEquals": {"rds:DatabaseClass": "db.t3.micro"},
                               "StringEqualsIfExists": {"rds:DatabaseEngine": ["mysql", "docdb", "neptune"]},
                               "BoolIfExists": {"rds:MultiAz": "false"},
                               "NumericLessThanEqualsIfExists": {"rds:StorageSize": "100", "rds:Piops": "3000"}}}""";
        Executable create = () -> create(statements, "AWS::" + type, "{" + properties + "}");

        if (allowed) {
            assertDoesNotThrow(create);
        } else {
            assertRefused(create);
        }
    }

    /** A type of a service with one engine has no property for it, and its request gives the engine all the same. */
    @ParameterizedTest
    @CsvSource({"DocDB, docdb, neptune", "Neptune, neptune, docdb"})
    void theEngineOfAServiceThatHasOneIsCompared(String service, String engine, String other) {
        String statements = """
                {"Effect": "Allow", "Action": "rds:*", "Resource": "*"},
                {"Effect": "Deny", "Action": "rds:CreateDB*", "Resource": "*",
                 "Condition": {"StringEquals": {"rds:DatabaseEngine": "%s"}}}""";
        for (String type : List.of("DBInstance", "DBCluster")) {
            Executable refused = () -> create(statements.formatted(engine), "AWS::" + service + "::" + type, "{}");
            assertRefused(refused);
            assertDoesNotThrow(() -> create(statements.formatted(other), "AWS::" + service + "::" + type, "{}"));
        }
    }

    /** Of two sources the stack uses one, and the right to the other one is none to that. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            RDS::DBInstance; DBSnapshotIdentifier; one; RestoreDBInstanceFromDBSnapshot
            RDS::DBInstance; DBSnapshotIdentifier,SourceDBInstanceIdentifier; one; CreateDBInstanceReadReplica
            RDS::DBInstance; DBSnapshotIdentifier,SourceDBClusterIdentifier; one; CreateDBInstanceReadReplica
            RDS::DBInstance; SourceDBClusterIdentifier; one; CreateDBInstanceReadReplica
            RDS::DBInstance; SourceDBClusterIdentifier,RestoreTime; one; RestoreDBInstanceToPointInTime
            RDS::DBInstance; DBSnapshotIdentifier,RestoreTime; one; RestoreDBInstanceToPointInTime
            RDS::DBInstance; SourceDBInstanceIdentifier,SourceDbiResourceId; one; RestoreDBInstanceToPointInTime
            RDS::DBInstance; DBSnapshotIdentifier,SourceDBInstanceAutomatedBackupsArn; one; \
            RestoreDBInstanceToPointInTime
            RDS::DBInstance; DBSnapshotIdentifier; false; RestoreDBInstanceFromDBSnapshot
            RDS::DBCluster; SnapshotIdentifier; one; RestoreDBClusterFromSnapshot
            RDS::DBCluster; SnapshotIdentifier,SourceDBClusterIdentifier; one; RestoreDBClusterToPointInTime
            RDS::DBCluster; SnapshotIdentifier,SourceDbClusterResourceId; one; RestoreDBClusterToPointInTime
            DocDB::DBCluster; SnapshotIdentifier,SourceDBClusterIdentifier; one; RestoreDBClusterFromSnapshot
            Neptune::DBCluster; SnapshotIdentifier,SourceDBClusterIdentifier; one; RestoreDBClusterFromSnapshot
            """)
    void ofTwoSourcesTheOneTheStackUsesSaysWhichActionItNeeds(String type, String properties, String value,
                                                             String needed) {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        for (String property : properties.split(",")) {
            template.put(property, value);
        }
        List<String> others = Stream.of("CreateDBInstance", "CreateDBInstanceReadReplica", "CreateDBCluster",
                        "RestoreDBInstanceFromDBSnapshot", "RestoreDBInstanceToPointInTime",
                        "RestoreDBClusterFromSnapshot", "RestoreDBClusterToPointInTime")
                .filter(action -> !action.equals(needed)).map(action -> statement("Allow", "rds:" + action)).toList();

        assertDoesNotThrow(() -> create(statement("Allow", "rds:" + needed), "AWS::" + type, template.toString()));
        assertRefused(() -> create(String.join(",", others), "AWS::" + type, template.toString()));
    }

    /** Of what detaches a gateway, the action for the other kind does nothing to the one the template named. */
    @Test
    void aGatewayIsDetachedOnlyByWhoMayDetachThatOne() {
        String igw = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":internet-gateway/igw-";
        String vpc = on("Allow", "ec2:Detach*", "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":vpc/vpc-1");
        String type = "AWS::EC2::VPCGatewayAttachment";
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode().put("VpcId", "vpc-1")
                .put("InternetGatewayId", "igw-1");

        assertEquals(Optional.empty(), delete(type, template, vpc, on("Allow", "ec2:DetachInternetGateway", igw + 1)));
        assertTrue(delete(type, template, vpc, on("Allow", "ec2:DetachInternetGateway", igw + 2)).isPresent());
        assertTrue(delete(type, template, statement("Allow", "ec2:DetachVpnGateway")).isPresent());
        // A stack an older Floci made kept neither.
        assertEquals(Optional.empty(), delete(type, JacksonConfig.jsonMapper().createObjectNode(),
                statement("Allow", "ec2:DetachVpnGateway")));
    }

    /** What the request names beside the identifier is known from the template too. */
    @Test
    void aSelectionIsDeletedOnlyFromThePlanItsTemplateNamed() {
        String plan = "arn:aws:backup:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":backup-plan:";
        String type = "AWS::Backup::BackupSelection";
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode().put("BackupPlanId", "plan-1");

        assertEquals(Optional.empty(), delete(type, template, on("Allow", "backup:*", plan + "plan-1")));
        assertTrue(delete(type, template, on("Allow", "backup:*", plan + "plan-2")).isPresent());
    }

    private static Optional<String> delete(String type, ObjectNode template, String... statements) {
        return new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(String.join(",", statements)))).refusal(type,
                Work.DELETE, "one", held(type, "one", Map.of(), template), REGION);
    }

    /** The template of a version names its function, which the right to delete the version is none for. */
    @Test
    void aResourceWithAnArnIsDeletedByThatAndNotByWhatItIsPartOf() {
        String type = "AWS::Lambda::Version";
        String function = "arn:aws:lambda:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":function:web";
        Map<String, String> held = held(type, function + ":1", Map.of("Version", "1"),
                JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", "web"));

        assertEquals(Map.of("Version", "1"), held);
        assertEquals(Optional.empty(), delete(type, function + ":1", held, function + ":1"));
        assertTrue(delete(type, function + ":1", held, function).isPresent());
    }

    private static Optional<String> delete(String type, String physicalId, Map<String, String> held, String allowed) {
        return new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(on("Allow", "lambda:*", allowed)))).refusal(
                type, Work.DELETE, physicalId, held, REGION);
    }

    /** A delete does not say which cluster, group or function the resource is part of; the stack holds its ARN. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            AWS::ECS::Service; ecs:DeleteService; ecs; service/prod/web; %s
            AWS::Scheduler::Schedule; scheduler:DeleteSchedule; scheduler; schedule/reports/nightly; nightly
            AWS::Lambda::Permission; lambda:RemovePermission; lambda; function:web; %s|invoke
            """)
    void aResourceIsNotTakenForOneOfTheDefault(String type, String action, String service, String resource, String id) {
        String arn = "arn:aws:" + service + ":us-east-1:" + CfnResourceAccesses.ACCOUNT + ":" + resource;
        Map<String, String> held = id.contains("%s") ? Map.of() : Map.of("Arn", arn);

        CfnHandlerAccess allowed = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", action, arn))));
        assertEquals(Optional.empty(), allowed.refusal(type, Work.DELETE, id.formatted(arn), held, REGION));
        CfnHandlerAccess denied = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", action, "*") + "," + on("Deny", action, arn))));
        assertTrue(denied.refusal(type, Work.DELETE, id.formatted(arn), held, REGION).isPresent());
    }

    private static void changeClient(CfnHandlerAccess access, String userPool) {
        access.requireChange("AWS::Cognito::UserPoolClient", List.of(Work.UPDATE),
                JacksonConfig.jsonMapper().createObjectNode().put("UserPoolId", userPool), UnaryOperator.identity(),
                "c1", Map.of("ClientId", "c1"), REGION);
    }

    /** API Gateway's actions are the methods of its calls: a POST makes the API and a PUT under its tags tags it. */
    @Test
    void anApiIsMadeWithTheMethodOfTheCallAndTaggedWithThatOfAnother() {
        String apis = "arn:aws:apigateway:us-east-1::/";
        String type = "AWS::ApiGateway::RestApi";
        String made = on("Allow", "apigateway:POST", apis + "restapis");
        String tagged = "{\"Name\": \"a\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]}";

        create(made, type, "{\"Name\": \"a\"}");
        assertRefused(() -> create(on("Allow", "apigateway:POST", apis + "apis"), type, "{\"Name\": \"a\"}"));
        assertTrue(assertRefused(() -> create(made, type, tagged)).getMessage().contains("apigateway:PUT"));
        create(made + "," + on("Allow", "apigateway:PUT", apis + "tags/*"), type, tagged);
        assertRefused(() -> create(made, type, "{\"Name\": \"a\", \"Policy\": {}}"));
    }

    /** The policy of the API Gateway guide, for a REST API: its definition may disable what a property does not. */
    @Test
    void anApiIsMadeOnlyWithItsDefaultEndpointDisabled() {
        String policy = """
                {"Effect":"Allow","Action":["apigateway:PATCH","apigateway:POST","apigateway:PUT"],"Resource":"*",
                 "Condition":{"BoolIfExists":{"apigateway:Request/DisableExecuteApiEndpoint":true}}}""";
        String disabled = "{\"Name\": \"a\", \"DisableExecuteApiEndpoint\": %s}";
        for (String type : List.of("AWS::ApiGateway::RestApi", "AWS::ApiGatewayV2::Api")) {
            assertRefused(() -> create(policy, type, "{\"Name\": \"a\"}"));
            assertRefused(() -> create(policy, type, disabled.formatted(false)));
            assertDoesNotThrow(() -> create(policy, type, disabled.formatted(true)));
            assertDoesNotThrow(() -> create(policy, type, "{\"Name\": \"a\", \"Body\": {\"openapi\": \"3.0.1\"}}"));
        }
    }

    /** ImportApi, which takes the definition of an HTTP API, is a PUT and CreateApi a POST. */
    @Test
    void anHttpApiIsImportedWithTheMethodOfItsImport() {
        String type = "AWS::ApiGatewayV2::Api";
        String imported = "{\"Body\": {\"openapi\": \"3.0.1\"}}";
        assertDoesNotThrow(() -> create(statement("Allow", "apigateway:PUT"), type, imported));
        assertRefused(() -> create(statement("Allow", "apigateway:POST"), type, imported));
        assertRefused(() -> create(statement("Allow", "apigateway:PUT"), type, "{\"Name\": \"a\"}"));
    }

    @Test
    void aMethodWithoutAnAuthorizationIsMadeOnlyByWhoMayMakeOneOpen() {
        String policy = statement("Allow", "apigateway:*") + """
                ,{"Effect":"Deny","Action":"apigateway:*","Resource":"*","Condition":{
                 "ForAnyValue:StringEqualsIgnoreCase":{"apigateway:Request/RouteAuthorizationType":"NONE"}}}""";
        String method = "{\"RestApiId\": \"a1\", \"ResourceId\": \"r1\", \"HttpMethod\": \"GET\"%s}";
        String route = "{\"ApiId\": \"a1\", \"RouteKey\": \"GET /\"%s}";
        assertRefused(() -> create(policy, "AWS::ApiGateway::Method", method.formatted("")));
        assertRefused(() -> create(policy, "AWS::ApiGatewayV2::Route", route.formatted("")));
        String signed = ", \"AuthorizationType\": \"AWS_IAM\"";
        assertDoesNotThrow(() -> create(policy, "AWS::ApiGateway::Method", method.formatted(signed)));
        assertDoesNotThrow(() -> create(policy, "AWS::ApiGatewayV2::Route", route.formatted(signed)));
    }

    /** ECS Exec is off for a service that leaves it out, and its key says so, as for a direct CreateService. */
    @Test
    void aServiceIsMadeWithTheKeyOfEcsExecAlsoWhereItLeavesItOut() {
        String condition = """
                {"Effect": "%s", "Action": "ecs:CreateService", "Resource": "*",
                 "Condition": {"StringEquals": {"ecs:enable-execute-command": "false"}}}""";
        String allowed = condition.formatted("Allow");
        String denied = statement("Allow", "*") + "," + condition.formatted("Deny");
        String service = "{\"Cluster\": \"prod\", \"ServiceName\": \"orders\"%s}";
        String on = service.formatted(", \"EnableExecuteCommand\": true");
        String type = "AWS::ECS::Service";

        for (String off : List.of("", ", \"EnableExecuteCommand\": false")) {
            assertDoesNotThrow(() -> create(allowed, type, service.formatted(off)));
            assertRefused(() -> create(denied, type, service.formatted(off)));
        }
        assertRefused(() -> create(allowed, type, on));
        assertDoesNotThrow(() -> create(denied, type, on));
    }

    @Test
    void aClusterIsMadeWithTheKeyOfItsEphemeralStorage() {
        String allowed = """
                {"Effect": "Allow", "Action": "ecs:CreateCluster", "Resource": "*",
                 "Condition": {"StringEquals": {"ecs:fargate-ephemeral-storage-kms-key": "a1b2"}}}""";
        String cluster = "{\"ClusterName\": \"prod\", \"Configuration\": {\"ManagedStorageConfiguration\": "
                + "{\"FargateEphemeralStorageKmsKeyId\": \"%s\"}}}";

        assertDoesNotThrow(() -> create(allowed, "AWS::ECS::Cluster", cluster.formatted("a1b2")));
        assertRefused(() -> create(allowed, "AWS::ECS::Cluster", cluster.formatted("c3d4")));
    }

    /** The policies the AWS WAF guide gives: only the web ACL is named, and an API's own action on it lets it go. */
    @Test
    void anAssociationNeedsWhatTheGuidesPoliciesGive() {
        String stage = "arn:aws:apigateway:us-east-1::/restapis/a1/stages/prod";
        String association = "AWS::WAFv2::WebACLAssociation";
        String properties = "{\"ResourceArn\": \"" + stage + "\", \"WebACLArn\": \"" + ACL + "portal/a1b2\"}";

        assertDoesNotThrow(() -> create(on("Allow", "wafv2:AssociateWebACL", ACL + "*/*"), association, properties));
        assertRefused(() -> create(on("Allow", "wafv2:AssociateWebACL", ACL + "other/*"), association, properties));
        assertRefused(() -> create(statement("Allow", "apigateway:SetWebACL"), association, properties));
        String stages = "arn:aws:apigateway:*::/restapis/%s/stages/*";
        assertEquals(Optional.empty(), letGo(on("Allow", "apigateway:SetWebACL", stages.formatted("*")), stage));
        assertTrue(letGo(on("Allow", "apigateway:SetWebACL", stages.formatted("b2")), stage).isPresent());
        assertTrue(letGo(statement("Allow", "appsync:SetWebACL"), stage).isPresent());
        assertEquals(Optional.empty(), letGo(statement("Allow", "wafv2:DisassociateWebACL"), stage));
        assertTrue(letGo(statement("Allow", "cognito-idp:DisassociateWebACL"),
                "arn:aws:cognito-idp:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":userpool/us-east-1_a").isPresent());
    }

    /** A template gives what a rule uses as {@code Arn}, where the request has {@code ARN}. */
    @ParameterizedTest
    @CsvSource({"AWS::WAFv2::WebACL, WebACL, webacl", "AWS::WAFv2::RuleGroup, RuleGroup, rulegroup"})
    void whatTheRulesOfATemplateUseIsAskedForToo(String type, String name, String kind) {
        String scope = ACL.replace("webacl/", "");
        String set = scope + "ipset/office/c3d4";
        String properties = """
                {"Name": "portal", "Scope": "REGIONAL", "Rules": [{"Name": "office", "Statement": {"NotStatement":
                  {"Statement": {"IPSetReferenceStatement": {"Arn": "%s"}}}}}]}""".formatted(set);
        String create = "wafv2:Create" + name;
        String update = "wafv2:Update" + name;
        WafV2StoredResourceArns stored = new WafV2StoredResourceArns(mock(WafV2Service.class));
        Function<String, Executable> creating = statements -> () -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                policy(statements), stored)).requireCreate(type, JacksonConfig.jsonMapper().readTree(properties),
                UnaryOperator.identity(), Set.of(), REGION);
        Function<String, Executable> updating = statements -> () -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                policy(statements), stored)).requireChange(type, List.of(Work.UPDATE),
                JacksonConfig.jsonMapper().readTree(properties), UnaryOperator.identity(), "portal|a1b2|REGIONAL",
                Map.of("Arn", scope + kind + "/portal/a1b2"), REGION);

        for (Map.Entry<String, Function<String, Executable>> work : Map.of(create, creating, update, updating)
                .entrySet()) {
            String own = on("Allow", work.getKey(), scope + kind + "/portal/*");
            assertTrue(assertRefused(work.getValue().apply(own)).getMessage().contains(set), work.getKey());
            assertDoesNotThrow(work.getValue().apply(own + "," + on("Allow", work.getKey(), set)));
            assertRefused(work.getValue().apply(statement("Allow", "*") + "," + on("Deny", work.getKey(), set)));
            assertRefused(work.getValue().apply(on("Allow", work.getKey(), scope + kind + "/other/*") + ","
                    + on("Allow", work.getKey(), set)));
        }
    }

    /**
     * The query inside an export's structures names a table, which making and updating the export are checked on. One
     * is made by who may make every export, not by who may make one of them.
     */
    @Test
    void theTableAnExportsQuerySelectsFromIsAskedForToo() {
        String service = "arn:aws:bcm-data-exports:" + REGION + ":" + CfnResourceAccesses.ACCOUNT + ":";
        String table = service + "table/COST_AND_USAGE_REPORT";
        String arn = service + "export/costs-a1b2";
        String query = "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT";
        BcmDataExportsService exports = mock(BcmDataExportsService.class);
        when(exports.queriedTableArn(query, REGION)).thenReturn(Optional.of(table));
        JsonNode properties = JacksonConfig.jsonMapper().readTree(
                "{\"Export\": {\"Name\": \"costs\", \"DataQuery\": {\"QueryStatement\": \"" + query + "\"}}}");
        Function<String, CfnHandlerAccess> allowed = statements -> new CfnHandlerAccess(CfnResourceAccesses.enforcing(
                policy(statements), new BcmDataExportsStoredResourceArns(exports)));
        Consumer<String> creating = statements -> allowed.apply(statements).requireCreate(EXPORT, properties,
                UnaryOperator.identity(), Set.of(), REGION);
        Consumer<String> updating = statements -> allowed.apply(statements).requireChange(EXPORT, List.of(Work.UPDATE),
                properties, UnaryOperator.identity(), arn, Map.of("ExportArn", arn), REGION);
        String create = "bcm-data-exports:CreateExport";
        String update = "bcm-data-exports:UpdateExport";

        String every = service + "export/*";
        String anyExport = on("Allow", create, every) + ",";
        assertDoesNotThrow(() -> creating.accept(anyExport + on("Allow", create, table)));
        assertTrue(assertRefused(() -> creating.accept(anyExport + on("Allow", create, table + "_2"))).getMessage()
                .contains(table));
        assertTrue(assertRefused(() -> creating.accept(on("Allow", create, arn) + "," + on("Allow", create, table)))
                .getMessage().contains(every));
        assertRefused(() -> creating.accept(on("Allow", create, "*") + "," + on("Deny", create, table)));
        assertDoesNotThrow(() -> updating.accept(on("Allow", update, arn) + "," + on("Allow", update, table)));
        assertRefused(() -> updating.accept(on("Allow", update, arn)));
        assertRefused(() -> updating.accept(on("Allow", update, table)));
    }

    private static Optional<String> letGo(String statements, String resource) {
        return new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).refusal(
                "AWS::WAFv2::WebACLAssociation", Work.DELETE, resource + "|" + ACL + "portal/a1b2", Map.of(), REGION);
    }

    /** Some types' physical IDs are not the identifier their schema names, which says nothing of the resource. */
    @Test
    void aPhysicalIdThatIsNotTheIdentifierLeavesTheResourceOpen() {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "wafv2:DeleteLoggingConfiguration", ACL + "portal/a1b2"))));

        assertEquals(Optional.empty(),
                access.refusal("AWS::WAFv2::LoggingConfiguration", Work.DELETE, "portal", Map.of(), REGION));
        assertTrue(access.refusal("AWS::WAFv2::LoggingConfiguration", Work.DELETE, ACL + "other/c3d4", Map.of(),
                REGION).isPresent());
    }

    /** The name of a log stream may have the separator in it, and its group is no part of its physical ID. */
    @Test
    void aNameThatReadsAsAWholeIdentifierLeavesTheResourceOpen() {
        String stream = "arn:aws:logs:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":log-group:app:log-stream:";
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "logs:DeleteLogStream", stream + "a|b"))));

        assertEquals(Optional.empty(), access.refusal("AWS::Logs::LogStream", Work.DELETE, "a|b", Map.of(), REGION));
    }

    /**
     * The EC2 types that open a network or let others into it: running a stack gives nobody the direct request's right,
     * and what is denied the resource that request is on is denied the stack.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SecurityGroup | CREATE | CreateSecurityGroup | | {"VpcId": "vpc-1"} | vpc/vpc-1
            SecurityGroup | UPDATE | AuthorizeSecurityGroupEgress | sg-1 | {} | security-group/sg-1
            SecurityGroup | TAG | CreateTags | sg-1 | {} | security-group/sg-1
            SecurityGroup | DELETE | DeleteSecurityGroup | sg-1 | {} | security-group/sg-1
            SecurityGroupIngress | CREATE | AuthorizeSecurityGroupIngress | | {"GroupId": "sg-1"} | security-group/sg-1
            SecurityGroupIngress | UPDATE | UpdateSecurityGroupRuleDescriptionsIngress | sgr-1 | {"GroupId": "sg-1"} \
            | security-group/sg-1
            SecurityGroupIngress | DELETE | RevokeSecurityGroupIngress | sgr-1 | {} | security-group/*
            SecurityGroupEgress | CREATE | AuthorizeSecurityGroupEgress | | {"GroupId": "sg-1"} | security-group/sg-1
            SecurityGroupEgress | UPDATE | UpdateSecurityGroupRuleDescriptionsEgress | sgr-1 | {"GroupId": "sg-1"} \
            | security-group/sg-1
            SecurityGroupEgress | DELETE | RevokeSecurityGroupEgress | sgr-1 | {} | security-group/*
            NetworkAclEntry | UPDATE | ReplaceNetworkAclEntry | acl-1 | {"NetworkAclId": "acl-2"} | network-acl/acl-2
            NetworkAclEntry | DELETE | DeleteNetworkAclEntry | acl-1 | {} | network-acl/*
            VPCEndpointServicePermissions | CREATE | ModifyVpcEndpointServicePermissions | | {"ServiceId": "s-1"} \
            | vpc-endpoint-service/s-1
            VPCEndpointServicePermissions | UPDATE | ModifyVpcEndpointServicePermissions | s-1 | {} \
            | vpc-endpoint-service/s-1
            VPCEndpointServicePermissions | DELETE | ModifyVpcEndpointServicePermissions | s-1 | {} \
            | vpc-endpoint-service/s-1
            VPCEndpointService | CREATE | CreateVpcEndpointServiceConfiguration | | {} | vpc-endpoint-service/*
            VPCEndpointService | UPDATE | ModifyVpcEndpointServiceConfiguration | s-1 | {} | vpc-endpoint-service/s-1
            VPCEndpointService | DELETE | DeleteVpcEndpointServiceConfigurations | s-1 | {} | vpc-endpoint-service/s-1
            VPCEndpoint | CREATE | CreateVpcEndpoint | | {"VpcId": "vpc-1"} | vpc/vpc-1
            VPCEndpoint | UPDATE | ModifyVpcEndpoint | vpce-1 | {} | vpc-endpoint/vpce-1
            VPCEndpoint | DELETE | DeleteVpcEndpoints | vpce-1 | {} | vpc-endpoint/vpce-1
            TransitGatewayAttachment | CREATE | CreateTransitGatewayVpcAttachment | | {"VpcId": "vpc-1"} | vpc/vpc-1
            TransitGatewayAttachment | DELETE | DeleteTransitGatewayVpcAttachment | a-1 | {} \
            | transit-gateway-attachment/a-1
            TransitGatewayVpcAttachment | CREATE | CreateTransitGatewayVpcAttachment | | {"VpcId": "vpc-1"} | vpc/vpc-1
            TransitGatewayVpcAttachment | DELETE | DeleteTransitGatewayVpcAttachment | a-1 | {} \
            | transit-gateway-attachment/a-1
            TransitGatewayPeeringAttachment | CREATE | CreateTransitGatewayPeeringAttachment | \
            | {"TransitGatewayId": "tgw-1"} | transit-gateway/tgw-1
            TransitGatewayPeeringAttachment | DELETE | DeleteTransitGatewayPeeringAttachment | a-1 | {} \
            | transit-gateway-attachment/a-1
            VPCPeeringConnection | CREATE | CreateVpcPeeringConnection | | {"VpcId": "vpc-1"} | vpc/vpc-1
            VPCPeeringConnection | DELETE | DeleteVpcPeeringConnection | pcx-1 | {} | vpc-peering-connection/pcx-1
            KeyPair | DELETE | DeleteKeyPair | deploy | {} | key-pair/deploy
            """)
    void anEc2TypeNeedsTheActionOfTheDirectRequestOnItsResource(String type, Work work, String action, String id,
                                                                String properties, String resource) {
        String arn = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":" + resource;
        Function<String, Executable> run = statements -> () -> {
            CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements)));
            JsonNode given = JacksonConfig.jsonMapper().readTree(properties);
            if (work == Work.CREATE) {
                access.requireCreate("AWS::EC2::" + type, given, UnaryOperator.identity(), Set.of(), REGION);
            } else {
                access.requireChange("AWS::EC2::" + type, List.of(work), given, UnaryOperator.identity(), id,
                        Map.of(), REGION);
            }
        };

        AwsException refused = assertRefused(run.apply(statement("Allow", "cloudformation:*")));
        assertTrue(refused.getMessage().contains("ec2:" + action), refused.getMessage());
        assertDoesNotThrow(run.apply(statement("Allow", "ec2:" + action)));
        assertRefused(run.apply(statement("Allow", "*") + "," + on("Deny", "ec2:*", arn)));
    }

    /** Whether a stack's own tags are given to a resource is its type's, so one is neither there nor missing. */
    @Test
    void aTagIsKnownThatTheTemplateGivesOrNothingDoes() {
        String allow = """
                {"Effect": "Allow", "Action": ["wafv2:CreateIPSet", "wafv2:TagResource"], "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""";

        assertDoesNotThrow(() -> create(allow, IP_SET, ipSet("red"), Set.of("team")));
        assertRefused(() -> create(allow, IP_SET, ipSet("blue"), Set.of("team")));
        assertRefused(() -> create(allow, IP_SET, UNTAGGED, Set.of("cost")));
        assertDoesNotThrow(() -> create(allow, IP_SET, UNTAGGED, Set.of("Team")));
        assertDoesNotThrow(() -> create(allow, IP_SET, UNTAGGED, null));
    }

    @Test
    void aDenyForAMissingTagRefusesACreateThatCannotHaveIt() {
        String policy = statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "wafv2:CreateIPSet", "Resource": "*",
                 "Condition": {"Null": {"aws:RequestTag/%s": "true"}}}""";

        assertRefused(() -> create(policy.formatted("team"), IP_SET, UNTAGGED, Set.of()));
        assertRefused(() -> create(policy.formatted("cost"), IP_SET, ipSet("red"), Set.of("team")));
        assertDoesNotThrow(() -> create(policy.formatted("team"), IP_SET, ipSet("red"), Set.of()));
        assertDoesNotThrow(() -> create(policy.formatted("team"), IP_SET, UNTAGGED, Set.of("team")));
        assertDoesNotThrow(() -> create(policy.formatted("aws:cloudformation:stack-name"), IP_SET, UNTAGGED,
                Set.of()));
    }

    /**
     * The keys of the template's tags are in the request of the create and of what gives them, and the stack may add
     * others, so a condition is decided where those cannot change it.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Deny  | "ForAnyValue:StringEquals": {"aws:TagKeys": ["team"]}    | true
            Deny  | "ForAnyValue:StringEquals": {"aws:TagKeys": ["cost"]}    | false
            Deny  | "ForAnyValue:StringNotEquals": {"aws:TagKeys": ["cost"]} | true
            Deny  | "ForAllValues:StringEquals": {"aws:TagKeys": ["team"]}   | false
            Deny  | "Null": {"aws:TagKeys": "false"}                         | true
            Deny  | "Null": {"aws:TagKeys": "true"}                          | false
            Allow | "ForAllValues:StringEquals": {"aws:TagKeys": ["cost"]}   | true
            Allow | "ForAllValues:StringEquals": {"aws:TagKeys": ["team"]}   | false
            Allow | "ForAnyValue:StringEquals": {"aws:TagKeys": ["team"]}    | false
            Allow | "ForAnyValue:StringEquals": {"aws:TagKeys": ["cost"]}    | false
            Allow | "Null": {"aws:TagKeys": "true"}                          | true
            Allow | "Null": {"aws:TagKeys": "false"}                         | false
            """)
    void theKeysOfTheTemplatesTagsAreAmongTheTagKeysOfACreate(String effect, String condition, boolean refused) {
        for (String action : List.of("wafv2:CreateIPSet", "wafv2:TagResource")) {
            String other = action.equals("wafv2:TagResource") ? "wafv2:CreateIPSet" : "wafv2:TagResource";
            String policy = statement("Allow", effect.equals("Deny") ? "*" : other) + """
                    , {"Effect": "%s", "Action": "%s", "Resource": "*", "Condition": {%s}}"""
                    .formatted(effect, action, condition);
            Executable tagged = () -> create(policy, IP_SET, ipSet("red"), Set.of());

            if (refused) {
                assertTrue(assertRefused(tagged).getMessage().contains(action), action);
            } else {
                assertDoesNotThrow(tagged, action);
            }
            assertDoesNotThrow(() -> create(policy, IP_SET, UNTAGGED, null), action);
        }
    }

    /** Route 53 takes the tags of a zone in a request of their own, for whose action no keys are listed. */
    @ParameterizedTest
    @ValueSource(strings = {"route53:CreateHostedZone", "route53:ChangeTagsForResource"})
    void theTagKeysOfARequestThatIsNotKnownToHaveThemDecideNothing(String action) {
        String policy = statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "%s", "Resource": "*",
                 "Condition": {"ForAnyValue:StringEquals": {"aws:TagKeys": ["team"]}}}""".formatted(action);

        assertDoesNotThrow(() -> create(policy, "AWS::Route53::HostedZone", """
                {"Name": "example.com", "HostedZoneTags": [{"Key": "team", "Value": "red"}]}""", Set.of()));
    }

    /** What a provisioner asks for with the request it makes has the template's tag keys too. */
    @ParameterizedTest
    @CsvSource({"Deny, ForAnyValue, team, true", "Deny, ForAnyValue, cost, false", "Deny, ForAllValues, team, false",
            "Allow, ForAllValues, cost, true", "Allow, ForAllValues, team, false", "Allow, ForAnyValue, cost, false"})
    void theKeysOfTheTemplatesTagsAreAmongTheTagKeysOfARequestAsItIsSent(String effect, String quantifier, String key,
                                                                         boolean refused) {
        SentRequest vpc = new SentRequest(null, Map.of("CidrBlock", "10.0.0.0/16",
                "TagSpecification.1.ResourceType", "vpc", "TagSpecification.1.Tag.1.Key", "team",
                "TagSpecification.1.Tag.1.Value", "red"));
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                (effect.equals("Deny") ? statement("Allow", "*") + "," : "") + """
                        {"Effect": "%s", "Action": ["ec2:CreateVpc", "ec2:CreateTags"], "Resource": "*",
                         "Condition": {"%s:StringEquals": {"aws:TagKeys": ["%s"]}}}"""
                        .formatted(effect, quantifier, key))));
        Executable make = () -> access.requireCreateRequest("ec2:CreateVpc", vpc, Set.of(), REGION);

        if (refused) {
            assertRefused(make);
        } else {
            assertDoesNotThrow(make);
        }
    }

    /** RDS reads a request's tags as its own key too, known, open and missing where they are as AWS's. */
    @ParameterizedTest
    @ValueSource(strings = {"aws:RequestTag/", "rds:req-tag/"})
    void aTagIsReadUnderTheServicesOwnKeyAsUnderAwss(String key) {
        String type = "AWS::RDS::DBParameterGroup";
        String group = "{\"DBParameterGroupName\": \"orders\", \"Family\": \"mysql8.0\", \"Description\": \"d\"%s}";
        String untagged = group.formatted("");
        String red = group.formatted(", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]");
        String blue = red.replace("red", "blue");
        String allow = """
                {"Effect": "Allow", "Action": ["rds:CreateDBParameterGroup", "rds:AddTagsToResource"], "Resource": "*",
                 "Condition": {"StringEquals": {"%steam": "red"}}}""".formatted(key);
        String deny = statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "%s", "Resource": "*",
                 "Condition": {"%s": {"%steam": "%s"}}}""";

        assertDoesNotThrow(() -> create(allow, type, red, Set.of()));
        assertRefused(() -> create(allow, type, blue, Set.of("team")));
        assertRefused(() -> create(allow, type, untagged, Set.of("cost")));
        assertDoesNotThrow(() -> create(allow, type, untagged, Set.of("Team")));
        assertDoesNotThrow(() -> create(allow, type, untagged, null));
        for (String action : List.of("rds:CreateDBParameterGroup", "rds:AddTagsToResource")) {
            String ofBlue = deny.formatted(action, "StringEquals", key, "blue");
            assertRefused(() -> create(ofBlue, type, blue, Set.of()));
            assertDoesNotThrow(() -> create(ofBlue, type, red, Set.of()));
            assertDoesNotThrow(() -> create(ofBlue, type, untagged, Set.of("team")));
        }
        String ofNone = deny.formatted("rds:CreateDBParameterGroup", "Null", key, "true");
        assertRefused(() -> create(ofNone, type, untagged, Set.of("cost")));
        assertDoesNotThrow(() -> create(ofNone, type, red, Set.of()));
        assertDoesNotThrow(() -> create(ofNone, type, untagged, Set.of("team")));
    }

    /**
     * What a create makes has its request's tags as its own, on the create and on its tagging action: known, open and
     * missing where they are so as the request's, with a name of the template's and with a generated one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SQS::Queue | sqs:CreateQueue | sqs:TagQueue | "QueueName": "orders"
            SQS::Queue | sqs:CreateQueue | sqs:TagQueue | "DelaySeconds": 5
            SNS::Topic | sns:CreateTopic | sns:TagResource | "TopicName": "orders"
            WAFv2::IPSet | wafv2:CreateIPSet | wafv2:TagResource | "Name": "blocked", "Scope": "REGIONAL"
            ECS::Cluster | ecs:CreateCluster | ecs:TagResource | "ClusterName": "orders"
            """)
    void whatACreateMakesHasTheTagsOfItsRequest(String type, String creates, String tags, String property) {
        String resource = "AWS::" + type;
        String untagged = "{" + property + "}";
        String red = "{" + property + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";
        String blue = red.replace("red", "blue");
        String allow = """
                {"Effect": "Allow", "Action": ["%s", "%s"], "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}""".formatted(creates, tags);
        String deny = statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "%s", "Resource": "*",
                 "Condition": {"%s": {"aws:ResourceTag/team": "%s"}}}""";

        assertDoesNotThrow(() -> create(allow, resource, red, Set.of()));
        assertRefused(() -> create(allow, resource, blue, Set.of("team")));
        assertRefused(() -> create(allow, resource, untagged, Set.of("cost")));
        assertDoesNotThrow(() -> create(allow, resource, untagged, Set.of("team")));
        assertDoesNotThrow(() -> create(allow, resource, untagged, null));
        for (String action : List.of(creates, tags)) {
            String ofRed = deny.formatted(action, "StringEquals", "red");
            AwsException refused = assertRefused(() -> create(ofRed, resource, red, Set.of()));
            assertTrue(refused.getMessage().contains(CfnStackWaits.refusalOf(action)), refused.getMessage());
            assertDoesNotThrow(() -> create(ofRed, resource, blue, Set.of()));
            assertDoesNotThrow(() -> create(ofRed, resource, untagged, Set.of("team")));
        }
        String ofNone = deny.formatted(creates, "Null", "true");
        assertRefused(() -> create(ofNone, resource, untagged, Set.of("cost")));
        assertDoesNotThrow(() -> create(ofNone, resource, red, Set.of()));
        assertDoesNotThrow(() -> create(ofNone, resource, untagged, Set.of("team")));
    }

    /**
     * The tags are under the service's own key for a resource's tags too. AWS's policies grant a CreateSecret under it.
     * For a DMS endpoint no page says that AWS reads it, so an Allow on it opens no create and a Deny applies.
     */
    @ParameterizedTest
    @CsvSource({
            "SecretsManager::Secret, Name, secretsmanager:CreateSecret, secretsmanager:TagResource, "
                    + "secretsmanager:ResourceTag/, true",
            "DMS::Endpoint, EndpointIdentifier, dms:CreateEndpoint, dms:AddTagsToResource, dms:endpoint-tag/, false"})
    void whatACreateMakesHasTheTagsOfItsRequestUnderTheServicesOwnKey(String type, String name, String creates,
                                                                      String tags, String key, boolean granted) {
        String resource = "AWS::" + type;
        String untagged = "{\"" + name + "\": \"orders\"}";
        String red = "{\"" + name + "\": \"orders\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";
        String blue = red.replace("\"red\"", "\"blue\"");
        String condition = """
                {"Effect": "%s", "Action": [%s], "Resource": "*", "Condition": {"StringEquals": {"%steam": "red"}}}""";
        String allowed = condition.formatted("Allow", "\"" + creates + "\", \"" + tags + "\"", key);

        if (granted) {
            assertDoesNotThrow(() -> create(allowed, resource, red, Set.of()));
            assertDoesNotThrow(() -> create(allowed, resource, untagged, Set.of("team")));
        } else {
            assertRefused(() -> create(allowed, resource, red, Set.of()));
        }
        assertRefused(() -> create(allowed, resource, blue, Set.of()));
        assertRefused(() -> create(allowed, resource, untagged, Set.of()));
        for (String action : List.of(creates, tags)) {
            String denied = statement("Allow", "*") + ","
                    + condition.formatted("Deny", "\"" + action + "\"", key);
            assertRefused(() -> create(denied, resource, red, Set.of()));
            assertDoesNotThrow(() -> create(denied, resource, blue, Set.of()));
        }
    }

    /**
     * The VPC a subnet is made in takes none of the request's tags, as the VPC User Guide's example has a statement
     * without the condition for it: a condition on a tag holds for the subnet alone.
     */
    @Test
    void whatTakesNoTagsOfTheRequestIsCheckedWithoutThem() {
        String type = "AWS::EC2::Subnet";
        String own = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String subnet = """
                {"VpcId": "vpc-1", "CidrBlock": "10.0.0.0/24", "Tags": [{"Key": "team", "Value": "red"}]}""";
        String condition = """
                {"Effect": "%s", "Action": ["ec2:CreateSubnet", "ec2:CreateTags"], "Resource": "%s",
                 "Condition": {"%s": {"aws:RequestTag/team": "%s"}}}""";
        String tagged = condition.formatted("Allow", "*", "StringEquals", "red");
        String onVpc = on("Allow", "ec2:CreateSubnet", own + "vpc/vpc-1");
        String everything = statement("Allow", "*") + ",";

        AwsException refused = assertRefused(() -> create(tagged, type, subnet, Set.of("team")));
        assertTrue(refused.getMessage().contains("on resource: " + own + "vpc/vpc-1"), refused.getMessage());
        assertDoesNotThrow(() -> create(tagged + "," + onVpc, type, subnet, Set.of()));
        assertRefused(() -> create(tagged + "," + onVpc, type, subnet.replace("red", "blue"), Set.of()));
        assertDoesNotThrow(() -> create(everything + condition.formatted("Deny", own + "vpc/*", "StringEquals", "red"),
                type, subnet, Set.of()));
        assertRefused(() -> create(everything + condition.formatted("Deny", own + "subnet/*", "StringEquals", "red"),
                type, subnet, Set.of()));
        assertRefused(() -> create(everything + condition.formatted("Deny", own + "vpc/*", "Null", "true"), type,
                subnet, Set.of()));
        String keys = """
                {"Effect": "Deny", "Action": "ec2:CreateSubnet", "Resource": "%s",
                 "Condition": {"ForAllValues:StringEquals": {"aws:TagKeys": ["cost"]}}}""";
        assertRefused(() -> create(everything + keys.formatted(own + "vpc/*"), type, subnet, Set.of()));
        assertDoesNotThrow(() -> create(everything + keys.formatted(own + "subnet/*"), type, subnet, Set.of()));
    }

    /** The tags of a new schema are not those of the registry it is made in, so what that has decides nothing here. */
    @Test
    void whatACreateIsCheckedOnBesideWhatItMakesHasNoneOfItsTags() {
        String own = "arn:aws:glue:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String schema = """
                {"Name": "orders", "Registry": {"Name": "main"}, "Tags": [{"Key": "team", "Value": "red"}]}""";
        String deny = statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "glue:CreateSchema", "Resource": "%s",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}""";

        assertDoesNotThrow(() -> create(deny.formatted(own + "registry/main"), "AWS::Glue::Schema", schema, Set.of()));
        assertRefused(() -> create(deny.formatted(own + "schema/*"), "AWS::Glue::Schema", schema, Set.of()));
    }

    /** A service whose template names no cluster is made in the default one, and has the tags of its request there. */
    @Test
    void aServiceWithoutAClusterHasTheTagsOfItsRequest() {
        StoredResourceArns ecs = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ecs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findDefault(String type, String region) {
                return Optional.of("arn:aws:ecs:" + region + ":" + CfnResourceAccesses.ACCOUNT + ":cluster/default")
                        .filter(arn -> "cluster".equals(type));
            }
        };
        BiConsumer<String, String> creating = (statements, team) -> new CfnHandlerAccess(
                CfnResourceAccesses.enforcing(policy(statements), ecs)).requireCreate("AWS::ECS::Service",
                        JacksonConfig.jsonMapper().readTree("""
                                {"ServiceName": "orders", "Tags": [{"Key": "team", "Value": "%s"}]}""".formatted(team)),
                        UnaryOperator.identity(), Set.of(), REGION);
        String condition = """
                {"Effect": "%s", "Action": ["ecs:CreateService", "ecs:TagResource"], "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}""";
        String allowed = condition.formatted("Allow");
        String denied = statement("Allow", "*") + "," + condition.formatted("Deny");

        assertDoesNotThrow(() -> creating.accept(allowed, "red"));
        AwsException refused = assertRefused(() -> creating.accept(allowed, "blue"));
        assertTrue(refused.getMessage().contains("ecs:CreateService on resource: arn:aws:ecs:us-east-1:"
                + CfnResourceAccesses.ACCOUNT + ":service/default/orders"), refused.getMessage());
        assertRefused(() -> creating.accept(denied, "red"));
        assertDoesNotThrow(() -> creating.accept(denied, "blue"));
    }

    /**
     * Every type of the table whose create gives what it makes the request's tags: a Deny on them as those of the
     * resource refuses it, whatever else the template says. API Gateway checks its creates on the collection they add
     * to ({@code /restapis}), which has no tags.
     */
    @Test
    void everyCreateIsCheckedWithTheRequestsTagsAsThoseOfWhatItMakes() throws Exception {
        assertEquals(List.of("AWS::ApiGateway::DomainName", "AWS::ApiGateway::RestApi",
                "AWS::ApiGatewayV2::DomainName"), unchecked("own", (type, create) -> Stream.of(new Needed(
                        create.action(), create.call(), null, null, List.of(), RED, TAG_KEYS))));
    }

    /**
     * The same for the action that gives what the create makes its tags. It is checked on the parent, the EKS cluster
     * of an add-on, where the request names nothing else.
     */
    @Test
    void everyCreateIsCheckedWithItsTagsForTheActionThatGivesThem() throws Exception {
        assertEquals(List.of("AWS::APS::AnomalyDetector", "AWS::BedrockAgentCore::RuntimeEndpoint",
                "AWS::EKS::AccessEntry", "AWS::EKS::Addon", "AWS::EKS::FargateProfile", "AWS::EKS::Nodegroup",
                "AWS::EKS::PodIdentityAssociation"),
                unchecked("tagged", (type, create) -> CfnHandlerRequests.needs(type, Work.TAG).stream()
                        .filter(tagging -> IamConditionContextResolver.taggingActions(create.call())
                                .contains(tagging.action()))
                        .map(tagging -> new Needed(create.action(), create.call(), tagging.action(), null, List.of(),
                                RED, TAG_KEYS))));
    }

    /**
     * The types with a create of whose {@code checks} a Deny on the request's tags as those of the resource refuses
     * one not, for each create that has {@code made} in the table of what gets its tags.
     */
    private static List<String> unchecked(String made, BiFunction<String, Need, Stream<Needed>> checks)
            throws IOException {
        CfnResourceAccess access = CfnResourceAccesses.enforcing(policy(statement("Allow", "*") + """
                , {"Effect": "Deny", "Action": "*", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}"""));
        JsonNode types = JacksonConfig.jsonMapper().readTree(
                CfnHandlerAccessTest.class.getResourceAsStream("/aws/cfn-handler-requests.json")).path("types");
        JsonNode operations = JacksonConfig.jsonMapper().readTree(
                CfnHandlerAccessTest.class.getResourceAsStream("/aws/iam-tag-on-create.json")).path("operations");
        List<String> unchecked = new ArrayList<>();
        int asked = 0;
        for (String type : new TreeSet<>(types.propertyNames())) {
            for (Need create : CfnHandlerRequests.needs(type, Work.CREATE)) {
                if (create.call() == null || operations.path(create.call()).path("made").path(made).isEmpty()) {
                    continue;
                }
                ObjectNode body = CfnHandlerRequests.body(create.members(), property -> JsonNodeFactory.instance
                        .stringNode("orders"));
                for (Needed needed : checks.apply(type, create).toList()) {
                    asked++;
                    if (access.neededRefusal(needed, body, REGION).isEmpty()) {
                        unchecked.add(type);
                    }
                }
            }
        }
        assertTrue(asked > 100, asked + " checks");
        return unchecked;
    }

    /** A database whose name the template leaves to CloudFormation is checked on its kind, beside the catalog. */
    @Test
    void aDatabaseWithoutANameIsCheckedOnTheDatabaseToo() {
        String type = "AWS::Glue::Database";
        String action = "glue:CreateDatabase";
        String own = "arn:aws:glue:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String unnamed = "{\"DatabaseInput\": {\"Description\": \"Orders\"}}";
        String catalog = on("Allow", action, own + "catalog");
        String all = statement("Allow", action) + ",";

        AwsException refused = assertRefused(() -> create(catalog, type, unnamed));
        assertTrue(refused.getMessage().contains(action + " on resource: " + own + "database/"), refused.getMessage());
        assertDoesNotThrow(() -> create(catalog + "," + on("Allow", action, own + "database/shop-*"), type, unnamed));
        assertRefused(() -> create(all + on("Deny", action, own + "database/*"), type, unnamed));
        assertDoesNotThrow(() -> create(all + on("Deny", action, own + "database/shop"), type, unnamed));
    }

    /**
     * Once the stack has generated the name, the request is on the ARN with that name: also where the action takes one
     * type alone, where what the resource is in has a default or is named another way, and where no property has it.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SQS::Queue | sqs:CreateQueue | {} | sqs:us-east-1:000000000000: |
            SQS::Queue | sqs:CreateQueue | {"QueueName": " "} | sqs:us-east-1:000000000000: |
            Kinesis::Stream | kinesis:CreateStream | {} | kinesis:us-east-1:000000000000:stream/ |
            S3::Bucket | s3:CreateBucket | {} | s3::: |
            SecretsManager::Secret | secretsmanager:CreateSecret | {} \
            | secretsmanager:us-east-1:000000000000:secret: | -*
            Events::Rule | events:PutRule | {"ScheduleExpression": "rate(1 day)"} \
            | events:us-east-1:000000000000:rule/ |
            Events::Rule | events:PutRule | {"EventBusName": "orders"} | events:us-east-1:000000000000:rule/orders/ |
            Scheduler::Schedule | scheduler:CreateSchedule | {"GroupName": "orders"} \
            | scheduler:us-east-1:000000000000:schedule/orders/ |
            ECS::Cluster | ecs:CreateCluster | {} | ecs:us-east-1:000000000000:cluster/ |
            ECS::Service | ecs:CreateService | {"Cluster": "orders"} | ecs:us-east-1:000000000000:service/orders/ |
            Glue::Database | glue:CreateDatabase | {"DatabaseInput": {}} \
            | glue:us-east-1:000000000000:database/ |
            RDS::DBCluster | rds:RestoreDBClusterFromSnapshot | {"SnapshotIdentifier": "s"} \
            | rds:us-east-1:000000000000:cluster: |
            ElasticBeanstalk::ApplicationVersion | elasticbeanstalk:CreateApplicationVersion \
            | {"ApplicationName": "shop"} | elasticbeanstalk:us-east-1:000000000000:applicationversion/shop/ |
            ElasticLoadBalancingV2::TargetGroup | elasticloadbalancing:CreateTargetGroup | {} \
            | elasticloadbalancing:us-east-1:000000000000:targetgroup/ | /*
            S3Vectors::Index | s3vectors:CreateIndex | {"VectorBucketName": "shop"} \
            | s3vectors:us-east-1:000000000000:bucket/shop/index/ |
            Lambda::Function | lambda:CreateFunction | {} | lambda:us-east-1:000000000000:function: |
            """)
    void aCreateIsCheckedUnderTheNameTheStackGenerates(String type, String action, String properties, String prefix,
                                                       String minted) {
        String resource = "AWS::" + type;
        String made = "arn:aws:" + prefix;
        String end = minted == null ? "" : minted;
        String beside = Stream.of("arn:aws:glue:*:*:catalog", "arn:aws:rds:*:*:snapshot:*",
                "arn:aws:rds:*:*:cluster-snapshot:*", "arn:aws:elasticbeanstalk:*:*:application/*")
                .map(named -> on("Allow", action, named) + ",").collect(Collectors.joining());
        String other = beside + on("Allow", action, made + "other-*");

        assertDoesNotThrow(() -> create(other, resource, properties));
        AwsException refused = assertRefused(() -> createNamed(other, resource, properties, "stack-one"));
        assertTrue(refused.getMessage().contains(CfnStackWaits.refusalOf(action) + " on resource: " + made
                + "stack-one"), refused.getMessage());
        assertDoesNotThrow(() -> createNamed(beside + on("Allow", action, made + "stack-one" + end), resource,
                properties, "stack-one"));
        assertRefused(() -> createNamed(statement("Allow", action) + "," + on("Deny", action, made + "stack-*"),
                resource, properties, "stack-one"));
    }

    /** What the template leaves to its service's default is that, beside the name the stack generates. */
    @ParameterizedTest
    @CsvSource({"scheduler, Scheduler::Schedule, CreateSchedule, schedule-group/default, schedule/default/",
        "ecs, ECS::Service, CreateService, cluster/default, service/default/"})
    void aGeneratedNameIsInTheDefaultOfTheService(String service, String type, String operation, String standard,
                                                  String made) {
        String own = "arn:aws:" + service + ":us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String action = service + ":" + operation;
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.namespace()).thenReturn(service);
        when(stored.findDefault(standard.split("/")[0], REGION)).thenReturn(Optional.of(own + standard));

        assertDoesNotThrow(() -> createNamed(on("Allow", action, own + made + "stack-*"), type, stored));
        AwsException refused = assertRefused(() -> createNamed(on("Allow", action, own + made + "other-*"), type,
                stored));
        assertTrue(refused.getMessage().contains(" on resource: " + own + made + "stack-one"), refused.getMessage());
    }

    private static void createNamed(String statements, String type, StoredResourceArns stored) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements), stored)).requireCreate("AWS::" + type,
                JacksonConfig.jsonMapper().createObjectNode(), UnaryOperator.identity(), null, REGION, "stack-one");
    }

    /** A load balancer of any kind is named by what its template would name it by; the classic kind is another type. */
    @Test
    void aLoadBalancerIsCheckedUnderTheNameTheStackGeneratesAsUnderItsOwn() {
        String action = "elasticloadbalancing:CreateLoadBalancer";
        String type = "AWS::ElasticLoadBalancingV2::LoadBalancer";
        String made = "arn:aws:elasticloadbalancing:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":loadbalancer/";
        for (String kind : new String[] {"application app", "network net", "gateway gwy"}) {
            String properties = "{\"Type\": \"" + kind.split(" ")[0] + "\"}";
            String prefix = made + kind.split(" ")[1] + "/";
            assertDoesNotThrow(() -> createNamed(on("Allow", action, prefix + "stack-*"), type, properties,
                    "stack-one"), kind);
            AwsException refused = assertRefused(() -> createNamed(on("Allow", action, prefix + "other-*"), type,
                    properties, "stack-one"));
            assertTrue(refused.getMessage().contains("/stack-one"), refused.getMessage());
        }
    }

    /** What the stack generates is the name of the resource, and not of what it is in or refers to. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            EC2::SecurityGroup | ec2:CreateSecurityGroup | {} | arn:aws:ec2:*:*:vpc/vpc-*, arn:aws:ec2:*:*:security-group/*
            Athena::NamedQuery | athena:CreateNamedQuery | {} | arn:aws:athena:*:*:workgroup/primary
            Config::ConfigRule | config:PutConfigRule | {} | arn:aws:config:*:*:config-rule/config-rule-*
            SQS::Queue | sqs:CreateQueue | {"QueueName": "orders"} | arn:aws:sqs:*:*:orders
            """)
    void aGeneratedNameIsNotThatOfWhatTheTemplateLeavesToADefaultOrNames(String type, String action,
                                                                         String properties, String allowed) {
        String statements = Stream.of(allowed.split(", ")).map(resource -> on("Allow", action, resource))
                .collect(Collectors.joining(","));

        assertDoesNotThrow(() -> createNamed(statements, "AWS::" + type, properties, "stack-one"));
    }

    /** What a bucket gets beside its create, and its tags, is asked for on the bucket that is made. */
    @Test
    void whatACreateDoesBesideIsCheckedUnderTheGeneratedNameToo() {
        String made = "arn:aws:s3:::";
        String create = statement("Allow", "s3:CreateBucket") + ",";
        String shared = "{\"CorsConfiguration\": {\"CorsRules\": []}}";
        String tagged = "{\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";

        for (String[] beside : new String[][] {{"s3:PutBucketCORS", shared},
                {"s3:PutBucketTagging", tagged}}) {
            String other = create + on("Allow", beside[0], made + "other-*");
            String own = create + on("Allow", beside[0], made + "stack-*");
            assertDoesNotThrow(() -> createNamed(own, "AWS::S3::Bucket", beside[1], "stack-one"), beside[0]);
            assertRefused(() -> createNamed(other, "AWS::S3::Bucket", beside[1], "stack-one"));
        }
    }

    /**
     * Every type of the table whose template may leave the name to CloudFormation: a Deny on every resource of the kind
     * its create makes refuses one without it, whatever that names beside it.
     */
    @Test
    void everyCreateIsCheckedOnWhatItMakesWithoutAName() throws Exception {
        JsonNode types = json("/aws/cfn-handler-requests.json").path("types");
        JsonNode shapes = json("/aws/cfn-property-types.json").path("shapes");
        JsonNode table = json("/aws/iam-request-resources.json");
        JsonNode keys = json("/aws/request-condition-keys.json").path("members");
        Set<String> unchecked = new TreeSet<>();
        Set<String> asked = new TreeSet<>();
        for (String type : types.propertyNames()) {
            for (Need create : CfnHandlerRequests.needs(type, Work.CREATE)) {
                JsonNode operation = table.path("operations").path(String.valueOf(create.call()));
                if (operation.path("types").size() < 2) {
                    continue;
                }
                JsonNode resources = operation.path("resources");
                Set<String> beside = members(resources.valueStream().filter(resource -> !resource.has("made")));
                Set<String> read = read(keys.path(create.call()));
                Set<String> named = new TreeSet<>();
                ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode();
                create.members().forEach((member, property) -> {
                    if (beside.contains(member) || isRequired(shapes, type, property)) {
                        named.add(member);
                    }
                    if (named.contains(member) && !create.without().contains(property)) {
                        CfnHandlerRequests.add(properties, property.split("\\|")[0].replace('/', '.'),
                                JsonNodeFactory.instance.stringNode("orders"));
                    }
                });
                resources.valueStream().filter(resource -> resource.has("made")
                        && !named.containsAll(members(Stream.of(resource)))).forEach(resource -> {
                    // An open name would be the value of a condition key that reads it.
                    assertTrue(Collections.disjoint(read, members(Stream.of(resource))), type);
                    String kind = resource.path("type").asString();
                    String format = table.path("arnFormats").path(create.call().split(":")[0]).path(kind).asString();
                    String denied = on("Deny", create.action(), format.replaceAll("\\$\\{\\w+}", "*"));
                    asked.add(type);
                    try {
                        create(statement("Allow", "*") + "," + denied, type, properties.toString());
                        unchecked.add(type + " " + kind);
                    } catch (AwsException refused) {
                        assertTrue(refused.getMessage().contains(create.action()), refused.getMessage());
                    }
                });
            }
        }
        assertEquals(Set.of(), unchecked);
        assertTrue(asked.size() > 25, asked.size() + " types: " + asked);
        assertTrue(asked.containsAll(List.of("AWS::Glue::Database", "AWS::IoT::Thing", "AWS::RDS::DBInstance")),
                asked.toString());
    }

    /** The members naming {@code resources}. */
    private static Set<String> members(Stream<JsonNode> resources) {
        return resources.flatMap(resource -> resource.path("fill").valueStream()).map(JsonNode::asString)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** The members that condition keys read, by {@code keys}. */
    private static Set<String> read(JsonNode keys) {
        return keys.valueStream().flatMap(JsonNode::valueStream).map(JsonNode::asString).collect(Collectors.toSet());
    }

    /** Whether a template of {@code type} always gives {@code property}, or the first of several, a part of one too. */
    private static boolean isRequired(JsonNode shapes, String type, String property) {
        String shape = type;
        for (String part : property.split("\\|")[0].split("/")) {
            if (shapes.path(shape).path("required").valueStream().noneMatch(name -> part.equals(name.asString()))) {
                return false;
            }
            shape = shapes.path(shape).path("members").path(part).asString("");
        }
        return true;
    }

    private static JsonNode json(String resource) throws IOException {
        try (InputStream table = CfnHandlerAccessTest.class.getResourceAsStream(resource)) {
            return JacksonConfig.jsonMapper().readTree(table);
        }
    }

    @Test
    void aCreateWithTagsNeedsAnActionThatTagsWhatItMakes() {
        // The scope as the request spells it: AWS WAF, which is not here, gives the ARN's word for it.
        String creates = statement("Allow", "wafv2:CreateIPSet");
        String sets = "arn:aws:wafv2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":%s/ipset/*";

        AwsException refused = assertRefused(() -> create(creates, IP_SET, ipSet("red"), Set.of()));
        assertTrue(refused.getMessage().contains("is not authorized to perform: wafv2:TagResource on resource: "
                + sets.formatted("REGIONAL").replace("*", "blocked/")), refused.getMessage());
        assertDoesNotThrow(() -> create(creates + "," + on("Allow", "wafv2:TagResource", sets.formatted("REGIONAL")),
                IP_SET, ipSet("red"), Set.of()));
        assertRefused(() -> create(creates + "," + on("Allow", "wafv2:TagResource", sets.formatted("CLOUDFRONT")),
                IP_SET, ipSet("red"), Set.of()));
        assertDoesNotThrow(() -> create(creates, IP_SET, UNTAGGED, Set.of("team")));
    }

    /** The tags of a reserved range go to the reservation, and the subnet it is made in keeps those it has. */
    @Test
    void theTagsOfASubnetsReservedRangeAreGivenToTheReservation() {
        String own = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String range = """
                {"SubnetId": "subnet-1", "Cidr": "10.0.0.0/28", "ReservationType": "explicit",
                 "Tags": [{"Key": "team", "Value": "red"}]}""";
        String type = "AWS::EC2::SubnetCidrReservation";
        String creates = on("Allow", "ec2:CreateSubnetCidrReservation", own + "subnet/subnet-1") + ",";

        AwsException refused = assertRefused(() -> create(creates + on("Allow", "ec2:CreateTags", own + "subnet/*"),
                type, range, Set.of()));
        assertTrue(refused.getMessage().contains("is not authorized to perform: ec2:CreateTags on resource: " + own
                + "subnet-cidr-reservation/*"), refused.getMessage());
        assertDoesNotThrow(() -> create(creates + on("Allow", "ec2:CreateTags", own + "subnet-cidr-reservation/*"),
                type, range, Set.of()));
    }

    /** The list of an application's tagging permissions has KMS's action too, which gives the application no tags. */
    @Test
    void theTagsOfAnEmrServerlessApplicationNeedItsOwnServicesAction() {
        String type = "AWS::EMRServerless::Application";
        String application = """
                {"Name": "orders", "ReleaseLabel": "emr-7.0.0", "Type": "SPARK",
                 "Tags": [{"Key": "team", "Value": "red"}]}""";
        String creates = statement("Allow", "emr-serverless:CreateApplication") + ",";

        AwsException refused = assertRefused(() -> create(creates + statement("Allow", "kms:TagResource"), type,
                application, Set.of()));
        assertTrue(refused.getMessage().contains("is not authorized to perform: emr-serverless:TagResource"),
                refused.getMessage());
        assertDoesNotThrow(() -> create(creates + statement("Allow", "emr-serverless:TagResource"), type,
                application, Set.of()));
    }

    /** A schema names the tags of each entry of the list, or of the first; the entries of another type are not its own. */
    @ParameterizedTest
    @CsvSource({"CapacityReservation, capacity-reservation", "ClientVpnEndpoint, client-vpn-endpoint"})
    void theTagsOfEveryEntryOfAListAreTheResourcesOwn(String name, String own) {
        String type = "AWS::EC2::" + name;
        String creates = statement("Allow", "ec2:Create" + name);
        String second = """
                {"TagSpecifications": [{"ResourceType": "%s", "Tags": []},
                                       {"ResourceType": "%s", "Tags": [{"Key": "team", "Value": "red"}]}]}""";
        String deny = """
                , {"Effect": "Deny", "Action": "ec2:Create%s", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""".formatted(name);

        AwsException refused = assertRefused(() -> create(creates, type, second.formatted(own, own), Set.of()));
        assertTrue(refused.getMessage().contains("ec2:CreateTags"), refused.getMessage());
        assertDoesNotThrow(() -> create(creates + "," + statement("Allow", "ec2:CreateTags"), type,
                second.formatted(own, own), Set.of()));
        assertRefused(() -> create(statement("Allow", "*") + deny, type, second.formatted(own, own), Set.of()));
        assertDoesNotThrow(() -> create(creates, type, second.formatted(own, "instance"), Set.of()));
        assertDoesNotThrow(() -> create(creates, type, "{}", Set.of()));
    }

    /** The schemas of these types say nothing of their tags. */
    @ParameterizedTest
    @CsvSource({"EC2::LaunchTemplate, ec2:CreateLaunchTemplate, ec2:CreateTags",
            "GuardDuty::Detector, guardduty:CreateDetector, guardduty:TagResource",
            "ApiGateway::VpcLink, apigateway:POST, apigateway:PUT",
            "Glue::CustomEntityType, glue:CreateCustomEntityType, glue:TagResource"})
    void tagsTheSchemaDoesNotNameNeedTheRightToTagToo(String name, String creates, String tags) {
        String type = "AWS::" + name;
        String tagged = "{\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";
        String properties = name.startsWith("EC2") ? "{\"TagSpecifications\": [" + tagged.replaceFirst("\\{",
                "{\"ResourceType\": \"launch-template\", ") + "]}" : tagged;
        String conditioned = statement("Allow", creates) + "," + """
                {"Effect": "Allow", "Action": "%s", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "%s"}}}""";

        AwsException refused = assertRefused(() -> create(statement("Allow", creates), type, properties, Set.of()));
        assertTrue(refused.getMessage().contains("is not authorized to perform: " + tags), refused.getMessage());
        assertRefused(() -> create(conditioned.formatted(tags, "blue"), type, properties, Set.of()));
        assertDoesNotThrow(() -> create(conditioned.formatted(tags, "red"), type, properties, Set.of()));
        assertDoesNotThrow(() -> create(statement("Allow", creates), type, "{}", Set.of()));
    }

    @Test
    void twoTagsOfOneKeyNeedTheRightToTagToo() {
        String twice = ipSet("red").replace("[{", "[{\"Key\": \"team\", \"Value\": \"blue\"}, {");

        assertRefused(() -> create(statement("Allow", "wafv2:CreateIPSet"), IP_SET, twice, Set.of()));
        assertDoesNotThrow(() -> create(statement("Allow", "wafv2:CreateIPSet") + ","
                + statement("Allow", "wafv2:TagResource"), IP_SET, twice, Set.of()));
    }

    @Test
    void aDenyOnWhatIsNotKnownDoesNotRefuseAndOneOnWhatIsDoes() {
        String all = statement("Allow", "*");
        String deny = """
                {"Effect": "Deny", "Action": "wafv2:CreateIPSet", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "blue"}}}""";

        assertRefused(() -> create(all + "," + deny, IP_SET, ipSet("blue")));
        assertDoesNotThrow(() -> create(all + "," + deny, IP_SET, UNTAGGED));
        assertDoesNotThrow(() -> change(all + "," + on("Deny", "s3tables:*", BUCKET + "other"), Work.UPDATE));
        assertRefused(() -> change(all + "," + on("Deny", "s3tables:*", BUCKET + "sales"), Work.UPDATE));
    }

    /** Whichever way the template lists them, a key is checked on each value the resource is made with. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:Subnet | {"Subnets": ["other", "%s"]}
            AWS::ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:Subnet | {"Subnets": ["other", ["third", "%s"]]}
            AWS::ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:Subnet | {"Subnets": "other,%s"}
            AWS::ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:Subnet | {"SubnetMappings": [{"SubnetId": "other"}, {"SubnetId": "%s", "AllocationId": "a"}]}
            AWS::ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:SecurityGroup | {"SecurityGroups": ["other", "%s"]}
            AWS::ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:Subnet | {"Subnets": ["other", "%s"]}
            AWS::ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:SecurityGroup | {"SecurityGroups": ["%s"]}
            AWS::Lambda::Function | lambda:CreateFunction | lambda:SubnetIds | {"VpcConfig": {"SubnetIds": ["other", "%s"]}}
            AWS::Lambda::Function | lambda:CreateFunction | lambda:SubnetIds | {"VpcConfig": {"SubnetIds": "other,%s"}}
            AWS::Lambda::Function | lambda:CreateFunction | lambda:SecurityGroupIds | {"VpcConfig": {"SecurityGroupIds": ["%s"]}}
            AWS::CloudWatch::Alarm | cloudwatch:PutMetricAlarm | cloudwatch:AlarmActions | {"AlarmActions": ["other", ["third", "%s"]]}
            AWS::CloudWatch::Alarm | cloudwatch:PutMetricAlarm | cloudwatch:AlarmActions | {"AlarmActions": "other,%s"}
            AWS::OpenSearchService::Domain | es:CreateDomain | es:SubnetIds | {"VPCOptions": {"SubnetIds": ["%s"]}}
            AWS::OpenSearchService::Domain | es:CreateDomain | es:SecurityGroupIds | {"VPCOptions": {"SecurityGroupIds": ["%s"]}}
            """)
    void aKeyOfWhatACreateListsIsCheckedOnEachValue(String type, String action, String key, String properties) {
        String deny = statement("Allow", action) + """
                ,{"Effect":"Deny","Action":"%s","Resource":"*",
                 "Condition":{"ForAnyValue:StringEquals":{"%s":"denied"}}}""".formatted(action, key);
        assertRefused(() -> create(deny, type, properties.formatted("denied")));
        assertDoesNotThrow(() -> create(deny, type, properties.formatted("allowed")));

        String allow = """
                {"Effect":"Allow","Action":"%s","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"%s":["other","third","allowed"]}}}""".formatted(action, key);
        assertRefused(() -> create(allow, type, properties.formatted("denied")));
        assertDoesNotThrow(() -> create(allow, type, properties.formatted("allowed")));
    }

    /** A key reads a member inside a structure, or in each entry of a list, however the template writes its name. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ApiGateway::DomainName | apigateway:POST | apigateway:Request/MtlsTrustStoreUri | {"DomainName": "d", "MutualTlsAuthentication": {"TruststoreUri": "s3://%s"}}
            AWS::ApiGateway::RestApi | apigateway:POST | apigateway:Request/ApiName | {"Name": "%s"}
            AWS::ApiGateway::RestApi | apigateway:POST | apigateway:Request/EndpointType | {"Name": "a", "EndpointConfiguration": {"Types": ["%s"]}}
            AWS::ApiGateway::Stage | apigateway:PATCH | apigateway:Request/AccessLoggingDestination | {"RestApiId": "a", "StageName": "s", "AccessLogSetting": {"DestinationArn": "%s"}}
            AWS::ApiGatewayV2::Stage | apigateway:POST | apigateway:Request/AccessLoggingDestination | {"ApiId": "a", "StageName": "s", "AccessLogSettings": {"DestinationArn": "%s"}}
            AWS::BedrockAgentCore::BrowserCustom | bedrock-agentcore:CreateBrowser | bedrock-agentcore:subnets | {"NetworkConfiguration": {"VpcConfig": {"Subnets": ["other", "%s"]}}}
            AWS::BedrockAgentCore::CodeInterpreterCustom | bedrock-agentcore:CreateCodeInterpreter | bedrock-agentcore:securityGroups | {"NetworkConfiguration": {"VpcConfig": {"SecurityGroups": ["%s"]}}}
            AWS::BedrockAgentCore::Runtime | bedrock-agentcore:CreateAgentRuntime | bedrock-agentcore:subnets | {"AgentRuntimeName": "r", "NetworkConfiguration": {"NetworkModeConfig": {"Subnets": ["other", "%s"]}}}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:CertificateAuthority | {"DomainName": "example.com", "CertificateAuthorityArn": "%s"}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:CertificateTransparencyLogging | {"DomainName": "example.com", "CertificateTransparencyLoggingPreference": "%s"}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:DomainNames | {"DomainName": "example.com", "SubjectAlternativeNames": ["other", "%s"]}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:DomainNames | {"DomainName": "%s"}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:Export | {"DomainName": "example.com", "CertificateExport": "%s"}
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:ValidationMethod | {"DomainName": "example.com", "ValidationMethod": "%s"}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:buildBatchConfig.serviceRole | {"Name": "p", "BuildBatchConfig": {"ServiceRole": "%s"}}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:environment.environmentVariables/MODE.value | {"Name": "p", "Environment": {"EnvironmentVariables": [{"Name": "OTHER", "Value": "other"}, {"Name": "MODE", "Value": "%s"}]}}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:environment.image | {"Name": "p", "Environment": {"Image": "%s"}}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:secondarySources.location | {"Name": "p", "SecondarySources": [{"Location": "other"}, {"Location": "%s"}]}
            AWS::CloudWatch::InsightRule | cloudwatch:PutInsightRule | cloudwatch:requestInsightRuleLogGroups | {"RuleName": "r", "RuleBody": "{\\"LogGroupNames\\": [\\"a\\", \\"%s\\"]}"}
            AWS::CloudWatch::InsightRule | cloudwatch:PutInsightRule | cloudwatch:requestInsightRuleLogGroupARNs | {"RuleName": "r", "RuleBody": "{\\"LogGroupARNs\\": [\\"%s\\"]}"}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:serviceRole | {"Name": "p", "ServiceRole": "%s"}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:source.location | {"Name": "p", "Source": {"Type": "S3", "BuildSpec": "b", "Location": "%s"}}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:vpcConfig.subnets | {"Name": "p", "VpcConfig": {"Subnets": ["other", "%s"]}}
            AWS::CodeBuild::ReportGroup | codebuild:CreateReportGroup | codebuild:exportConfig.s3Destination.encryptionKey | {"ExportConfig": {"S3Destination": {"EncryptionKey": "%s"}}}
            AWS::CodeBuild::Project | codebuild:UpdateProjectVisibility | codebuild:projectVisibility | {"Name": "p", "Visibility": "%s"}
            AWS::DSQL::Cluster | dsql:CreateCluster | dsql:WitnessRegion | {"MultiRegionProperties": {"WitnessRegion": "%s"}}
            AWS::ECS::Cluster | ecs:CreateCluster | ecs:capacity-provider | {"ClusterName": "c", "DefaultCapacityProviderStrategy": [{"CapacityProvider": "arn:aws:ecs:us-east-1:000000000000:capacity-provider/%s"}]}
            AWS::ECS::Service | ecs:CreateService | ecs:subnet | {"ServiceName": "s", "NetworkConfiguration": {"AwsvpcConfiguration": {"Subnets": ["other", "%s"]}}}
            AWS::ECS::TaskSet | ecs:CreateTaskSet | ecs:capacity-provider | {"CapacityProviderStrategy": [{"CapacityProvider": "other"}, {"CapacityProvider": "arn:aws:ecs:us-east-1:000000000000:capacity-provider/%s"}]}
            AWS::EKS::Cluster | eks:CreateCluster | eks:authenticationMode | {"Name": "c", "AccessConfig": {"AuthenticationMode": "%s"}}
            AWS::EKS::Cluster | eks:CreateCluster | eks:supportType | {"Name": "c", "UpgradePolicy": {"SupportType": "%s"}}
            AWS::EKS::IdentityProviderConfig | eks:AssociateIdentityProviderConfig | eks:issuerUrl | {"ClusterName": "c", "Oidc": {"IssuerUrl": "%s"}}
            AWS::AutoScaling::AutoScalingGroup | autoscaling:CreateAutoScalingGroup | autoscaling:CapacityReservationIds | {"AutoScalingGroupName": "g", "MinSize": "1", "MaxSize": "1", "CapacityReservationSpecification": {"CapacityReservationTarget": {"CapacityReservationIds": ["other", "%s"]}}}
            AWS::AutoScaling::AutoScalingGroup | autoscaling:CreateAutoScalingGroup | autoscaling:InstanceTypes | {"AutoScalingGroupName": "g", "MinSize": "1", "MaxSize": "1", "MixedInstancesPolicy": {"LaunchTemplate": {"LaunchTemplateSpecification": {"LaunchTemplateId": "lt-1", "Version": "1"}, "Overrides": [{"InstanceType": "%s"}]}}}
            AWS::AutoScaling::AutoScalingGroup | autoscaling:CreateAutoScalingGroup | autoscaling:TrafficSourceIdentifiers | {"AutoScalingGroupName": "g", "MinSize": "1", "MaxSize": "1", "TrafficSources": [{"Identifier": "other", "Type": "elb"}, {"Identifier": "%s", "Type": "elb"}]}
            AWS::AutoScaling::AutoScalingGroup | autoscaling:CreateAutoScalingGroup | autoscaling:VPCZoneIdentifiers | {"AutoScalingGroupName": "g", "MinSize": "1", "MaxSize": "1", "VPCZoneIdentifier": [["other", "subnet-z"], ["%s,subnet-y"]]}
            AWS::ElastiCache::CacheCluster | elasticache:CreateCacheCluster | elasticache:CacheNodeType | {"ClusterName": "c", "Engine": "redis", "CacheNodeType": "%s"}
            AWS::ElastiCache::ReplicationGroup | elasticache:CreateReplicationGroup | elasticache:EngineVersion | {"ReplicationGroupId": "g", "EngineVersion": "%s"}
            AWS::ElastiCache::ServerlessCache | elasticache:CreateServerlessCache | elasticache:DataStorageUnit | {"ServerlessCacheName": "c", "Engine": "valkey", "CacheUsageLimits": {"DataStorage": {"Maximum": 10, "Unit": "%s"}}}
            AWS::ElastiCache::User | elasticache:CreateUser | elasticache:UserAuthenticationMode | {"UserId": "u", "AuthenticationMode": {"Type": "%s"}}
            AWS::ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:ListenerProtocol | {"LoadBalancerName": "b", "Listeners": [{"Protocol": "HTTPS"}, {"Protocol": "%s"}]}
            AWS::ElasticLoadBalancingV2::Listener | elasticloadbalancing:CreateListener | elasticloadbalancing:ListenerProtocol | {"LoadBalancerArn": "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/b/0123456789abcdef", "Protocol": "%s"}
            AWS::ElasticLoadBalancingV2::Listener | elasticloadbalancing:CreateListener | elasticloadbalancing:SecurityPolicy | {"LoadBalancerArn": "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/b/0123456789abcdef", "Protocol": "HTTPS", "SslPolicy": "%s"}
            AWS::Events::Rule | events:PutRule | events:detail.service | {"Name": "r", "EventPattern": {"detail": {"service": ["%s"]}}}
            AWS::Events::Rule | events:PutRule | events:source | {"Name": "r", "EventPattern": "{\\"source\\": [\\"%s\\"]}"}
            AWS::Events::Rule | events:PutTargets | events:TargetArn | {"Name": "r", "Targets": [{"Id": "a", "Arn": "arn:aws:sqs:us-east-1:000000000000:other"}, {"Id": "b", "Arn": "arn:aws:sqs:us-east-1:000000000000:%s"}]}
            AWS::Lambda::NetworkConnector | lambda:CreateNetworkConnector | lambda:SecurityGroupIds | {"Name": "n", "Configuration": {"VpcEgressConfiguration": {"SecurityGroupIds": ["%s"]}}}
            AWS::RDS::DBClusterEndpoint | rds:CreateDBClusterEndpoint | rds:EndpointType | {"DBClusterIdentifier": "c", "DBClusterEndpointIdentifier": "e", "CustomEndpointType": "%s"}
            AWS::S3::Bucket | s3:PutInventoryConfiguration | s3:InventoryAccessibleOptionalFields | {"BucketName": "b", "InventoryConfigurations": [{"Id": "i", "OptionalFields": ["Size", "%s"]}]}
            AWS::S3Tables::TableBucket | s3tables:CreateTableBucket | s3tables:KMSKeyArn | {"TableBucketName": "b", "EncryptionConfiguration": {"SSEAlgorithm": "aws:kms", "KMSKeyArn": "arn:aws:kms:us-east-1:000000000000:key/%s"}}
            AWS::S3Tables::TableBucket | s3tables:CreateTableBucket | s3tables:SSEAlgorithm | {"TableBucketName": "b", "EncryptionConfiguration": {"SSEAlgorithm": "%s"}}
            AWS::S3Vectors::Index | s3vectors:CreateIndex | s3vectors:kmsKeyArn | {"VectorBucketName": "b", "IndexName": "i", "EncryptionConfiguration": {"SseType": "aws:kms", "KmsKeyArn": "arn:aws:kms:us-east-1:000000000000:key/%s"}}
            AWS::S3Vectors::VectorBucket | s3vectors:CreateVectorBucket | s3vectors:sseType | {"VectorBucketName": "b", "EncryptionConfiguration": {"SseType": "%s"}}
            AWS::SNS::Topic | sns:Subscribe | sns:Endpoint | {"TopicName": "t", "Subscription": [{"Protocol": "email", "Endpoint": "%s"}]}
            """)
    void aKeyOfAMemberInsideAStructureIsCheckedWithIt(String type, String action, String key, String properties) {
        String deny = statement("Allow", "*") + """
                ,{"Effect":"Deny","Action":"%s","Resource":"*",
                 "Condition":{"ForAnyValue:StringLike":{"%s":"*denied"}}}""".formatted(action, key);
        assertRefused(() -> create(deny, type, properties.formatted("denied")));
        assertDoesNotThrow(() -> create(deny, type, properties.formatted("allowed")));
        String allow = """
                {"Effect":"Allow","NotAction":"%s","Resource":"*"},
                {"Effect":"Allow","Action":"%s","Resource":"*",
                 "Condition":{"ForAnyValue:StringLike":{"%s":"*allowed"}}}""".formatted(action, action, key);
        assertRefused(() -> create(allow, type, properties.formatted("denied")));
        assertDoesNotThrow(() -> create(allow, type, properties.formatted("allowed")));
    }

    /** "The policy enforces the VPC requirement when creating or updating projects.", and so do those of others. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            cache | "Cache": {"Type": "LOCAL"} | "Name": "p"
            logsConfig.s3Logs | "LogsConfig": {"S3Logs": {"Status": "DISABLED"}} \
            | "LogsConfig": {"CloudWatchLogs": {"Status": "ENABLED"}}
            secondarySources.buildspec | "SecondarySources": [{"Type": "S3"}, {"Type": "S3", "BuildSpec": "b"}] \
            | "SecondarySources": [{"Type": "S3"}]
            source | "Source": {"Type": "NO_SOURCE"} | "Name": "p"
            source.buildspec | "Source": {"Type": "NO_SOURCE", "BuildSpec": "b"} | "Source": {"Type": "NO_SOURCE"}
            vpcConfig | "VpcConfig": {"Subnets": ["subnet-1"]} | "Name": "p"
            vpcConfig.vpcId | "VpcConfig": {"VpcId": "vpc-1"} | "VpcConfig": {"Subnets": ["subnet-1"]}
            """)
    void aProjectIsCheckedOnWhetherItsTemplateHasASetting(String key, String given, String left) {
        String type = "AWS::CodeBuild::Project";
        String statement = "{\"Effect\": \"%s\", \"Action\": \"codebuild:CreateProject\", \"Resource\": \"*\", "
                + "\"Condition\": {\"Null\": {\"codebuild:" + key + "\": \"false\"}}}";
        String allow = statement.formatted("Allow");
        assertDoesNotThrow(() -> create(allow, type, "{" + given + "}"));
        assertRefused(() -> create(allow, type, "{" + left + "}"));
        String deny = statement("Allow", "codebuild:CreateProject") + "," + statement.formatted("Deny");
        assertRefused(() -> create(deny, type, "{" + given + "}"));
        assertDoesNotThrow(() -> create(deny, type, "{" + left + "}"));
    }

    /** A template has the whole definition of a rule, so one that names its log groups by ARN names none by name. */
    @Test
    void aRuleOfAStackHasTheKeyOfTheListItsDefinitionGivesAlone() {
        String byName = """
                {"Effect":"Allow","Action":"cloudwatch:PutInsightRule","Resource":"*",
                 "Condition":{"ForAllValues:StringLike":{"cloudwatch:requestInsightRuleLogGroups":"app-*"},
                   "Null":{"cloudwatch:requestInsightRuleLogGroups":"false"}}}""";
        String type = "AWS::CloudWatch::InsightRule";
        String rule = "{\"RuleName\": \"r\", \"RuleBody\": \"{\\\"%s\\\": [\\\"%s\\\"]}\"}";
        assertDoesNotThrow(() -> create(byName, type, rule.formatted("LogGroupNames", "app-1")));
        assertRefused(() -> create(byName, type, rule.formatted("LogGroupNames", "audit")));
        assertRefused(() -> create(byName, type, rule.formatted("LogGroupARNs", "app-1")));
    }

    /** A switch the template leaves out is off, whether AWS's handler says so in its request or not. */
    @Test
    void aProjectWithoutASwitchPassesAPolicyThatWantsItOff() {
        String off = """
                {"Effect":"Allow","Action":"codebuild:CreateProject","Resource":"*",
                 "Condition":{"Bool":{"codebuild:environment.privilegedMode":"false"}}}""";
        String type = "AWS::CodeBuild::Project";
        assertDoesNotThrow(() -> create(off, type, "{\"Environment\": {\"Type\": \"LINUX_CONTAINER\"}}"));
        assertRefused(() -> create(off, type, "{\"Environment\": {\"PrivilegedMode\": true}}"));
    }

    /** "only if a launch template and the version number of the launch template are specified" */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            true  | "LaunchTemplate": {"LaunchTemplateId": "lt-1", "Version": "3"}
            false | "LaunchTemplate": {"LaunchTemplateName": "t", "Version": "$Latest"}
            false | "LaunchTemplate": {"LaunchTemplateName": "t"}
            false | "LaunchConfigurationName": "c"
            true  | "MixedInstancesPolicy": {"LaunchTemplate": {"LaunchTemplateSpecification": {"LaunchTemplateId": "lt-1", "Version": 3}}}
            false | "MixedInstancesPolicy": {"LaunchTemplate": {"LaunchTemplateSpecification": {"LaunchTemplateId": "lt-1", "Version": "3"}, "Overrides": [{"LaunchTemplateSpecification": {"LaunchTemplateId": "lt-2"}}]}}
            """)
    void aGroupIsMadeOnlyOfANumberedLaunchTemplateVersion(boolean made, String launched) {
        String numbered = """
                {"Effect":"Allow","Action":"autoscaling:CreateAutoScalingGroup","Resource":"*",
                 "Condition":{"Bool":{"autoscaling:LaunchTemplateVersionSpecified":"true"}}}""";
        Executable create = () -> create(numbered, "AWS::AutoScaling::AutoScalingGroup",
                "{\"AutoScalingGroupName\": \"g\", \"MinSize\": \"1\", \"MaxSize\": \"1\", " + launched + "}");
        if (made) {
            assertDoesNotThrow(create);
        } else {
            assertRefused(create);
        }
    }

    /** No AWS page says whether the handler's request is a forced one, so neither answer is held against a caller. */
    @Test
    void aGroupIsDeletedByAStackWhateverIsSaidOfAForcedDelete() {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode().put("AutoScalingGroupName", "one");
        for (String forced : List.of("true", "false")) {
            String deny = """
                    {"Effect":"Deny","Action":"autoscaling:DeleteAutoScalingGroup","Resource":"*",
                     "Condition":{"Bool":{"autoscaling:ForceDelete":"%s"}}}""".formatted(forced);
            assertEquals(Optional.empty(), delete("AWS::AutoScaling::AutoScalingGroup", template,
                    statement("Allow", "autoscaling:*"), deny));
        }
    }

    /** The user guide: "Default 'EMAIL' if no key is present in the request", as the resource's own default is. */
    @Test
    void aCertificateWithoutAMethodIsCheckedAsOneValidatedByEmail() {
        String deny = statement("Allow", "*") + """
                ,{"Effect":"Deny","Action":"acm:RequestCertificate","Resource":"*",
                 "Condition":{"StringLike":{"acm:ValidationMethod":"EMAIL"}}}""";
        String type = "AWS::CertificateManager::Certificate";
        assertRefused(() -> create(deny, type, "{\"DomainName\": \"example.com\"}"));
        assertDoesNotThrow(() -> create(deny, type,
                "{\"DomainName\": \"example.com\", \"ValidationMethod\": \"DNS\"}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:artifacts.encryptionDisabled | {"Name": "p", "Artifacts": {"EncryptionDisabled": %s}}
            AWS::Batch::JobDefinition | batch:RegisterJobDefinition | batch:Privileged | {"Type": "container", "ContainerProperties": {"Image": "i", "Privileged": %s}}
            AWS::Batch::JobDefinition | batch:RegisterJobDefinition | batch:Privileged | {"Type": "multinode", "NodeProperties": {"NumNodes": 2, "MainNode": 0, "NodeRangeProperties": [{"TargetNodes": "0", "Container": {"Image": "i"}}, {"TargetNodes": "1", "Container": {"Image": "i", "Privileged": %s}}]}}
            AWS::Batch::JobDefinition | batch:RegisterJobDefinition | batch:EKSPrivileged | {"Type": "container", "EksProperties": {"PodProperties": {"Containers": [{"Image": "i"}], "InitContainers": [{"Image": "i", "SecurityContext": {"Privileged": %s}}]}}}
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:environment.privilegedMode | {"Name": "p", "Environment": {"PrivilegedMode": %s}}
            AWS::CodeBuild::ReportGroup | codebuild:CreateReportGroup | codebuild:exportConfig.s3Destination.encryptionDisabled | {"ExportConfig": {"S3Destination": {"EncryptionDisabled": %s}}}
            AWS::ECS::TaskDefinition | ecs:RegisterTaskDefinition | ecs:privileged | {"Family": "f", "ContainerDefinitions": [{"Name": "a"}, {"Name": "b", "Privileged": %s}]}
            AWS::EKS::Cluster | eks:CreateCluster | eks:bootstrapClusterCreatorAdminPermissions | {"Name": "c", "AccessConfig": {"BootstrapClusterCreatorAdminPermissions": %s}}
            AWS::EKS::Cluster | eks:CreateCluster | eks:endpointPublicAccess | {"Name": "c", "ResourcesVpcConfig": {"EndpointPublicAccess": %s}}
            """)
    void aSwitchInsideAStructureIsCheckedAsItIsSet(String type, String action, String key, String properties) {
        String deny = statement("Allow", action) + """
                ,{"Effect":"Deny","Action":"%s","Resource":"*","Condition":{"Bool":{"%s":"true"}}}"""
                .formatted(action, key);
        assertRefused(() -> create(deny, type, properties.formatted("true")));
        assertRefused(() -> create(deny, type, properties.formatted("\"true\"")));
        assertDoesNotThrow(() -> create(deny, type, properties.formatted("false")));
    }

    /** What a template leaves out of a replication group is what the request holds without it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AtRestEncryptionEnabled | "Port": 6379 | "AtRestEncryptionEnabled": true
            AtRestEncryptionEnabled | "AtRestEncryptionEnabled": "false" | "AtRestEncryptionEnabled": "true"
            AuthTokenEnabled | "TransitEncryptionEnabled": true | "AuthToken": "a-token-of-the-group"
            ClusterModeEnabled | "NumNodeGroups": 1 | "NumNodeGroups": 2
            ClusterModeEnabled | "NodeGroupConfiguration": [{"ReplicaCount": 1}] | "NodeGroupConfiguration": [{"ReplicaCount": 1}, {"ReplicaCount": 1}]
            ClusterModeEnabled | "NumNodeGroups": 2, "ClusterMode": "compatible" | "NumNodeGroups": 2, "ClusterMode": "enabled"
            MultiAZEnabled | "PreferredCacheClusterAZs": ["us-east-1a", "us-east-1b"] | "MultiAZEnabled": true
            TransitEncryptionEnabled | "Port": 6379 | "TransitEncryptionEnabled": true
            TransitEncryptionEnabled | "TransitEncryptionEnabled": true, "TransitEncryptionMode": "preferred" | "TransitEncryptionEnabled": true, "TransitEncryptionMode": "required"
            """)
    void aReplicationGroupIsCheckedWithWhatItsTemplateLeavesOut(String key, String refused, String allowed) {
        String action = "elasticache:CreateReplicationGroup";
        String type = "AWS::ElastiCache::ReplicationGroup";
        String group = "{\"ReplicationGroupId\": \"g\", %s}";
        String may = """
                {"Effect":"Allow","Action":"%s","Resource":"*","Condition":{"Bool":{"elasticache:%s":"true"}}}"""
                .formatted(action, key);
        assertRefused(() -> create(may, type, group.formatted(refused)));
        assertDoesNotThrow(() -> create(may, type, group.formatted(allowed)));
        String mayNot = statement("Allow", action) + """
                ,{"Effect":"Deny","Action":"%s","Resource":"*","Condition":{"Bool":{"elasticache:%s":"false"}}}"""
                .formatted(action, key);
        assertRefused(() -> create(mayNot, type, group.formatted(refused)));
        assertDoesNotThrow(() -> create(mayNot, type, group.formatted(allowed)));
    }

    /** The replicas and the node groups are counted over all that a template configures. */
    @Test
    void everyNodeGroupOfAReplicationGroupIsWithinTheLimit() {
        String may = """
                {"Effect":"Allow","Action":"elasticache:CreateReplicationGroup","Resource":"*","Condition":{
                 "NumericLessThanEquals":{"elasticache:NumNodeGroups":"2","elasticache:ReplicasPerNodeGroup":"3"}}}""";
        String group = "{\"NodeGroupConfiguration\": [{\"ReplicaCount\": 1}, {\"ReplicaCount\": %s}%s]}";
        String type = "AWS::ElastiCache::ReplicationGroup";
        assertDoesNotThrow(() -> create(may, type, group.formatted("3", "")));
        assertRefused(() -> create(may, type, group.formatted("4", "")));
        assertRefused(() -> create(may, type, group.formatted("3", ", {\"ReplicaCount\": 1}")));
    }

    /** The key of a control plane configuration says that the request has one, whatever it sets. */
    @ParameterizedTest
    @CsvSource({"kubeApiServerConfig, KubeApiServerConfig", "kubeSchedulerConfig, KubeSchedulerConfig",
            "kubeControllerManagerConfig, KubeControllerManagerConfig"})
    void aConfigurationIsCheckedAsPresentWhereTheTemplateHasOne(String key, String property) {
        String deny = statement("Allow", "eks:CreateCluster") + """
                ,{"Effect":"Deny","Action":"eks:CreateCluster","Resource":"*",
                 "Condition":{"Bool":{"eks:%s":"true"}}}""".formatted(key);
        assertRefused(() -> create(deny, "AWS::EKS::Cluster",
                "{\"Name\": \"c\", \"" + property + "\": {\"A\": \"b\"}}"));
        assertDoesNotThrow(() -> create(deny, "AWS::EKS::Cluster", "{\"Name\": \"c\"}"));
    }

    /** A schema does not say which of the actions a change makes, so a role that may make one is let through. */
    @Test
    void anUpdateNeedsOneOfTheActionsItsHandlerMayNeed() {
        assertDoesNotThrow(() -> change(statement("Allow", "s3tables:DeleteTableBucketReplication"), Work.UPDATE));
        AwsException refused = assertRefused(() -> change(statement("Allow", "s3tables:DeleteTableBucket"),
                Work.UPDATE));
        assertTrue(refused.getMessage().contains(" At least one of these is needed: "), refused.getMessage());
        assertTrue(refused.getMessage().contains("s3tables:PutTableBucketEncryption"), refused.getMessage());
        assertRefused(() -> change(statement("Allow", "s3tables:DeleteTableBucketReplication"), Work.TAG));
        assertDoesNotThrow(() -> change(statement("Allow", "s3tables:TagResource"), Work.TAG));
    }

    /** The right to change one property is none to change another; where AWS does not say whose it is, any will do. */
    @ParameterizedTest
    @CsvSource({
            "AWS::Lambda::Function, Code, lambda:UpdateFunctionCode, lambda:PutFunctionConcurrency",
            "AWS::Lambda::Function, Role, lambda:UpdateFunctionConfiguration, lambda:UpdateFunctionCode",
            "AWS::CloudFormation::StackSet, TemplateBody, cloudformation:UpdateStackSet,"
                    + " cloudformation:DeleteStackInstances",
            "AWS::Transfer::User, Role, transfer:UpdateUser, transfer:ImportSshPublicKey",
            "AWS::CloudTrail::Trail, S3BucketName, cloudtrail:UpdateTrail, cloudtrail:StopLogging",
            "AWS::KMS::Key, Enabled, kms:EnableKey, kms:DisableKey",
            "AWS::SNS::Topic, Subscription, sns:Subscribe, sns:Unsubscribe",
            "AWS::Events::Rule, Targets, events:PutTargets, events:RemoveTargets",
            "AWS::Logs::DeliveryDestination, DeliveryDestinationPolicy, logs:PutDeliveryDestinationPolicy,"
                    + " logs:DeleteDeliveryDestinationPolicy",
            "AWS::EC2::Instance, IamInstanceProfile, ec2:AssociateIamInstanceProfile,"
                    + " ec2:DisassociateIamInstanceProfile",
            "AWS::RDS::DBCluster, EnableInternetAccessGateway, rds:EnableInternetAccessGateway,"
                    + " rds:DisableInternetAccessGateway",
            "AWS::ElasticLoadBalancingV2::LoadBalancer, SecurityGroups, elasticloadbalancing:SetSecurityGroups,"
                    + " elasticloadbalancing:SetIpAddressType",
            "AWS::RDS::DBInstance, VPCSecurityGroups, rds:ModifyDBInstance, rds:RebootDBInstance",
            "AWS::Redshift::Cluster, ResourceAction, redshift:PauseCluster, redshift:ModifyCluster",
            "AWS::Redshift::Cluster, ResourceAction, redshift:ResumeCluster, redshift:RebootCluster",
            "AWS::Redshift::Cluster, ResourceAction, redshift:FailoverPrimaryCompute, redshift:ModifyCluster",
            "AWS::KinesisFirehose::DeliveryStream, S3DestinationConfiguration, firehose:UpdateDestination,"
                    + " firehose:StopDeliveryStreamEncryption",
            "AWS::Logs::LogGroup, FieldIndexPolicies, logs:PutIndexPolicy, logs:PutRetentionPolicy"})
    void aChangedPropertyNeedsAnActionThatWritesIt(String type, String property, String needed, String other) {
        assertDoesNotThrow(() -> write(needed, type, Grant.GIVE, property));
        AwsException refused = assertRefused(() -> write(other, type, Grant.GIVE, property));
        assertTrue(refused.getMessage().contains(CfnStackWaits.spelled(needed)), refused.getMessage());
        assertDoesNotThrow(() -> write(other, type, Grant.GIVE, "NamedInNoTable"));
        assertRefused(() -> write(other, type, Grant.GIVE, "NamedInNoTable", property));
    }

    /** What gives a property does not take an entry of it away; where AWS leaves open which does, either will do. */
    @ParameterizedTest
    @CsvSource({
            "AWS::SNS::Topic, Subscription, sns:Subscribe, sns:Unsubscribe, false",
            "AWS::KMS::Key, Enabled, kms:EnableKey, kms:DisableKey, false",
            "AWS::Lambda::Function, ReservedConcurrentExecutions, lambda:PutFunctionConcurrency,"
                    + " lambda:DeleteFunctionConcurrency, true",
            "AWS::Logs::LogGroup, RetentionInDays, logs:PutRetentionPolicy, logs:DeleteRetentionPolicy, true",
            "AWS::Logs::LogGroup, FieldIndexPolicies, logs:PutIndexPolicy, logs:DeleteIndexPolicy, true"})
    void aPropertyIsTakenAwayByTheActionThatDoes(String type, String property, String giving, String taking,
                                                 boolean either) {
        assertRefused(() -> write(taking, type, Grant.GIVE, property));
        for (Grant grant : List.of(Grant.TAKE, Grant.DROP)) {
            assertDoesNotThrow(() -> write(taking, type, grant, property));
        }
        assertDoesNotThrow(() -> write(giving, type, Grant.TAKE, property));
        if (either) {
            assertDoesNotThrow(() -> write(giving, type, Grant.DROP, property));
        } else {
            assertRefused(() -> write(giving, type, Grant.DROP, property));
        }
    }

    /** The policy of a stream is on the stream, and not on its table. */
    @Test
    void aPolicyOfAnotherResourceIsAskedForThere() {
        String table = "arn:aws:dynamodb:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":table/orders";
        String stream = table + "/stream/2026-01-01T00:00:00.000";
        Map<String, List<Grant>> policy = Map.of("StreamSpecification/ResourcePolicy", List.of(Grant.GIVE));
        for (Map<String, String> held : List.of(Map.of("Arn", table), Map.of("Arn", table, "StreamArn", stream))) {
            assertDoesNotThrow(() -> grant(table + "/stream/*", policy, held));
        }
        assertRefused(() -> grant(table, policy, Map.of("Arn", table, "StreamArn", stream)));
    }

    private static void grant(String resource, Map<String, List<Grant>> grants, Map<String, String> held) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(on("Allow", "dynamodb:PutResourcePolicy",
                resource)))).requireGrants("AWS::DynamoDB::Table", grants, null, UnaryOperator.identity(), "orders",
                held, CfnUpdatedValues.NONE, REGION);
    }

    private static void write(String action, String type, Grant grant, String... properties) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statement("Allow", action)))).requireWritten(type,
                Arrays.stream(properties).collect(Collectors.toMap(UnaryOperator.identity(),
                        property -> List.of(grant))), null, UnaryOperator.identity(), "a", Map.of(),
                CfnUpdatedValues.NONE, REGION);
    }

    /** The request that makes the resource does not take each of its properties. */
    @Test
    void aCreateNeedsTheActionOfWhatItsOwnRequestDoesNotTake() {
        String type = "AWS::Logs::DeliveryDestination";
        String destination = "{\"Name\": \"n\", \"DeliveryDestinationPolicy\": {%s}}";
        String shared = destination.formatted("\"DeliveryDestinationPolicy\": {\"Statement\": []}");
        String create = statement("Allow", "logs:PutDeliveryDestination");
        String share = "logs:PutDeliveryDestinationPolicy";

        assertTrue(assertRefused(() -> create(create, type, shared)).getMessage().contains(share));
        assertDoesNotThrow(() -> create(create + "," + statement("Allow", share), type, shared));
        assertDoesNotThrow(() -> create(create, type, destination.formatted("")));

        String stream = "{\"TableName\": \"t\", \"StreamSpecification\": {\"StreamViewType\": \"KEYS_ONLY\"%s}}";
        String policy = ", \"ResourcePolicy\": {\"PolicyDocument\": {}}";
        String table = statement("Allow", "dynamodb:CreateTable");
        assertTrue(assertRefused(() -> create(table, "AWS::DynamoDB::Table", stream.formatted(policy)))
                .getMessage().contains("dynamodb:PutResourcePolicy"));
        assertDoesNotThrow(() -> create(table, "AWS::DynamoDB::Table", stream.formatted("")));
        assertRefused(() -> create(table, "AWS::DynamoDB::GlobalTable",
                "{\"TableName\": \"t\", \"Replicas\": [{\"Region\": \"us-east-1\"" + policy + "}]}"));

        String rule = "{\"Name\": \"n\", \"Targets\": [{\"Id\": \"a\", \"Arn\": \"b\"}]}";
        assertTrue(assertRefused(() -> create(statement("Allow", "events:PutRule"), "AWS::Events::Rule", rule))
                .getMessage().contains("events:PutTargets"));
    }

    /** The request that makes a log group has no index policy, so the one a template declares is put by its own. */
    @Test
    void aLogGroupIsMadeWithAnIndexPolicyOnlyByWhoMayPutOne() {
        String type = "AWS::Logs::LogGroup";
        String create = statement("Allow", "logs:CreateLogGroup");
        String put = "logs:PutIndexPolicy";
        String indexed = "{\"FieldIndexPolicies\": [{\"Fields\": [\"RequestId\"]}]}";

        assertTrue(assertRefused(() -> create(create, type, indexed)).getMessage().contains(put));
        assertDoesNotThrow(() -> create(create + "," + statement("Allow", put), type, indexed));
        assertRefused(() -> create(statement("Allow", put), type, indexed));
        assertDoesNotThrow(() -> create(create, type, "{\"FieldIndexPolicies\": []}"));
        assertDoesNotThrow(() -> create(create, type, "{}"));
    }

    /** A property the service's create takes no member for is set by a request of its own, unless it is the default. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:ModifyLoadBalancerAttributes \
                | "AccessLoggingPolicy": {"Enabled": true, "S3BucketName": "logs"} \
                | "AccessLoggingPolicy": {"Enabled": false, "S3BucketName": "logs"}
            ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:ModifyLoadBalancerAttributes \
                | "ConnectionDrainingPolicy": {"Enabled": true} | "ConnectionDrainingPolicy": {"Enabled": "false"}
            ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:ModifyLoadBalancerAttributes \
                | "ConnectionSettings": {"IdleTimeout": 10} | "LoadBalancerName": "a"
            ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:ModifyLoadBalancerAttributes \
                | "CrossZone": true | "CrossZone": false
            ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:ModifyCapacityReservation \
                | "MinimumLoadBalancerCapacity": {"CapacityUnits": 100} | "Scheme": "internal"
            ElasticLoadBalancingV2::LoadBalancer | elasticloadbalancing:SetSecurityGroups \
                | "EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic": "off" \
                | "EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic": "on", "SecurityGroups": ["sg-1"]
            Logs::LogGroup | logs:PutRetentionPolicy | "RetentionInDays": 7 | "LogGroupClass": "STANDARD"
            GlobalAccelerator::Accelerator | globalaccelerator:UpdateAcceleratorAttributes \
                | "Name": "a", "FlowLogsEnabled": true | "Name": "a", "FlowLogsEnabled": false
            CloudTrail::Trail | cloudtrail:PutEventConfiguration \
                | "AggregationConfigurations": [{"EventCategory": "Data", "Templates": ["API_ACTIVITY"]}] \
                | "AggregationConfigurations": []
            DynamoDB::Table | dynamodb:UpdateContinuousBackups \
                | "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true} \
                | "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": false}
            DynamoDB::Table | dynamodb:UpdateContributorInsights \
                | "ContributorInsightsSpecification": {"Enabled": true} \
                | "ContributorInsightsSpecification": {"Enabled": false}
            DynamoDB::Table | dynamodb:EnableKinesisStreamingDestination \
                | "KinesisStreamSpecification": {"StreamArn": "arn:aws:kinesis:us-east-1:000000000000:stream/s"} \
                | "BillingMode": "PAY_PER_REQUEST"
            DynamoDB::GlobalTable | dynamodb:UpdateContinuousBackups \
                | "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2", "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true}}] \
                | "Replicas": [{"Region": "us-east-1", "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": false}}]
            DynamoDB::GlobalTable | dynamodb:EnableKinesisStreamingDestination \
                | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": "a"}}] \
                | "Replicas": [{"Region": "us-east-1"}]
            Cognito::UserPool | cognito-idp:SetUserPoolMfaConfig \
                | "EnabledMfas": ["SOFTWARE_TOKEN_MFA"] | "MfaConfiguration": "OFF", "EnabledMfas": []
            Cognito::UserPool | cognito-idp:SetUserPoolMfaConfig \
                | "WebAuthnRelyingPartyID": "example.com" | "UserPoolName": "a"
            Lambda::Function | lambda:PutFunctionConcurrency | "ReservedConcurrentExecutions": 0 | "MemorySize": 128
            Lambda::Function | lambda:PutFunctionRecursionConfig \
                | "RecursiveLoop": "Allow" | "RecursiveLoop": "Terminate"
            Kinesis::Stream | kinesis:IncreaseStreamRetentionPeriod \
                | "RetentionPeriodHours": 48 | "RetentionPeriodHours": 24
            Kinesis::Stream | kinesis:EnableEnhancedMonitoring \
                | "DesiredShardLevelMetrics": ["ALL"] | "DesiredShardLevelMetrics": []
            EFS::FileSystem | elasticfilesystem:PutLifecycleConfiguration \
                | "LifecyclePolicies": [{"TransitionToIA": "AFTER_30_DAYS"}] | "LifecyclePolicies": []
            DocDB::DBClusterParameterGroup | rds:ModifyDBClusterParameterGroup \
                | "Parameters": {"tls": "disabled"} | "Parameters": {}
            ElastiCache::ParameterGroup | elasticache:ModifyCacheParameterGroup \
                | "Properties": {"cluster-enabled": "no"} | "Properties": {}
            Neptune::DBClusterParameterGroup | rds:ModifyDBClusterParameterGroup \
                | "Parameters": {"neptune_enforce_ssl": 0} | "Parameters": {}
            Neptune::DBParameterGroup | rds:ModifyDBParameterGroup \
                | "Parameters": {"neptune_query_timeout": 1} | "Parameters": {}
            RDS::DBClusterParameterGroup | rds:ModifyDBClusterParameterGroup \
                | "Parameters": {"rds.force_ssl": 0} | "Parameters": {}
            RDS::DBParameterGroup | rds:ModifyDBParameterGroup | "Parameters": {"rds.force_ssl": 0} | "Parameters": {}
            RDS::OptionGroup | rds:ModifyOptionGroup \
                | "OptionConfigurations": [{"OptionName": "NNE"}] | "OptionConfigurations": []
            Redshift::ClusterParameterGroup | redshift:ModifyClusterParameterGroup \
                | "Parameters": [{"ParameterName": "require_ssl", "ParameterValue": "false"}] | "Parameters": []
            Redshift::Cluster | redshift:ModifyClusterMaintenance \
                | "DeferMaintenance": true, "DeferMaintenanceDuration": 7 | "DeferMaintenance": false
            RDS::DBInstance | rds:StartDBInstanceAutomatedBackupsReplication \
                | "AutomaticBackupReplicationRegion": "us-west-2" | "BackupRetentionPeriod": 7
            Backup::LogicallyAirGappedBackupVault | backup:AssociateBackupVaultMpaApprovalTeam \
                | "MpaApprovalTeamArn": "arn:aws:mpa:us-east-1:000000000000:approval-team/a" | "MinRetentionDays": 7
            CodeBuild::Project | codebuild:CreateWebhook \
                | "Triggers": {"Webhook": true} | "Triggers": {"Webhook": false}
            S3::Bucket | s3:PutBucketAbac | "AbacStatus": "Enabled" | "AbacStatus": "Disabled"
            CodePipeline::Pipeline | codepipeline:DisableStageTransition \
                | "DisableInboundStageTransitions": [{"StageName": "Deploy", "Reason": "a"}] \
                | "DisableInboundStageTransitions": []
            SSM::PatchBaseline | ssm:RegisterDefaultPatchBaseline | "DefaultBaseline": true | "DefaultBaseline": false
            SSM::PatchBaseline | ssm:RegisterPatchBaselineForPatchGroup | "PatchGroups": ["web"] | "PatchGroups": []
            SecurityHub::Hub | securityhub:UpdateSecurityHubConfiguration \
                | "AutoEnableControls": false | "AutoEnableControls": true
            SecurityHub::Standard | securityhub:UpdateStandardsControl \
                | "DisabledStandardsControls": [{"StandardsControlArn": "a"}] | "DisabledStandardsControls": []
            IoT::SoftwarePackageVersion | iot:AssociateSbomWithPackageVersion \
                | "Sbom": {"S3Location": {"Bucket": "b", "Key": "k", "Version": "v"}} | "PackageName": "p"
            IoT::DomainConfiguration | iot:UpdateDomainConfiguration \
                | "DomainConfigurationStatus": "DISABLED" | "DomainConfigurationStatus": "ENABLED"
            AmazonMQ::Configuration | mq:UpdateConfiguration | "Data": "PGJyb2tlci8+" | "Name": "a"
            Lambda::Version | lambda:PutRuntimeManagementConfig \
                | "RuntimePolicy": {"UpdateRuntimeOn": "Manual"} | "Description": "a"
            ApiGateway::Stage | apigateway:PATCH \
                | "MethodSettings": [{"HttpMethod": "*", "LoggingLevel": "INFO"}] | "MethodSettings": []
            ApiGateway::Stage | apigateway:PATCH | "ClientCertificateId": "c1" | "Description": "a"
            ApiGateway::Deployment | apigateway:PATCH \
                | "StageDescription": {"ClientCertificateId": "c1"} | "StageDescription": {"Description": "a"}
            EC2::Volume | ec2:ModifyVolumeAttribute | "AutoEnableIO": true | "AutoEnableIO": false
            EC2::NetworkInterfaceAttachment | ec2:ModifyNetworkInterfaceAttribute \
                | "DeleteOnTermination": true | "DeleteOnTermination": false
            EC2::NetworkInterfaceAttachment | ec2:ModifyNetworkInterfaceAttribute \
                | "DeviceIndex": "1" | "DeviceIndex": "1", "DeleteOnTermination": false
            EC2::TransitGateway | ec2:ModifyTransitGateway \
                | "EncryptionSupport": "enable" | "EncryptionSupport": "disable"
            """)
    void aCreateNeedsTheActionThatGivesWhatItsRequestTakesNoMemberFor(String type, String action, String property,
                                                                      String without) {
        String policy = statement("Allow", "*") + "," + statement("Deny", action);

        assertTrue(assertRefused(() -> create(policy, "AWS::" + type, "{" + property + "}")).getMessage()
                .contains(action));
        assertDoesNotThrow(() -> create(policy, "AWS::" + type, "{" + without + "}"));
    }

    /** What the resource may be made with anyway does not say whether the handler makes a request for it. */
    @Test
    void aCreateDoesNotAskForAValueTheResourceMayHaveAnyway() {
        assertDoesNotThrow(() -> create(statement("Allow", "elasticfilesystem:CreateFileSystem"),
                "AWS::EFS::FileSystem", "{\"BackupPolicy\": {\"Status\": \"ENABLED\"}}"));
        assertDoesNotThrow(() -> create(statement("Allow", "logs:CreateLogGroup"), "AWS::Logs::LogGroup",
                "{\"BearerTokenAuthenticationEnabled\": false}"));
    }

    /** The webhook of a project is made with what its Triggers say, by a request of its own. */
    @ParameterizedTest
    @CsvSource({"buildType, BUILD_BATCH, BUILD", "scopeConfiguration.scope, GITHUB_GLOBAL, GITHUB_ORGANIZATION",
        "scopeConfiguration.name, denied, allowed", "scopeConfiguration.domain, denied.example, allowed.example"})
    void aWebhookIsMadeWithTheKeysOfTheProjectsTriggers(String key, String denied, String allowed) {
        String project = """
                {"Name": "built", "Triggers": {"Webhook": %s, %s}}""";
        String triggers = switch (key) {
            case "buildType" -> "\"BuildType\": \"%s\"";
            case "scopeConfiguration.scope" -> "\"ScopeConfiguration\": {\"Name\": \"a\", \"Scope\": \"%s\"}";
            case "scopeConfiguration.name" -> "\"ScopeConfiguration\": {\"Name\": \"%s\"}";
            default -> "\"ScopeConfiguration\": {\"Name\": \"a\", \"Domain\": \"%s\"}";
        };
        String condition = """
                "Condition": {"StringEquals": {"codebuild:%s": "%s"}}}""";
        String denies = statement("Allow", "codebuild:*") + """
                ,{"Effect": "Deny", "Action": "codebuild:CreateWebhook", "Resource": "*",\s"""
                + condition.formatted(key, denied);
        String allows = statement("Allow", "codebuild:CreateProject") + """
                ,{"Effect": "Allow", "Action": "codebuild:CreateWebhook", "Resource": "*",\s"""
                + condition.formatted(key, allowed);

        for (String statements : List.of(denies, allows)) {
            assertRefused(() -> create(statements, "AWS::CodeBuild::Project",
                    project.formatted(true, triggers.formatted(denied))));
            assertDoesNotThrow(() -> create(statements, "AWS::CodeBuild::Project",
                    project.formatted(true, triggers.formatted(allowed))));
            assertDoesNotThrow(() -> create(statements, "AWS::CodeBuild::Project",
                    project.formatted(false, triggers.formatted(denied))));
        }
    }

    /** What says who may use the resource takes its own action when it is made too, unless the create gives it. */
    @Test
    void aCreateNeedsTheActionThatSaysWhoMayUseWhatItMakes() {
        String vault = "AWS::Backup::BackupVault";
        String own = statement("Allow", "backup:CreateBackupVault");
        String storage = "backup-storage:MountCapsule";
        String create = own + "," + statement("Allow", storage);
        String name = "{\"BackupVaultName\": \"kept\", \"AccessPolicy\": ";
        String arn = "arn:aws:backup:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":backup-vault:";
        String put = "backup:PutBackupVaultAccessPolicy";

        assertTrue(assertRefused(() -> create(own, vault, name + "\"\"}")).getMessage().contains(storage));
        assertTrue(assertRefused(() -> create(create, vault, name + "{}}")).getMessage().contains(put));
        assertRefused(() -> create(create + "," + on("Allow", put, arn + "other"), vault, name + "{}}"));
        assertDoesNotThrow(() -> create(create + "," + on("Allow", put, arn + "kept"), vault, name + "{}}"));
        assertDoesNotThrow(() -> create(create, vault, name + "\"\"}"));
        assertDoesNotThrow(() -> create(statement("Allow", "kms:CreateKey"), "AWS::KMS::Key", "{\"KeyPolicy\": {}}"));
    }

    /** The rules that let traffic in take their own action, and a group without one is as closed as it gets. */
    @Test
    void aSecurityGroupIsMadeWithRulesOnlyByWhoMayLetTrafficIn() {
        String type = "AWS::EC2::SecurityGroup";
        String create = statement("Allow", "ec2:CreateSecurityGroup");
        String authorize = "ec2:AuthorizeSecurityGroupIngress";
        String open = "{\"SecurityGroupIngress\": [{\"IpProtocol\": \"-1\", \"CidrIp\": \"0.0.0.0/0\"}]}";

        assertTrue(assertRefused(() -> create(create, type, open)).getMessage().contains(authorize));
        assertDoesNotThrow(() -> create(create + "," + statement("Allow", authorize), type, open));
        assertDoesNotThrow(() -> create(create, type, "{\"SecurityGroupIngress\": []}"));
        assertRefused(() -> create(statement("Allow", authorize), type, open));
    }

    /** What is made with tags, or with a part set by a second request, is what those actions are needed on. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"VpcId": "vpc-1", "Tags": [{"Key": "team", "Value": "red"}]} | ec2:CreateTags
            {"VpcId": "vpc-1", "SecurityGroupIngress": [{"IpProtocol": "-1", "CidrIp": "10.0.0.0/8"}]} \
                | ec2:AuthorizeSecurityGroupIngress
            """)
    void theSecondActionsOfACreateAreNeededOnWhatItMakes(String properties, String action) {
        String type = "AWS::EC2::SecurityGroup";
        String create = statement("Allow", "ec2:CreateSecurityGroup") + ",";
        String arn = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";

        assertDoesNotThrow(() -> create(create + on("Allow", action, arn + "security-group/*"), type, properties,
                Set.of()));
        assertRefused(() -> create(create + on("Allow", action, arn + "instance/*"), type, properties, Set.of()));
        assertRefused(() -> create(statement("Allow", "*") + "," + on("Deny", action, arn + "security-group/*"), type,
                properties, Set.of()));
    }

    /** What CreateStage has no member for is set by an UpdateStage, a request on the stage and not on the API's. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Stage | stages | "AccessLogSetting": {"Format": "$context.requestId"}
            Stage | stages | "ClientCertificateId": "c1"
            Stage | stages | "MethodSettings": [{"HttpMethod": "*", "LoggingLevel": "INFO"}]
            Deployment | deployments | "StageDescription": {"ClientCertificateId": "c1"}
            """)
    void theSettingsOfANewStageAreNeededOnTheStage(String made, String collection, String setting) {
        String type = "AWS::ApiGateway::" + made;
        String patch = "apigateway:PATCH";
        String apis = "arn:aws:apigateway:us-east-1::/restapis/";
        String create = on("Allow", "apigateway:POST", apis + "a1/" + collection);
        String unnamed = "{\"RestApiId\": \"a1\", " + setting + "}";
        String named = "{\"RestApiId\": \"a1\", \"StageName\": \"test\", " + setting + "}";

        for (String stage : List.of("*/stages/*", "a1/stages/*", "a1/stages/test")) {
            assertDoesNotThrow(() -> create(create + "," + on("Allow", patch, apis + stage), type, named), stage);
        }
        for (String other : List.of("a1/stages", "a1/stages/prod", "a2/stages/test")) {
            assertTrue(assertRefused(() -> create(create + "," + on("Allow", patch, apis + other), type, named))
                    .getMessage().contains(patch), other);
        }
        String all = create + "," + statement("Allow", patch) + ",";
        assertRefused(() -> create(all + on("Deny", patch, apis + "a1/stages/test"), type, named));
        assertDoesNotThrow(() -> create(all + on("Deny", patch, apis + "a1/stages/prod"), type, named));
        assertDoesNotThrow(() -> create(create + "," + on("Allow", patch, apis + "a1/stages/test"), type, unnamed));
        assertRefused(() -> create(create + "," + on("Allow", patch, apis + "a2/stages/test"), type, unnamed));
    }

    /** A format is one value, whatever commas are in it. */
    @Test
    void theFormatOfTheLogsOfANewStageIsCheckedAsAWhole() {
        String type = "AWS::ApiGateway::Stage";
        String format = "$context.ip,$context.status";
        String policy = statement("Allow", "apigateway:POST") + """
                ,{"Effect":"Allow","Action":"apigateway:PATCH","Resource":"*",
                 "Condition":{"StringEquals":{"apigateway:Request/AccessLoggingFormat":"%s"}}}""";
        String stage = """
                {"RestApiId": "a1", "StageName": "test", "AccessLogSetting": {"Format": "%s"}}""".formatted(format);

        assertDoesNotThrow(() -> create(policy.formatted(format), type, stage));
        assertRefused(() -> create(policy.formatted("$context.status"), type, stage));
    }

    /** What opens a machine or a subnet has one request for it, which the right to change its tags does not give. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            Instance, SecurityGroupIds, ModifyInstanceAttribute, i-1, instance/i-1
            Instance, SecurityGroupIds, ModifyInstanceAttribute, i-1, security-group/sg-1
            Instance, SourceDestCheck, ModifyInstanceAttribute, i-1, instance/i-1
            Instance, UserData, ModifyInstanceAttribute, i-1, instance/i-1
            NetworkInterface, GroupSet, ModifyNetworkInterfaceAttribute, eni-1, network-interface/eni-1
            NetworkInterface, GroupSet, ModifyNetworkInterfaceAttribute, eni-1, security-group/sg-1
            NetworkInterface, SourceDestCheck, ModifyNetworkInterfaceAttribute, eni-1, network-interface/eni-1
            Subnet, MapPublicIpOnLaunch, ModifySubnetAttribute, subnet-1, subnet/subnet-1
            """)
    void aChangeThatOpensAnEc2ResourceNeedsTheActionOfItsAttribute(String type, String property, String action,
                                                                   String id, String resource) throws Exception {
        String arn = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":" + resource;
        JsonNode given = JacksonConfig.jsonMapper().readTree(
                "{\"SecurityGroupIds\": [\"sg-1\"], \"GroupSet\": [\"sg-1\"], \"SubnetId\": \"%s\"}".formatted(id));
        Function<String, Executable> run = statements -> () -> new CfnHandlerAccess(
                CfnResourceAccesses.enforcing(policy(statements))).requireGrants("AWS::EC2::" + type,
                Map.of(property, List.of(Grant.GIVE)), given, UnaryOperator.identity(), id, Map.of(),
                CfnUpdatedValues.NONE, REGION);

        AwsException refused = assertRefused(run.apply(statement("Allow", "ec2:CreateTags")));
        assertTrue(refused.getMessage().contains("ec2:" + action), refused.getMessage());
        assertDoesNotThrow(run.apply(statement("Allow", "ec2:" + action)));
        assertRefused(run.apply(statement("Allow", "*") + "," + on("Deny", "ec2:" + action, arn)));
    }

    /** CreateSubnet has no member for public addresses, so a subnet that gives them out takes a second request. */
    @Test
    void aSubnetGivesOutPublicAddressesOnlyByWhoMayModifyIt() {
        String create = statement("Allow", "ec2:CreateSubnet");
        String modify = statement("Allow", "ec2:ModifySubnetAttribute");
        String subnet = "{\"VpcId\": \"vpc-1\", \"MapPublicIpOnLaunch\": %s}";

        assertTrue(assertRefused(() -> create(create, "AWS::EC2::Subnet", subnet.formatted("true"))).getMessage()
                .contains("ec2:ModifySubnetAttribute"));
        assertRefused(() -> create(create, "AWS::EC2::Subnet", subnet.formatted("\"true\"")));
        assertDoesNotThrow(() -> create(create + "," + modify, "AWS::EC2::Subnet", subnet.formatted("true")));
        assertDoesNotThrow(() -> create(create, "AWS::EC2::Subnet", subnet.formatted("false")));
        assertRefused(() -> create(modify, "AWS::EC2::Subnet", subnet.formatted("true")));
        assertRefused(() -> create(statement("Allow", "*") + "," + on("Deny", "ec2:ModifySubnetAttribute",
                "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":subnet/*"), "AWS::EC2::Subnet",
                subnet.formatted("true")));

        String condition = """
                ,{"Effect":"%s","Action":"ec2:ModifySubnetAttribute","Resource":"*",
                 "Condition":{"Bool":{"ec2:Attribute/MapPublicIpOnLaunch":"true"}}}""";
        assertRefused(() -> create(statement("Allow", "*") + condition.formatted("Deny"), "AWS::EC2::Subnet",
                subnet.formatted("true")));
        assertDoesNotThrow(() -> create(create + condition.formatted("Allow"), "AWS::EC2::Subnet",
                subnet.formatted("true")));
    }

    /** CreateHostedZone takes the first VPC, and each other one a request of its own. */
    @Test
    void aZoneIsMadeWithItsFirstNetwork() {
        String only = """
                {"Effect":"Allow","Action":"route53:CreateHostedZone","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"route53:VPCs":"VPCId=vpc-1,VPCRegion=us-east-1"},
                              "Null":{"route53:VPCs":"false"}}}""";
        String zone = """
                {"Name": "example.com", "VPCs": [{"VPCId": "%s", "VPCRegion": "us-east-1"},
                 {"VPCId": "%s", "VPCRegion": "us-east-1"}]}""";
        assertDoesNotThrow(() -> create(only, "AWS::Route53::HostedZone", zone.formatted("vpc-1", "vpc-2")));
        assertRefused(() -> create(only, "AWS::Route53::HostedZone", zone.formatted("vpc-2", "vpc-1")));
    }

    /** A topic's handler subscribes one endpoint after another. */
    @Test
    void eachSubscriptionOfATopicIsARequestOfItsOwn() {
        String topic = """
                {"TopicName": "t", "Subscription": [{"Protocol": "email", "Endpoint": "a@example.com"},
                 {"Protocol": "%s", "Endpoint": "b@example.com"}]}""";
        String only = statement("Allow", "sns:CreateTopic") + """
                ,{"Effect":"Allow","Action":"sns:Subscribe","Resource":"*",
                 "Condition":{"StringEquals":{"sns:Protocol":"email"}}}""";
        assertDoesNotThrow(() -> create(only, "AWS::SNS::Topic", topic.formatted("email")));
        assertRefused(() -> create(only, "AWS::SNS::Topic", topic.formatted("email-json")));
        String deny = statement("Allow", "*") + """
                ,{"Effect":"Deny","Action":"sns:Subscribe","Resource":"*",
                 "Condition":{"StringEquals":{"sns:Protocol":"email-json"}}}""";
        assertDoesNotThrow(() -> create(deny, "AWS::SNS::Topic", topic.formatted("email")));
        assertRefused(() -> create(deny, "AWS::SNS::Topic", topic.formatted("email-json")));
    }

    /** An endpoint takes several lists, each of which names what the caller needs permission for. */
    /** Whoever may add a rule may not take another's away with it. */
    @Test
    void anEntryOfAListIsTakenAwayOnlyByWhoMayTakeOneAway() {
        String authorize = "ec2:AuthorizeSecurityGroupIngress";

        assertDoesNotThrow(() -> changeRules(authorize, Grant.GIVE));
        assertRefused(() -> changeRules(authorize, Grant.GIVE, Grant.DROP));
        assertRefused(() -> changeRules("ec2:RevokeSecurityGroupIngress", Grant.GIVE, Grant.DROP));
        assertDoesNotThrow(() -> changeRules("ec2:RevokeSecurityGroupIngress", Grant.DROP));
        assertDoesNotThrow(() -> changeRules("ec2:*", Grant.GIVE, Grant.DROP));
    }

    /** What joins a baseline to a patch group takes it from none, and the right to change the baseline does neither. */
    @Test
    void aPatchGroupIsJoinedAndLeftByRequestsOfTheirOwn() {
        BiFunction<String, Grant, Executable> change = (action, grant) -> () -> new CfnHandlerAccess(
                CfnResourceAccesses.enforcing(policy(statement("Allow", "ssm:" + action)))).requireGrants(
                "AWS::SSM::PatchBaseline", Map.of("PatchGroups", List.of(grant)), null, UnaryOperator.identity(),
                "pb-0123456789abcdef0", Map.of(), CfnUpdatedValues.NONE, REGION);

        assertDoesNotThrow(change.apply("RegisterPatchBaselineForPatchGroup", Grant.GIVE));
        assertRefused(change.apply("RegisterPatchBaselineForPatchGroup", Grant.DROP));
        assertDoesNotThrow(change.apply("DeregisterPatchBaselineForPatchGroup", Grant.DROP));
        assertRefused(change.apply("DeregisterPatchBaselineForPatchGroup", Grant.GIVE));
        assertRefused(change.apply("UpdatePatchBaseline", Grant.GIVE));
        assertRefused(change.apply("UpdatePatchBaseline", Grant.DROP));
    }

    private static void changeRules(String action, Grant... grants) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statement("Allow", action)))).requireGrants(
                "AWS::EC2::SecurityGroup", Map.of("SecurityGroupIngress", List.of(grants)), null,
                UnaryOperator.identity(), "sg-0123456789abcdef0", Map.of(), CfnUpdatedValues.NONE, REGION);
    }

    @Test
    void eachResourceOfEachListIsAskedFor() {
        String ec2 = "arn:aws:ec2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String endpoint = "{\"SubnetIds\": [\"subnet-1\", \"subnet-2\"], \"SecurityGroupIds\": [\"sg-1\", \"sg-2\"]}";
        String type = "AWS::EC2::VPCEndpoint";
        String create = statement("Allow", "ec2:CreateVpcEndpoint");

        assertDoesNotThrow(() -> create(create, type, endpoint));
        for (String denied : List.of("subnet/subnet-1", "subnet/subnet-2", "security-group/sg-1",
                "security-group/sg-2")) {
            assertTrue(assertRefused(() -> create(create + "," + on("Deny", "ec2:CreateVpcEndpoint", ec2 + denied),
                    type, endpoint)).getMessage().contains(denied), denied);
        }
    }

    @ParameterizedTest
    @CsvSource({"InternetGatewayId, ec2:AttachInternetGateway, ec2:AttachVpnGateway",
            "VpnGatewayId, ec2:AttachVpnGateway, ec2:AttachInternetGateway"})
    void aGatewayIsAttachedWithTheActionOfItsKind(String property, String needed, String other) {
        String gateway = "{\"VpcId\": \"vpc-1\", \"" + property + "\": \"gw-1\"}";

        assertDoesNotThrow(() -> create(statement("Allow", needed), "AWS::EC2::VPCGatewayAttachment", gateway));
        assertTrue(assertRefused(() -> create(statement("Allow", other), "AWS::EC2::VPCGatewayAttachment", gateway))
                .getMessage().contains(needed));
    }

    @Test
    void aPolicyOfSeveralTopicsIsAskedForOnEach() {
        String topic = "arn:aws:sns:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":";
        String type = "AWS::SNS::TopicPolicy";
        String topics = "{\"Topics\": [\"" + topic + "one\", \"" + topic + "two\"]}";
        String one = on("Allow", "sns:SetTopicAttributes", topic + "one");

        assertTrue(assertRefused(() -> create(one, type, topics)).getMessage().contains(topic + "two"));
        assertDoesNotThrow(() -> create(one + "," + on("Allow", "sns:SetTopicAttributes", topic + "two"), type,
                topics));
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(one)));
        assertEquals(Optional.empty(), access.refusal(type, Work.DELETE, "stack-policy", Map.of(), REGION));
    }

    /** CreateBucket needs s3:PutBucketAcl for any canned ACL but the private one. */
    @Test
    void aBucketIsMadePrivateWithTheActionThatMakesItAlone() {
        String bucket = "AWS::S3::Bucket";
        String create = statement("Allow", "s3:CreateBucket");

        assertDoesNotThrow(() -> create(create, bucket, "{\"AccessControl\": \"Private\"}"));
        assertRefused(() -> create(create, bucket, "{\"AccessControl\": \"PublicRead\"}"));
        assertDoesNotThrow(() -> create(create + "," + statement("Allow", "s3:PutBucketAcl"), bucket,
                "{\"AccessControl\": \"PublicRead\"}"));
    }

    /** S3 needs a create to name the Region of its endpoint, and one in us-east-1 to name none. */
    @Test
    void aBucketIsMadeOnlyInTheRegionItsCreatorMayMakeOneIn() {
        String allow = """
                {"Effect":"Allow","Action":"s3:CreateBucket","Resource":"*",
                 "Condition":{"StringLike":{"s3:LocationConstraint":"sa-east-1"}}}""";
        String deny = statement("Allow", "s3:*") + """
                ,{"Effect":"Deny","Action":"s3:CreateBucket","Resource":"*",
                 "Condition":{"StringNotLike":{"s3:LocationConstraint":"sa-east-1"}}}""";
        String ofUsEast1 = statement("Allow", "s3:*") + """
                ,{"Effect":"Deny","Action":"s3:CreateBucket","Resource":"*",
                 "Condition":{"Null":{"s3:LocationConstraint":"false"}}}""";
        for (String policy : List.of(allow, deny)) {
            assertDoesNotThrow(() -> createBucket(policy, "sa-east-1"));
            assertRefused(() -> createBucket(policy, "eu-west-1"));
            assertRefused(() -> createBucket(policy, REGION));
        }
        assertDoesNotThrow(() -> createBucket(ofUsEast1, REGION));
        assertRefused(() -> createBucket(ofUsEast1, "eu-west-1"));
    }

    private static void createBucket(String statements, String region) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireCreate("AWS::S3::Bucket",
                JacksonConfig.jsonMapper().readTree("{\"BucketName\": \"b\"}"), UnaryOperator.identity(), null, region);
    }

    /** A cluster's policy is its namespace's, whose ID nobody knows before the cluster is there. */
    @Test
    void aPolicyKeptOnAnotherResourceThanTheOneMadeIsAskedForOnAny() {
        String namespaces = "arn:aws:redshift:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":namespace:*";
        String create = statement("Allow", "redshift:CreateCluster");
        String cluster = "{\"ClusterIdentifier\": \"one\", \"NamespaceResourcePolicy\": {}}";

        assertRefused(() -> create(create, "AWS::Redshift::Cluster", cluster));
        assertDoesNotThrow(() -> create(create + "," + on("Allow", "redshift:PutResourcePolicy", namespaces),
                "AWS::Redshift::Cluster", cluster));
    }

    @Test
    void givingATagAndTakingOneAwayNeedAnActionEach() {
        assertDoesNotThrow(() -> change(statement("Allow", "s3tables:UntagResource"), Work.UNTAG));
        assertRefused(() -> change(statement("Allow", "s3tables:UntagResource"), Work.TAG));
        assertRefused(() -> change(statement("Allow", "s3tables:TagResource"), Work.UNTAG));
        assertRefused(() -> change(statement("Allow", "s3tables:PutTableBucketEncryption"), Work.UNTAG));
    }

    /**
     * The tags an update gives are in the request whatever names the resource there, as its ARN made of the name. A
     * service's own key for the tags of a request has them too, and one that AWS says an action does not take, or of
     * which it says nothing, decides nothing.
     */
    @ParameterizedTest
    @CsvSource({"AWS::SQS::Queue, sqs:TagQueue, aws:RequestTag/team, true",
            "AWS::Glue::Job, glue:TagResource, aws:RequestTag/team, true",
            "AWS::Kinesis::StreamConsumer, kinesis:TagResource, aws:RequestTag/team, true",
            "AWS::EC2::VPC, ec2:CreateTags, aws:RequestTag/team, true",
            "AWS::ApiGateway::RestApi, apigateway:PUT, aws:RequestTag/team, true",
            "AWS::RDS::DBParameterGroup, rds:AddTagsToResource, aws:RequestTag/team, true",
            "AWS::RDS::DBParameterGroup, rds:AddTagsToResource, rds:req-tag/team, true",
            "AWS::S3::Bucket, s3:*, aws:RequestTag/team, false",
            "AWS::Route53::HostedZone, route53:ChangeTagsForResource, aws:RequestTag/team, false",
            "AWS::CloudFormation::StackSet, cloudformation:TagResource, aws:RequestTag/team, false"})
    void theTagsAnUpdateGivesAreTheConditionKeysOfTheRequestThatGivesThem(String type, String action, String key,
                                                                          boolean known) {
        String deny = """
                {"Effect": "Deny", "Action": "%s", "Resource": "*", "Condition": {"StringEquals": {"%s": "red"}}}"""
                .formatted(action, key);

        assertDoesNotThrow(() -> tag(deny, type, Map.of("team", "blue"), Set.of()));
        if (known) {
            assertRefused(() -> tag(deny, type, Map.of("team", "red"), Set.of()));
        } else {
            assertDoesNotThrow(() -> tag(deny, type, Map.of("team", "red"), Set.of()));
        }
    }

    /** A tag of the stack may be in the request, though the template gives another, and one that neither has is not. */
    @Test
    void aTagThatNeitherTheTemplateNorTheStackHasIsNotInTheRequestOfAnUpdate() {
        String deny = """
                {"Effect": "Deny", "Action": "sqs:TagQueue", "Resource": "*",
                 "Condition": {"Null": {"aws:RequestTag/cost": "true"}}}""";

        assertRefused(() -> tag(deny, "AWS::SQS::Queue", Map.of("team", "red"), Set.of("zone")));
        assertDoesNotThrow(() -> tag(deny, "AWS::SQS::Queue", Map.of("team", "red"), Set.of("cost")));
        assertDoesNotThrow(() -> tag(deny, "AWS::SQS::Queue", Map.of("team", "red"), null));
        assertDoesNotThrow(() -> tag(deny.replace("cost", "aws:cloudformation:stack-name"), "AWS::SQS::Queue",
                Map.of("team", "red"), Set.of()));
    }

    /** An update may leave a tag as it is whose former value is not known, so that decides nothing. */
    @Test
    void aTagWhoseFormerValueIsNotKnownIsNotTakenForOneThatIsGiven() {
        String deny = """
                {"Effect": "Deny", "Action": "sqs:TagQueue", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""";
        Map<String, String> red = Map.of("team", "red");

        assertDoesNotThrow(() -> tag(deny, "AWS::SQS::Queue", Collections.singletonMap("team", null), red, Set.of()));
        assertRefused(() -> tag(deny, "AWS::SQS::Queue", Map.of("team", "blue"), red, Set.of()));
    }

    /** A request that takes tags away has values of tags only where the action takes them, as EC2's does. */
    @ParameterizedTest
    @CsvSource({"AWS::SQS::Queue, sqs:UntagQueue, false", "AWS::EC2::VPC, ec2:DeleteTags, true",
            "AWS::Route53::HostedZone, route53:ChangeTagsForResource, true"})
    void aRequestThatTakesTagsAwayHasTheirValuesOnlyWhereItsActionTakesThem(String type, String action, boolean may) {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy("""
                {"Effect": "Allow", "Action": "%s", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""".formatted(action))));
        Executable untag = () -> access.requireChange(type, List.of(Work.UNTAG),
                CfnRequestTags.between(Map.of("team", "red"), Map.of(), Set.of()), null, UnaryOperator.identity(),
                "one", Map.of(), REGION);

        if (may) {
            assertDoesNotThrow(untag);
        } else {
            assertRefused(untag);
        }
    }

    /** Gives the tags {@code after} to a resource that has none, by a caller with every right but what is denied. */
    private static void tag(String deny, String type, Map<String, String> after, Set<String> stackTagKeys) {
        tag(deny, type, Map.of(), after, stackTagKeys);
    }

    private static void tag(String deny, String type, Map<String, String> before, Map<String, String> after,
                            Set<String> stackTagKeys) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statement("Allow", "*") + "," + deny)))
                .requireChange(type, List.of(Work.TAG), CfnRequestTags.between(before, after, stackTagKeys), null,
                        UnaryOperator.identity(), "one", Map.of(), REGION);
    }

    /** Route 53 has one action for both, and S3 one that deletes the tags of a bucket beside the one that puts them. */
    @ParameterizedTest
    @CsvSource({"AWS::Route53::HostedZone, Z1, route53:ChangeTagsForResource, true",
            "AWS::Route53::HostedZone, Z1, route53:UpdateHostedZoneComment, false",
            "AWS::S3::Bucket, one, s3:PutBucketTagging, true", "AWS::S3::Bucket, one, s3:UntagResource, true",
            "AWS::S3::Bucket, one, s3:TagResource, false"})
    void whatTakesATagAwayIsWhatAwsSaysDoes(String type, String id, String action, boolean allowed) {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                statement("Allow", action))));

        assertEquals(allowed, access.refusal(type, Work.UNTAG, id, Map.of(), REGION).isEmpty());
    }

    @Test
    void theAccountOfWhatIsMadeIsKnownBeforeItsArnIs() {
        String allow = """
                {"Effect": "Allow", "Action": "wafv2:CreateIPSet", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceAccount": "%s"}}}""";

        assertDoesNotThrow(() -> create(allow.formatted(CfnResourceAccesses.ACCOUNT), IP_SET, UNTAGGED));
        assertRefused(() -> create(allow.formatted("999999999999"), IP_SET, UNTAGGED));
    }

    /** Nothing here reads a stored resource's tags, so a condition on one decides nothing. */
    @Test
    void aTagOfAResourceNothingHoldsIsOpen() {
        assertDoesNotThrow(() -> change("""
                {"Effect": "Allow", "Action": "s3tables:*", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}""", Work.UPDATE));
    }

    @Test
    void aTypeWithNoTableNeedsNothing() {
        assertDoesNotThrow(() -> create(statement("Deny", "*"), "Custom::Thing", "{}"));
    }

    /** No row of the table asks for something a full policy does not give, or for nothing an empty one would. */
    @Test
    void everyNeedIsAllowedByAFullPolicyAndRefusedByAnEmptyOne() throws Exception {
        CfnHandlerAccess full = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statement("Allow", "*"))));
        CfnHandlerAccess none = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                statement("Allow", "sts:GetCallerIdentity"))));
        JsonNode types = JacksonConfig.jsonMapper().readTree(
                CfnHandlerAccessTest.class.getResourceAsStream("/aws/cfn-handler-requests.json")).path("types");
        List<String> wrong = new ArrayList<>();
        int asked = 0;
        for (String type : new TreeSet<>(types.propertyNames())) {
            for (Work work : Work.values()) {
                List<Need> needs = CfnHandlerRequests.needs(type, work);
                if (needs.isEmpty()) {
                    continue;
                }
                asked++;
                full.refusal(type, work, "a|b|c", Map.of(), REGION)
                        .ifPresent(reason -> wrong.add(type + " " + work + ": " + reason));
                Optional<String> refusal = none.refusal(type, work, "a|b|c", Map.of(), REGION);
                if (needs.stream().noneMatch(need -> refusal.orElse("").contains(need.action()))) {
                    wrong.add(type + " " + work + " is not refused for its action: " + refusal);
                }
            }
        }

        assertEquals(List.of(), wrong);
        assertTrue(asked > 0);
    }

    private static void create(String statements, String type, String properties) {
        create(statements, type, properties, null);
    }

    private static void create(String statements, String type, String properties, Set<String> stackTagKeys) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireCreate(type,
                JacksonConfig.jsonMapper().readTree(properties), UnaryOperator.identity(), stackTagKeys, REGION);
    }

    private static void createNamed(String statements, String type, String properties, String name) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireCreate(type,
                JacksonConfig.jsonMapper().readTree(properties), UnaryOperator.identity(), null, REGION, name);
    }

    private static void change(String statements, Work work) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireChange(TABLE_BUCKET,
                List.of(work), null, UnaryOperator.identity(), BUCKET + "sales", Map.of("TableBucketARN",
                        BUCKET + "sales"), REGION);
    }

    private static AwsException assertRefused(Executable request) {
        return assertThrows(AwsException.class, request);
    }

    private static String ipSet(String team) {
        return "{\"Name\": \"blocked\", \"Scope\": \"REGIONAL\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"" + team
                + "\"}]}";
    }

    private static String statement(String effect, String action) {
        return on(effect, action, "*");
    }

    private static String on(String effect, String action, String resource) {
        return "{\"Effect\": \"" + effect + "\", \"Action\": \"" + action + "\", \"Resource\": \"" + resource + "\"}";
    }

    private static String policy(String statements) {
        return "{\"Version\": \"2012-10-17\", \"Statement\": [" + statements + "]}";
    }
}
