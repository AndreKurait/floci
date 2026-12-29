package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.accessanalyzer.AccessAnalyzerService;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationService;
import io.floci.aws.services.amazonmq.AmazonMqService;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.Gen3Domains;
import io.floci.aws.services.amplifygen3.Gen3Integrations;
import io.floci.aws.services.amplifygen3.Gen3NetworkConnectors;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService;
import io.floci.aws.services.apigateway.ApiGatewayClientCertificateService;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.appconfig.AppConfigService;
import io.floci.aws.services.appintegrations.AppIntegrationsService;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.aps.ApsAnomalyDetectorService;
import io.floci.aws.services.aps.ApsScraperService;
import io.floci.aws.services.aps.ApsService;
import io.floci.aws.services.aps.ApsWorkspaceKeys;
import io.floci.aws.services.athena.AthenaJsonHandler;
import io.floci.aws.services.athena.AthenaPreparedStatementService;
import io.floci.aws.services.athena.AthenaService;
import io.floci.aws.services.autoscaling.AutoScalingNotifications;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.backup.BackupAuditService;
import io.floci.aws.services.backup.BackupRestoreTestingService;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.bcmdataexports.BcmDataExportsJsonHandler;
import io.floci.aws.services.bcmdataexports.BcmDataExportsService;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.GuardrailKeyAccess;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreControlService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreCredentialProviderService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayRuleService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreHarnessRegistry;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreMemoryService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreResourcePolicyService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreToolsService;
import io.floci.aws.services.budgets.BudgetsJsonHandler;
import io.floci.aws.services.budgets.BudgetsService;
import io.floci.aws.services.ce.CostAnomalyService;
import io.floci.aws.services.ce.CostCategoryService;
import io.floci.aws.services.cloudformation.provisioners.AccessAnalyzerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AcmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AcmPcaCertificateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AcmPcaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AcmPcaPermissionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmazonMqCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3ConnectCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3DomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyUiBuilderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayAccountCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayApiKeyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayClientCertificateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayDocumentationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayDomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayGatewayResponseCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayUsagePlanCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2DomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2ResponseCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayVpcLinkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppConfigDeploymentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppConfigHostedVersionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppIntegrationsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppSyncCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppSyncDomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApplicationAutoScalingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AthenaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingLifecycleHookCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingScalingPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingScheduledActionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingWarmPoolCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BackupAirGappedVaultCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BackupPlanCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BackupRestoreTestingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BackupVaultCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BatchCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BatchConsumableResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BatchSchedulingPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreCredentialProviderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreGatewayCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreHarnessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreToolCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockGuardrailCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BudgetsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CdkMetadataCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnEksAccessEntries;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourcePolicies;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontConfigurationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontKeyValueStoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontMonitoringCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontVpcOriginCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudMapCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudMapInstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudTrailCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchAnomalyDetectorCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchCompositeAlarmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchDashboardCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchInsightRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchMetricStreamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchOTelEnrichmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchResourceMetricsConfigurationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeArtifactCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeBuildReportGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeBuildSourceCredentialCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeDeployCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeDeployDeploymentGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeGuruReviewerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoIdentityPoolCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoIdentityPoolPrincipalTagCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoIdentityPoolRolesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoIdentityProviderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoLogDeliveryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoManagedLoginBrandingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoPoolAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoResourceServerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolUserToGroupAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ConfigServiceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CostAnomalyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CostCategoryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CostReportCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CustomResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DataSyncCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DataSyncLocationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DlmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DmsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DnsFirewallCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DocDbCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DsqlCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DynamoDbCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2CapacityReservationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2ClientVpnCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2DhcpCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2EipAssociationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2FleetCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2FlowLogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2GatewayRouteTableCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2HostCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2InstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2IpamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2KeyPairCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2LaunchTemplateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkAclCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkInterfaceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2PlacementGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupVpcAssociationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SnapshotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SubnetCidrBlockCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2TaggedResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2TransitGatewayCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2TransitGatewayRouteCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VolumeCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcCidrBlockCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcEncryptionControlCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcEndpointCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcEndpointServiceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcGatewayAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcPeeringConnectionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpnConnectionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpnRoutingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcrCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcrRegistryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcsCapacityCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcsTaskSetCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EfsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksAccessEntryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksAddonCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksFargateProfileCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksIdentityProviderConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksPodIdentityAssociationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheParameterGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheSnapshotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElasticBeanstalkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElasticBeanstalkVersionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElbClassicCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElbV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElbV2TrustStoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrContainersCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrContainersJobTemplateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrStudioCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsArchiveCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsV2ResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.FirehoseCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.FisCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlobalAcceleratorCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlueCatalogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlueDefinitionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlueSchemaRegistryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlueTableCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GlueTableOptimizerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GuardDutyDetectorCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GuardDutyListCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GuardDutyMalwareProtectionPlanCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamAccessKeyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamInlinePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamInstanceProfileCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamManagedPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamOidcProviderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamSamlProviderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamServerCertificateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamServiceLinkedRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserToGroupAdditionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IdentityStoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotAuthorizerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotDomainConfigurationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotJobCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotPackageCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotRegistryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KinesisCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KinesisStreamConsumerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KinesisVideoCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KmsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KmsReplicaKeyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LakeFormationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LakeFormationPermissionsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaAddressingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaAliasDeployment;
import io.floci.aws.services.cloudformation.provisioners.LambdaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaCodeSigningConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaEventInvokeConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaEventSourceMappingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaLayerVersionPermissionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaMicrovmsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaVersionAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaWebCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LightsailCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsAccountPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsAnomalyDetectorCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsDeliveryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsDestinationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsLogStreamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsMetricFilterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsQueryDefinitionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsSubscriptionFilterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsTransformerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.MemoryDbCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.MskCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.MwaaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.NeptuneCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.NetworkFirewallCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.OamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ObservabilityAdminTelemetryEnrichmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.OpenSearchCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.OrganizationsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PaymentCryptographyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PipesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PrometheusCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PrometheusScraperCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsDbClusterEndpointCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsDbProxyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsDbProxyEndpointCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsDbProxyTargetGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsEventSubscriptionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsFamilyGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsGlobalClusterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsIntegrationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsOptionGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsSnapshotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftClusterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftEventSubscriptionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftIntegrationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftScheduledActionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftServerlessSnapshotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftSnapshotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RekognitionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ResolverQueryLogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ResourceExplorer2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ResourceGroupsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RolesAnywhereCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53CidrCollectionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53DelegationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53DnssecCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53ResolverCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RumCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3TablesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3TablesPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3TablesTableCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3VectorsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SageMakerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SageMakerDomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SageMakerNamedResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SchedulerScheduleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SchedulerScheduleGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecretRotationScheduleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecretTargetAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecretsManagerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecurityHubCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecurityHubResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ServiceCatalogAssociationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ServiceCatalogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ServiceCatalogConstraintCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesContactListCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesEventDestinationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesReceiptRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesReceiptRuleSetCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesSettingsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesTemplateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesTenantCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SignerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SignerProfilePermissionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SnsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SqsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmAssociationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmDocumentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmPatchBaselineCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmResourceDataSyncCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmServiceSettingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsoApplicationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsoAssignmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsoInstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsoPermissionSetCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsActivityCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsVersionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.TransferCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.VerifiedPermissionsAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.VerifiedPermissionsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.VerifiedPermissionsIdentitySourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WafV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WafV2RuleGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionHandleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.XrayCfnProvisioner;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.CloudFrontVpcOriginService;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.insights.CloudWatchInsightRulesService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsAnomalyDetectorService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsDeliveryService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsMetricFilterService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsQueryDefinitionService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsSubscriptionAdmissionService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsSubscriptionFilterService;
import io.floci.aws.services.cloudwatch.logs.LogGroupKeyAuthorizer;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchDetectorsAndRulesHandler;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.OTelEnrichmentService;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.codeartifact.CodeArtifactService;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codegurureviewer.CodeGuruReviewerService;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.ConfigServiceJsonHandler;
import io.floci.aws.services.cur.CurJsonHandler;
import io.floci.aws.services.cur.CurService;
import io.floci.aws.services.datasync.DataSyncService;
import io.floci.aws.services.dlm.DlmService;
import io.floci.aws.services.dms.DmsKeyAccess;
import io.floci.aws.services.dms.DmsService;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.ec2.Ec2AddressTransferService;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService;
import io.floci.aws.services.ec2.Ec2ClientVpnService;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService;
import io.floci.aws.services.ec2.Ec2FleetService;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2PlacementGroupService;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpcEncryptionControlService;
import io.floci.aws.services.ec2.Ec2VpnConnectionService;
import io.floci.aws.services.ec2.Ec2VpnGatewayService;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.efs.EfsFileSystemPolicies;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.eks.EksAddonInstaller;
import io.floci.aws.services.eks.EksAddonService;
import io.floci.aws.services.eks.EksPodIdentityAssociationService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheServerlessService;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticbeanstalk.ElasticBeanstalkService;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2TrustStores;
import io.floci.aws.services.emr.EmrHandler;
import io.floci.aws.services.emr.EmrService;
import io.floci.aws.services.emr.EmrStudioService;
import io.floci.aws.services.emrcontainers.EmrContainersService;
import io.floci.aws.services.emrserverless.EmrServerlessJobRunService;
import io.floci.aws.services.emrserverless.EmrServerlessService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBusV2KeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.fis.FisService;
import io.floci.aws.services.globalaccelerator.GlobalAcceleratorService;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.guardduty.GuardDutyListService;
import io.floci.aws.services.guardduty.GuardDutyService;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.SAMLProviderService;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.iot.IotAuthorizerService;
import io.floci.aws.services.iot.IotCommandService;
import io.floci.aws.services.iot.IotDomainConfigurationService;
import io.floci.aws.services.iot.IotJobTemplateService;
import io.floci.aws.services.iot.IotLoggingService;
import io.floci.aws.services.iot.IotPackageService;
import io.floci.aws.services.iot.IotService;
import io.floci.aws.services.iot.IotTagHandler;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesisvideo.KinesisVideoService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lakeformation.LakeFormationService;
import io.floci.aws.services.lambda.LambdaCodeSigningConfigService;
import io.floci.aws.services.lambda.LambdaLayerPolicyService;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.lightsail.LightsailService;
import io.floci.aws.services.memorydb.MemoryDbGroupService;
import io.floci.aws.services.memorydb.MemoryDbService;
import io.floci.aws.services.msk.MskScramSecretsService;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.mwaa.MwaaKmsKey;
import io.floci.aws.services.mwaa.MwaaService;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.networkfirewall.NetworkFirewallService;
import io.floci.aws.services.oam.OamService;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyJsonHandler;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyService;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.services.rds.RdsExpressClusters;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourcePolicies;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSharedSnapshots;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSnapshotCopyService;
import io.floci.aws.services.rekognition.RekognitionCollectionService;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Service;
import io.floci.aws.services.resourcegroups.ResourceGroupsService;
import io.floci.aws.services.rolesanywhere.RolesAnywhereService;
import io.floci.aws.services.route53.Route53DnssecService;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53resolver.DnsFirewallService;
import io.floci.aws.services.route53resolver.ResolverConfigService;
import io.floci.aws.services.route53resolver.ResolverQueryLogService;
import io.floci.aws.services.route53resolver.Route53ResolverService;
import io.floci.aws.services.rum.RumDataService;
import io.floci.aws.services.rum.RumService;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3vectors.S3VectorsAccessLogs;
import io.floci.aws.services.s3vectors.S3VectorsLogging;
import io.floci.aws.services.s3vectors.S3VectorsService;
import io.floci.aws.services.sagemaker.SageMakerDomainService;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess;
import io.floci.aws.services.sagemaker.SageMakerModelPackageGroupService;
import io.floci.aws.services.sagemaker.SageMakerNotebookService;
import io.floci.aws.services.sagemaker.SageMakerService;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.secretsmanager.ResourcePolicyValidator;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.securityhub.SecurityHubAutomationRulesService;
import io.floci.aws.services.securityhub.SecurityHubCustomActionsService;
import io.floci.aws.services.securityhub.SecurityHubInsightsService;
import io.floci.aws.services.securityhub.SecurityHubService;
import io.floci.aws.services.servicecatalog.ServiceCatalogService;
import io.floci.aws.services.ses.SesAccountService;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesContactService;
import io.floci.aws.services.ses.SesCvetService;
import io.floci.aws.services.ses.SesDedicatedIpService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesReputationEntityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesTemplateService;
import io.floci.aws.services.ses.SesTenantService;
import io.floci.aws.services.signer.SignerService;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.ssm.SsmPatchBaselineService;
import io.floci.aws.services.ssm.SsmResourceDataSyncService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.SsmStateManagerService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.transfer.TransferService;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.services.xray.XrayService;
import io.floci.aws.testing.AllowingAuthorizers;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Builds {@link CfnResourceDispatcher} for tests without a wall of positional nulls.
 *
 * <p>The provisioner takes one constructor argument per service it still provisions, so every test
 * that built it directly had to pass 30-plus {@code null}s in the right order, and every argument
 * added or removed edited all of them. Naming only what a test actually uses keeps the intent
 * visible and, more importantly, makes the arity a one-file change: as types migrate to per-service
 * provisioners their arguments fall away, and only this class needs updating.
 *
 * <p>Tests exercising a type that has already migrated must register its provisioner with
 * {@link Builder#provisioners} rather than leaving the registry empty. With an empty registry a
 * migrated type reaches the provisioner's default arm and is stubbed with a fake ARN and
 * CREATE_COMPLETE, so the test passes while provisioning nothing.
 */
final class CfnProvisionerFixture {

    private CfnProvisionerFixture() {
    }

    /** The template engine a provisioner test hands to {@code provision}: fixed account and stack, no outputs. */
    static CloudFormationTemplateEngine engine(ObjectMapper mapper, String region, Map<String, Boolean> conditions) {
        return new CloudFormationTemplateEngine("000000000000", region, "test-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), conditions, Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    static Builder builder() {
        return new Builder();
    }

    static final class Builder {

        private SignerService signerService;
        private S3Service s3Service;
        private PreSignedUrlGenerator presigner;
        private S3VectorsService s3VectorsService;
        private S3TablesService s3TablesService;
        private SnsService snsService;
        private SesService sesService;
        private SesConfigurationSetService sesConfigurationSetService;
        private SesReceiptRuleService sesReceiptRuleService;
        private SesIdentityService sesIdentityService;
        private DynamoDbService dynamoDbService;
        private LambdaService lambdaService;
        private LambdaCodeSigningConfigService lambdaCodeSigningConfigService;
        private AppSyncService appSyncService;
        private AppConfigService appConfigService;

        private IamService iamService;
        private SsmService ssmService;
        private SsmPatchBaselineService ssmPatchBaselines;
        private SsmResourceDataSyncService ssmResourceDataSyncs;
        private KmsService kmsService;
        private VerifiedPermissionsService verifiedPermissionsService;
        private SecretsManagerService secretsManagerService;
        private EventBridgeService eventBridgeService;
        private ApiGatewayService apiGatewayService;
        private ApiGatewayV2Service apiGatewayV2Service;
        private ApplicationAutoScalingService applicationAutoScalingService;
        private EcrService ecrService;
        private PipesService pipesService;
        private CognitoService cognitoService;
        private LambdaLayerService lambdaLayerService;
        private ObjectMapper objectMapper;
        private CustomResourceResponseStore customResourceResponseStore;
        private ContainerReachableEndpoint reachableEndpoint;
        private WaitConditionSignals waitConditionSignals;
        private EcsService ecsService;
        private EfsService efsService;
        private ElbClassicService elbClassicService;
        private ElbV2Service elbV2Service;
        private StepFunctionsService stepFunctionsService;
        private BatchService batchService;
        private Ec2Service ec2Service;
        private RdsService rdsService;
        private RdsIntegrationService rdsIntegrationService;
        private CfnOperationCaller rdsOperationCaller;
        private EksService eksService;
        private CfnOperationCaller eksOperationCaller;
        private CloudWatchLogsService logsService;
        private KinesisService kinesisService;
        private CloudWatchMetricsService cloudWatchMetricsService;
        private AutoScalingService autoScalingService;
        private AcmService acmService;
        private AcmPcaService acmPcaService;
        private FirehoseService firehoseService;
        private DocDbService docDbService;
        private CloudFrontService cloudFrontService;
        private Route53Service route53Service;
        private CloudTrailService cloudTrailService;
        private SchedulerService schedulerService;
        private SsoAdminService ssoAdminService;
        private CodeDeployService codeDeployService;
        private EmrService emrService;
        private EmrHandler emrHandler;
        private EmrStudioService emrStudioService;
        private EmrContainersService emrContainersService;
        private EmrServerlessService emrServerlessService;
        private EmrServerlessJobRunService emrServerlessJobRunService;
        private TransferService transferService;
        // Services that back a provisioner without being a constructor argument of the
        // dispatcher. They exist only so inferredProvisioners() can wire their provisioner.
        private FlowLogService flowLogService;
        private Ec2PrivateLinkService privateLinkService;
        private CloudWatchDashboardsService cloudWatchDashboardsService;
        private CloudWatchInsightRulesService cloudWatchInsightRulesService;
        private OTelEnrichmentService otelEnrichmentService;
        private ResourceMetricsConfigurationService resourceMetricsConfigurationService;
        private ObservabilityAdminService observabilityAdminService;
        private CloudWatchLogsMetricFilterService logsMetricFilterService;
        private IotAuthorizerService iotAuthorizerService;
        private IotDomainConfigurationService iotDomainConfigurationService;
        private IotService iotService;
        private LambdaMicrovmsService lambdaMicrovmsService;
        private LambdaWebService lambdaWebService;
        private AwsConfigService awsConfigService;
        private OrganizationsService organizationsService;
        private SqsService sqsService;
        private DsqlService dsqlService;
        private WafV2Service wafV2Service;
        private BackupService backupService;
        private ElastiCacheService elastiCacheService;
        private ElastiCacheMemcachedService elastiCacheMemcachedService;
        private ElastiCacheServerlessService elastiCacheServerlessService;
        private AmplifyGen3Service amplifyGen3Service;
        private Gen3Domains gen3Domains;
        private Gen3NetworkConnectors gen3NetworkConnectors;
        private Gen3Integrations gen3Integrations;
        private AmplifyUiBuilderService amplifyUiBuilderService;
        private MwaaService mwaaService;
        private OpenSearchService openSearchService;
        private RedshiftService redshiftService;
        private RedshiftServerlessService redshiftServerlessService;
        private RedshiftScheduledActionService redshiftScheduledActionService;
        private CloudMapService cloudMapService;
        private CodeBuildService codeBuildService;
        private EventBridgeV2Service eventBridgeV2Service;
        private GuardDutyService guardDutyService;
        private BedrockService bedrockService;
        private BedrockAgentCoreControlService bedrockAgentCoreControlService;
        private BedrockAgentCoreMemoryService bedrockAgentCoreMemoryService;
        private CloudFormationResourceRegistry resourceRegistry;
        private boolean registryChosenByTest;
        private CfnDynamicReferences dynamicReferences;
        private EmulatorConfig config;
        private CfnResourceAccess access = CfnResourceAccesses.unchecked();

        private Builder() {
            this.objectMapper = JacksonConfig.jsonMapper();
        }

        /**
         * Registers an explicit provisioner set, replacing the ones inferred from the named
         * services. Needed only for a provisioner this fixture cannot build itself, such as one
         * taking collaborators beyond a single service.
         */
        public Builder provisioners(CfnResourceProvisioner... provisioners) {
            this.resourceRegistry = new CloudFormationResourceRegistry(Arrays.asList(provisioners));
            this.registryChosenByTest = true;
            return this;
        }

        /**
         * The provisioners inferred from the services this test named, not everything CDI would
         * discover: a service the test did not name contributes nothing here.
         *
         * <p>Inferring these is what keeps a test honest across a migration. A test that names a
         * service and provisions one of its types used to keep passing when that type moved to a
         * provisioner: the empty registry sent it to the dispatcher's stub arm, which reports
         * CREATE_COMPLETE with a synthetic id, so the assertions ran against nothing. Wiring the
         * provisioner from the service means the test follows the type instead.
         *
         * <p>Covers every provisioner that takes a single service. The two that take more
         * ({@code CodeBuildCfnProvisioner}, {@code CodePipelineCfnProvisioner}) must be passed to
         * {@link Builder#provisioners} explicitly. {@code CfnProvisionerFixtureTest} fails if a new
         * provisioner is neither wired here nor listed as an exemption there, so this cannot fall
         * behind silently.
         */
        private List<CfnResourceProvisioner> inferredProvisioners() {
            ensureDynamicReferences();
            List<CfnResourceProvisioner> discovered = new ArrayList<>();
            discovered.add(new CdkMetadataCfnProvisioner());
            if (appConfigService != null) {
                discovered.add(new AppConfigCfnProvisioner(appConfigService));
                ServiceConfigAccess serviceConfig = mock(ServiceConfigAccess.class);
                when(serviceConfig.isEnabled("appconfig")).thenReturn(true);
                discovered.add(new AppConfigDeploymentCfnProvisioner(appConfigService, serviceConfig,
                        mock(CfnOperationCaller.class)));
                discovered.add(new AppConfigHostedVersionCfnProvisioner(appConfigService, serviceConfig,
                        mock(CfnOperationCaller.class)));
            }
            if (signerService != null) {
                discovered.add(new SignerCfnProvisioner(signerService));
                discovered.add(new SignerProfilePermissionCfnProvisioner(signerService,
                        CfnResourceAccesses.unchecked()));
            }
            if (stepFunctionsService != null) {
                discovered.add(new StepFunctionsActivityCfnProvisioner(stepFunctionsService));
                discovered.add(new StepFunctionsCfnProvisioner(stepFunctionsService,
                        CfnResourceAccesses.uncheckedDocuments(s3Service), objectMapper));
                discovered.add(new StepFunctionsAliasCfnProvisioner(stepFunctionsService));
                discovered.add(new StepFunctionsVersionCfnProvisioner(stepFunctionsService));
            }
            if (lambdaService != null) {
                discovered.add(new LambdaCfnProvisioner(lambdaService, lambdaLayerService, s3Service, config,
                        mock(CfnOperationCaller.class), mock(CfnResourceAccess.class)));
            }
            if (customResourceResponseStore != null) {
                discovered.add(new CustomResourceCfnProvisioner(lambdaService, objectMapper,
                        customResourceResponseStore, reachableEndpoint, snsService, mock(SnsKeyAuthorizer.class),
                        CfnResourceAccesses.unchecked()));
            }
            if (waitConditionSignals != null) {
                WaitConditionCfnProvisioner wait = s3Service == null
                        ? new WaitConditionCfnProvisioner(waitConditionSignals, reachableEndpoint, objectMapper)
                        : new WaitConditionCfnProvisioner(s3Service, objectMapper, reachableEndpoint, waitConditionSignals);
                discovered.add(wait);
                discovered.add(new WaitConditionHandleCfnProvisioner(wait));
            }
            if (s3VectorsService != null) {
                discovered.add(new S3VectorsCfnProvisioner(s3VectorsService, mock(S3VectorsAccessLogs.class),
                        mock(S3VectorsLogging.class), mock(CfnOperationCaller.class)));
            }
            if (s3TablesService != null) {
                discovered.add(new S3TablesCfnProvisioner(s3TablesService, mock(CfnOperationCaller.class)));
            }
            if (s3Service != null) {
                discovered.add(new S3CfnProvisioner(s3Service));
            }
            if (waitConditionSignals == null && s3Service != null && presigner != null && reachableEndpoint != null) {
                discovered.add(new WaitConditionHandleCfnProvisioner(s3Service, presigner, reachableEndpoint));
            }
            if (waitConditionSignals == null && s3Service != null && reachableEndpoint != null) {
                discovered.add(new WaitConditionCfnProvisioner(s3Service, objectMapper, reachableEndpoint));
            }
            if (snsService != null) {
                discovered.add(new SnsCfnProvisioner(snsService, CfnResourceAccesses.unchecked()));
            }
            if (sesService != null && sesIdentityService != null && sesConfigurationSetService != null) {
                discovered.add(new SesCfnProvisioner(sesService, sesIdentityService, sesConfigurationSetService));
                discovered.add(new SesTemplateCfnProvisioner(mock(SesTemplateService.class), sesService));
            }
            if (sesConfigurationSetService != null) {
                discovered.add(new SesEventDestinationCfnProvisioner(sesConfigurationSetService));
            }
            if (sesReceiptRuleService != null && sesIdentityService != null) {
                discovered.add(new SesReceiptRuleCfnProvisioner(sesReceiptRuleService, sesIdentityService));
                discovered.add(new SesReceiptRuleSetCfnProvisioner(sesReceiptRuleService));
            }
            if (dynamoDbService != null) {
                NativeDynamoDbBackend backend = new NativeDynamoDbBackend(null, null, null, dynamoDbService, null, null, objectMapper);
                discovered.add(new DynamoDbCfnProvisioner(new DynamoDbFacade(backend, backend,
                        new RegionResolver("us-east-1", "000000000000")), call -> {
                            if (!"DeleteTable".equals(call.action())) {
                                throw new AssertionError("Unexpected DynamoDB wire operation: " + call.action());
                            }
                            backend.deleteTable(call.scope(), call.body().path("TableName").asText());
                            return new Reply(200, null, Map.of());
                        }, mock(ApplicationAutoScalingService.class), null, access,
                        mock(CreatedServiceLinkedRoles.class)));
            }
            if (ssmService != null) {
                discovered.add(new SsmCfnProvisioner(ssmService));
                discovered.add(new SsmDocumentCfnProvisioner(ssmService));
                discovered.add(new SsmServiceSettingCfnProvisioner(ssmService, CfnResourceAccesses.unchecked()));
                discovered.add(new SsmAssociationCfnProvisioner(ssmService, stateManager(ssmService)));
                discovered.add(new SsmResourcePolicyCfnProvisioner(ssmService));
            }
            if (ssmPatchBaselines != null) {
                discovered.add(new SsmPatchBaselineCfnProvisioner(ssmPatchBaselines, access));
            }
            if (ssmResourceDataSyncs != null) {
                discovered.add(new SsmResourceDataSyncCfnProvisioner(ssmResourceDataSyncs));
            }
            if (kmsService != null) {
                discovered.add(new KmsCfnProvisioner(kmsService));
                discovered.add(new KmsReplicaKeyCfnProvisioner(kmsService, CfnResourceAccesses.unchecked()));
            }
            if (verifiedPermissionsService != null) {
                discovered.add(new VerifiedPermissionsCfnProvisioner(verifiedPermissionsService,
                        mock(CfnOperationCaller.class)));
                discovered.add(new VerifiedPermissionsAliasCfnProvisioner(verifiedPermissionsService));
                discovered.add(new VerifiedPermissionsIdentitySourceCfnProvisioner(verifiedPermissionsService,
                        CfnResourceAccesses.unchecked(), mock(CfnOperationCaller.class)));
            }
            if (ecrService != null) {
                discovered.add(new EcrCfnProvisioner(ecrService, mock(CfnOperationCaller.class)));
                discovered.add(new EcrRegistryCfnProvisioner(new EcrJsonHandler(ecrService, objectMapper),
                        ecrService));
            }
            if (pipesService != null) {
                discovered.add(new PipesCfnProvisioner(pipesService, objectMapper));
            }
            if (cognitoService != null) {
                discovered.add(new CognitoCfnProvisioner(cognitoService, mock(CfnOperationCaller.class)));
                discovered.add(new CognitoLogDeliveryCfnProvisioner(cognitoService));
                discovered.add(new CognitoIdentityPoolCfnProvisioner(mock(CognitoIdentityService.class),
                        CfnResourceAccesses.unchecked()));
                discovered.add(new CognitoIdentityPoolRolesCfnProvisioner(mock(CognitoIdentityService.class),
                        CfnResourceAccesses.unchecked()));
                discovered.add(new CognitoIdentityPoolPrincipalTagCfnProvisioner(mock(CognitoIdentityService.class),
                        CfnResourceAccesses.unchecked()));
                discovered.add(new CognitoIdentityProviderCfnProvisioner(cognitoService));
                discovered.add(new CognitoResourceServerCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolGroupCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolUserCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolUserToGroupAttachmentCfnProvisioner(cognitoService));
            }
            if (cloudFrontService != null) {
                discovered.add(new CloudFrontCfnProvisioner(cloudFrontService));
            }
            if (firehoseService != null) {
                discovered.add(new FirehoseCfnProvisioner(firehoseService, mock(FirehoseKeyAuthorizer.class),
                        mock(CfnOperationCaller.class)));
            }
            discovered.add(new AthenaCfnProvisioner(mock(AthenaService.class), mock(AthenaPreparedStatementService.class),
                    mock(AthenaJsonHandler.class)));
            discovered.add(new DocDbCfnProvisioner(mock(DocDbService.class), mock(RdsFamilyIdentifiers.class),
                    mock(CfnOperationCaller.class)));
            discovered.add(new MskCfnProvisioner(mock(MskService.class), mock(MskScramSecretsService.class),
                    mock(CfnResourceAccess.class), mock(CfnOperationCaller.class)));
            discovered.add(new DlmCfnProvisioner(mock(DlmService.class)));
            discovered.add(new SecurityHubCfnProvisioner(mock(SecurityHubService.class), mock(RegionResolver.class),
                    mock(CfnResourceAccess.class)));
            discovered.add(new SecurityHubResourceCfnProvisioner(mock(SecurityHubService.class),
                    mock(SecurityHubInsightsService.class), mock(SecurityHubCustomActionsService.class),
                    mock(SecurityHubAutomationRulesService.class), mock(RegionResolver.class),
                    mock(CfnOperationCaller.class)));
            discovered.add(new ApiGatewayVpcLinkCfnProvisioner(mock(ApiGatewayService.class)));
            discovered.add(new ApiGatewayV2ResponseCfnProvisioner(mock(ApiGatewayV2Service.class)));
            discovered.add(new ApiGatewayDocumentationCfnProvisioner(mock(ApiGatewayService.class)));
            discovered.add(new CognitoManagedLoginBrandingCfnProvisioner(mock(CognitoService.class)));
            discovered.add(new CognitoPoolAttachmentCfnProvisioner(mock(CognitoService.class)));
            discovered.add(new CloudFrontConfigurationCfnProvisioner(mock(CloudFrontService.class)));
            discovered.add(new CloudFrontMonitoringCfnProvisioner(mock(CloudFrontService.class)));
            discovered.add(new CloudFrontVpcOriginCfnProvisioner(mock(CloudFrontVpcOriginService.class),
                    mock(CloudFrontService.class)));
            discovered.add(new GlobalAcceleratorCfnProvisioner(mock(GlobalAcceleratorService.class)));
            discovered.add(new NetworkFirewallCfnProvisioner(mock(NetworkFirewallService.class)));
            discovered.add(new SageMakerCfnProvisioner(mock(SageMakerService.class), mock(SageMakerKeyAccess.class),
                    mock(CfnOperationCaller.class)));
            discovered.add(new SageMakerDomainCfnProvisioner(mock(SageMakerDomainService.class),
                    mock(SageMakerKeyAccess.class), mock(CfnOperationCaller.class)));
            discovered.add(new SageMakerNamedResourceCfnProvisioner(mock(SageMakerNotebookService.class),
                    mock(SageMakerModelPackageGroupService.class), mock(CfnOperationCaller.class), access));
            discovered.add(new DmsCfnProvisioner(mock(DmsService.class), mock(DmsKeyAccess.class),
                    mock(CfnOperationCaller.class)));
            discovered.add(new PrometheusCfnProvisioner(mock(ApsService.class), mock(ApsAnomalyDetectorService.class),
                    mock(ApsWorkspaceKeys.class), mock(CfnOperationCaller.class), mock(CfnResourceAccess.class)));
            discovered.add(new PrometheusScraperCfnProvisioner(mock(ApsScraperService.class), mock(ApsService.class)));
            discovered.add(new ElasticBeanstalkCfnProvisioner(mock(ElasticBeanstalkService.class),
                    mock(CfnResourceAccess.class)));
            discovered.add(new ElasticBeanstalkVersionCfnProvisioner(mock(ElasticBeanstalkService.class)));
            discovered.add(new S3TablesTableCfnProvisioner(mock(S3TablesService.class), mock(CfnResourceAccess.class)));
            discovered.add(new S3TablesPolicyCfnProvisioner(
                    mock(S3TablesService.class), mock(CfnResourceAccess.class)));
            discovered.add(new MemoryDbCfnProvisioner(
                    mock(MemoryDbService.class), mock(MemoryDbGroupService.class)));
            discovered.add(new LakeFormationCfnProvisioner(
                    mock(LakeFormationService.class), mock(CfnResourceAccess.class)));
            discovered.add(new LakeFormationPermissionsCfnProvisioner(mock(LakeFormationService.class)));
            discovered.add(new FisCfnProvisioner(mock(FisService.class)));
            discovered.add(new IotJobCfnProvisioner(mock(IotJobTemplateService.class), mock(IotCommandService.class),
                    mock(IotLoggingService.class), mock(IotTagHandler.class)));
            discovered.add(new IotPackageCfnProvisioner(mock(IotPackageService.class)));
            discovered.add(new DataSyncCfnProvisioner(mock(DataSyncService.class)));
            discovered.add(new KinesisVideoCfnProvisioner(mock(KinesisVideoService.class), mock(RegionResolver.class)));
            discovered.add(new OamCfnProvisioner(mock(OamService.class)));
            discovered.add(new RolesAnywhereCfnProvisioner(mock(RolesAnywhereService.class),
                    CfnResourceAccesses.unchecked()));
            discovered.add(new DataSyncLocationCfnProvisioner(mock(DataSyncService.class)));
            discovered.add(new IdentityStoreCfnProvisioner(mock(IdentityStoreService.class),
                    mock(SsoAdminService.class), mock(CfnResourceAccess.class), mock(RegionResolver.class)));
            discovered.add(new CloudFrontKeyValueStoreCfnProvisioner(mock(CloudFrontService.class),
                    mock(CfnS3Documents.class), mock(CfnResourceAccess.class)));
            discovered.add(new CodeBuildReportGroupCfnProvisioner(mock(CodeBuildService.class),
                    mock(RegionResolver.class)));
            discovered.add(new SesContactListCfnProvisioner(mock(SesContactService.class), mock(RegionResolver.class)));
            discovered.add(new SesTenantCfnProvisioner(mock(SesService.class), mock(SesTenantService.class),
                    mock(SesReputationEntityService.class)));
            discovered.add(new SesSettingsCfnProvisioner(mock(SesService.class), mock(SesDedicatedIpService.class),
                    mock(SesCvetService.class), mock(SesReceiptRuleService.class), mock(SesAccountService.class)));
            discovered.add(new RamCfnProvisioner(mock(RamService.class),
                    new RegionResolver("us-east-1", "000000000000"), mock(CfnResourceAccess.class)));
            discovered.add(new CostAnomalyCfnProvisioner(mock(CostAnomalyService.class)));
            discovered.add(new CostCategoryCfnProvisioner(mock(CostCategoryService.class)));
            discovered.add(new XrayCfnProvisioner(mock(XrayService.class)));
            discovered.add(new AccessAnalyzerCfnProvisioner(mock(AccessAnalyzerService.class)));
            discovered.add(new AmazonMqCfnProvisioner(mock(AmazonMqService.class),
                    mock(AmazonMqConfigurationService.class)));
            discovered.add(new CodeArtifactCfnProvisioner(mock(CodeArtifactService.class),
                    mock(RegionResolver.class), mock(CfnResourceAccess.class), mock(CfnOperationCaller.class)));
            discovered.add(new Route53DnssecCfnProvisioner(mock(Route53DnssecService.class),
                    mock(CfnOperationCaller.class), CfnResourceAccesses.unchecked()));
            discovered.add(new Route53ResolverCfnProvisioner(mock(Route53ResolverService.class),
                    mock(RegionResolver.class)));
            discovered.add(new DnsFirewallCfnProvisioner(mock(Route53ResolverService.class),
                    mock(DnsFirewallService.class), CfnResourceAccesses.uncheckedDocuments(mock(S3Service.class)),
                    CfnResourceAccesses.unchecked(), mock(RegionResolver.class)));
            discovered.add(new ResolverQueryLogCfnProvisioner(mock(ResolverQueryLogService.class),
                    mock(ResolverConfigService.class), CfnResourceAccesses.unchecked(), mock(RegionResolver.class)));
            discovered.add(new BudgetsCfnProvisioner(mock(BudgetsService.class), mock(BudgetsJsonHandler.class),
                    mock(RegionResolver.class)));
            discovered.add(new NeptuneCfnProvisioner(mock(NeptuneService.class), mock(RdsFamilyIdentifiers.class),
                    mock(CfnOperationCaller.class)));
            discovered.add(new GlueSchemaRegistryCfnProvisioner(mock(GlueService.class), mock(GlueJsonHandler.class)));
            discovered.add(new GlueCatalogCfnProvisioner(mock(GlueService.class), mock(GlueJsonHandler.class)));
            discovered.add(new RumCfnProvisioner(mock(RumService.class), mock(RumDataService.class)));
            discovered.add(new CostReportCfnProvisioner(mock(CurJsonHandler.class), mock(CurService.class),
                    mock(BcmDataExportsJsonHandler.class), mock(BcmDataExportsService.class)));
            discovered.add(new AppIntegrationsCfnProvisioner(mock(AppIntegrationsService.class)));
            discovered.add(new RekognitionCfnProvisioner(mock(RekognitionCollectionService.class)));
            discovered.add(new ResourceGroupsCfnProvisioner(mock(ResourceGroupsService.class),
                    mock(RegionResolver.class)));
            discovered.add(new ServiceCatalogCfnProvisioner(mock(ServiceCatalogService.class),
                    mock(CfnResourceAccess.class)));
            discovered.add(new ServiceCatalogConstraintCfnProvisioner(mock(ServiceCatalogService.class)));
            discovered.add(new ServiceCatalogAssociationCfnProvisioner(mock(ServiceCatalogService.class)));
            discovered.add(new LightsailCfnProvisioner(mock(LightsailService.class)));
            discovered.add(new PaymentCryptographyCfnProvisioner(mock(PaymentCryptographyJsonHandler.class),
                    mock(PaymentCryptographyService.class)));
            discovered.add(new ResourceExplorer2CfnProvisioner(mock(ResourceExplorer2Service.class)));
            discovered.add(new CodeGuruReviewerCfnProvisioner(mock(CodeGuruReviewerService.class)));
            discovered.add(new GlueTableCfnProvisioner(mock(GlueService.class), mock(GlueJsonHandler.class), access));
            discovered.add(new GlueTableOptimizerCfnProvisioner(mock(GlueService.class), mock(GlueJsonHandler.class)));
            discovered.add(new GlueDefinitionCfnProvisioner(mock(GlueService.class), mock(GlueJsonHandler.class),
                    mock(CfnResourceAccess.class)));
            if (logsService != null) {
                discovered.add(new LogsCfnProvisioner(logsService, mock(LogGroupKeyAuthorizer.class)));
                discovered.add(new LogsLogStreamCfnProvisioner(logsService));
                discovered.add(new LogsTransformerCfnProvisioner(logsService, CfnResourceAccesses.unchecked()));
                discovered.add(new LogsAnomalyDetectorCfnProvisioner(
                        mock(CloudWatchLogsAnomalyDetectorService.class), mock(CfnOperationCaller.class)));
                discovered.add(new LogsDeliveryCfnProvisioner(mock(CloudWatchLogsDeliveryService.class)));
                discovered.add(new LogsDestinationCfnProvisioner(mock(CloudWatchLogsCrossAccountService.class),
                        CfnResourceAccesses.unchecked()));
                discovered.add(new LogsAccountPolicyCfnProvisioner(mock(CloudWatchLogsCrossAccountService.class)));
                discovered.add(new LogsQueryDefinitionCfnProvisioner(
                        mock(CloudWatchLogsQueryDefinitionService.class)));
                discovered.add(new LogsSubscriptionFilterCfnProvisioner(
                        new CloudWatchLogsSubscriptionFilterService(logsService,
                                mock(CloudWatchLogsSubscriptionAdmissionService.class))));
            }
            if (logsMetricFilterService != null) {
                discovered.add(new LogsMetricFilterCfnProvisioner(logsMetricFilterService));
            }
            if (kinesisService != null) {
                discovered.add(new KinesisCfnProvisioner(kinesisService));
                discovered.add(new KinesisStreamConsumerCfnProvisioner(kinesisService));
            }
            if (cloudWatchMetricsService != null) {
                discovered.add(new CloudWatchCfnProvisioner(cloudWatchMetricsService));
                discovered.add(new CloudWatchCompositeAlarmCfnProvisioner(cloudWatchMetricsService));
            }
            if (cloudWatchDashboardsService != null) {
                discovered.add(new CloudWatchMetricStreamCfnProvisioner(mock(CloudWatchMetricStreamsService.class)));
                discovered.add(new CloudWatchDashboardCfnProvisioner(cloudWatchDashboardsService));
                discovered.add(new CloudWatchAnomalyDetectorCfnProvisioner(
                        mock(CloudWatchDetectorsAndRulesHandler.class)));
            }
            if (cloudWatchInsightRulesService != null) {
                discovered.add(new CloudWatchInsightRuleCfnProvisioner(cloudWatchInsightRulesService));
            }
            if (otelEnrichmentService != null) {
                discovered.add(new CloudWatchOTelEnrichmentCfnProvisioner(otelEnrichmentService));
            }
            if (resourceMetricsConfigurationService != null) {
                discovered.add(new CloudWatchResourceMetricsConfigurationCfnProvisioner(
                        resourceMetricsConfigurationService));
            }
            if (observabilityAdminService != null) {
                discovered.add(new ObservabilityAdminTelemetryEnrichmentCfnProvisioner(observabilityAdminService));
            }
            if (iamService != null) {
                discovered.add(new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamServiceLinkedRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamAccessKeyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamInstanceProfileCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamGroupCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamUserToGroupAdditionCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamInlinePolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamOidcProviderCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService),
                        ssoAdminService == null ? mock(SsoAdminService.class) : ssoAdminService));
                discovered.add(new IamManagedPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)));
                discovered.add(new IamSamlProviderCfnProvisioner(mock(SAMLProviderService.class),
                        CfnResourceAccesses.unchecked(), new RegionResolver("us-east-1", "000000000000"), mock()));
                discovered.add(new IamServerCertificateCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService),
                        mock()));
            }
            if (eksService != null) {
                discovered.add(new EksCfnProvisioner(eksService, eksOperationCaller));
                discovered.add(new EksAccessEntryCfnProvisioner(eksService, mock(CfnEksAccessEntries.class)));
                discovered.add(new EksAddonCfnProvisioner(eksService, mock(EksAddonService.class),
                        mock(EksAddonInstaller.class)));
                discovered.add(new EksFargateProfileCfnProvisioner(eksService));
                discovered.add(new EksIdentityProviderConfigCfnProvisioner(eksService));
                discovered.add(new EksPodIdentityAssociationCfnProvisioner(eksService,
                        mock(EksPodIdentityAssociationService.class)));
            }
            if (elbV2Service != null) {
                discovered.add(new ElbV2CfnProvisioner(elbV2Service, CfnResourceAccesses.unchecked()));
                discovered.add(new ElbV2TrustStoreCfnProvisioner(elbV2Service, mock(ElbV2TrustStores.class),
                        mock(CfnS3Documents.class)));
            }
            if (elbClassicService != null) {
                discovered.add(new ElbClassicCfnProvisioner(elbClassicService));
            }
            if (ecsService != null) {
                discovered.add(new EcsCapacityCfnProvisioner(ecsService));
                discovered.add(new EcsTaskSetCfnProvisioner(new EcsJsonHandler(ecsService,
                        objectMapper, Mockito.mock(HostVolumePolicy.class)), ecsService));
                discovered.add(new EcsCfnProvisioner(ecsService, new EcsJsonHandler(ecsService,
                        objectMapper, Mockito.mock(HostVolumePolicy.class))));
            }
            if (efsService != null) {
                discovered.add(new EfsCfnProvisioner(efsService, mock(EfsFileSystemPolicies.class),
                        mock(CfnOperationCaller.class)));
            }
            if (apiGatewayService != null) {
                discovered.add(new ApiGatewayAccountCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayApiKeyCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayClientCertificateCfnProvisioner(apiGatewayService,
                        Mockito.mock(ApiGatewayClientCertificateService.class)));
                discovered.add(new ApiGatewayUsagePlanCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayDomainCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayV2DomainCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayGatewayResponseCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayRestApiCfnProvisioner(apiGatewayService,
                        CfnResourceAccesses.uncheckedDocuments(s3Service), objectMapper,
                        CfnResourceAccesses.unchecked()));
            }
            if (applicationAutoScalingService != null) {
                discovered.add(new ApplicationAutoScalingCfnProvisioner(applicationAutoScalingService, objectMapper));
            }
            if (apiGatewayV2Service != null) {
                discovered.add(new ApiGatewayV2CfnProvisioner(apiGatewayV2Service,
                        CfnResourceAccesses.uncheckedDocuments(s3Service), objectMapper));
            }
            if (autoScalingService != null) {
                discovered.add(new AutoScalingGroupCfnProvisioner(autoScalingService,
                        mock(AutoScalingNotifications.class)));
                discovered.add(new AutoScalingLifecycleHookCfnProvisioner(autoScalingService));
                discovered.add(new AutoScalingScalingPolicyCfnProvisioner(autoScalingService));
                discovered.add(new AutoScalingScheduledActionCfnProvisioner(autoScalingService));
                discovered.add(new AutoScalingWarmPoolCfnProvisioner(autoScalingService));
            }
            if (acmService != null) {
                discovered.add(new AcmCfnProvisioner(acmService, route53Service));
            }
            if (acmPcaService != null) {
                discovered.add(new AcmPcaCfnProvisioner(acmPcaService, config));
                discovered.add(new AcmPcaPermissionCfnProvisioner(acmPcaService, config));
                discovered.add(new AcmPcaCertificateCfnProvisioner(acmPcaService,
                        CfnResourceAccesses.unchecked(), config));
            }
            if (appSyncService != null) {
                discovered.add(new AppSyncCfnProvisioner(appSyncService,
                        CfnResourceAccesses.uncheckedDocuments(s3Service)));
                discovered.add(new AppSyncDomainCfnProvisioner(appSyncService));
            }
            if (lambdaService != null) {
                discovered.add(new LambdaAddressingCfnProvisioner(lambdaService,
                        CfnResourceAccesses.uncheckedFunctions(lambdaService)));
                discovered.add(new LambdaEventInvokeConfigCfnProvisioner(lambdaService,
                        CfnResourceAccesses.uncheckedFunctions(lambdaService)));
                discovered.add(new LambdaResourcePolicyCfnProvisioner(lambdaService, CfnResourceAccesses.unchecked()));
                discovered.add(new LambdaLayerVersionPermissionCfnProvisioner(
                        mock(LambdaLayerPolicyService.class), CfnResourceAccesses.unchecked()));
                discovered.add(new LambdaVersionAliasCfnProvisioner(lambdaService,
                        CfnResourceAccesses.uncheckedFunctions(lambdaService), mock(ProvisionedConcurrencyPool.class), mock(LambdaAliasDeployment.class)));
                discovered.add(new LambdaEventSourceMappingCfnProvisioner(lambdaService,
                        mock(CfnOperationCaller.class)));
                if (lambdaCodeSigningConfigService != null) {
                    discovered.add(new LambdaCodeSigningConfigCfnProvisioner(lambdaCodeSigningConfigService,
                            lambdaService, new RegionResolver("us-east-1", "000000000000")));
                }
            }
            if (flowLogService != null) {
                discovered.add(new Ec2FlowLogCfnProvisioner(flowLogService, ec2Service, access));
            }
            if (privateLinkService != null) {
                discovered.add(new Ec2VpcEndpointServiceCfnProvisioner(privateLinkService, ec2Service));
            }
            if (iotAuthorizerService != null) {
                discovered.add(new IotAuthorizerCfnProvisioner(iotAuthorizerService));
            }
            if (iotDomainConfigurationService != null) {
                discovered.add(new IotDomainConfigurationCfnProvisioner(iotDomainConfigurationService));
            }
            if (iotService != null) {
                discovered.add(new IotCfnProvisioner(iotService));
                discovered.add(new IotRegistryCfnProvisioner(iotService, mock(CfnResourceAccess.class)));
            }
            if (lambdaMicrovmsService != null) {
                discovered.add(new LambdaMicrovmsCfnProvisioner(lambdaMicrovmsService));
            }
            if (lambdaWebService != null) {
                discovered.add(new LambdaWebCfnProvisioner(lambdaWebService, mock(CfnOperationCaller.class)));
            }
            if (awsConfigService != null) {
                discovered.add(new ConfigCfnProvisioner(awsConfigService));
                discovered.add(new ConfigServiceCfnProvisioner(awsConfigService, mock(ConfigServiceJsonHandler.class)));
            }
            if (organizationsService != null) {
                discovered.add(new OrganizationsCfnProvisioner(organizationsService,
                        new RegionResolver("us-east-1", "000000000000")));
            }
            if (dsqlService != null) {
                discovered.add(new DsqlCfnProvisioner(dsqlService, mock(CfnOperationCaller.class)));
            }
            if (ssoAdminService != null) {
                discovered.add(new SsoPermissionSetCfnProvisioner(ssoAdminService, CfnResourceAccesses.unchecked()));
                discovered.add(new SsoAssignmentCfnProvisioner(ssoAdminService, CfnResourceAccesses.unchecked()));
                discovered.add(new SsoApplicationCfnProvisioner(ssoAdminService));
                discovered.add(new SsoInstanceCfnProvisioner(ssoAdminService,
                        new RegionResolver("us-east-1", "000000000000")));
            }
            if (sqsService != null) {
                discovered.add(new SqsCfnProvisioner(sqsService));
            }
            if (backupService != null) {
                discovered.add(new BackupVaultCfnProvisioner(backupService, mock(CfnOperationCaller.class)));
                discovered.add(new BackupAirGappedVaultCfnProvisioner(backupService,
                        mock(CfnOperationCaller.class)));
                discovered.add(new BackupPlanCfnProvisioner(backupService, mock(BackupAuditService.class)));
                discovered.add(new BackupRestoreTestingCfnProvisioner(mock(BackupRestoreTestingService.class)));
            }
            if (eventBridgeService != null) {
                discovered.add(new EventsCfnProvisioner(eventBridgeService, AllowingAuthorizers.allowBusKeys(),
                        AllowingAuthorizers.anyEventBridgeKey(),
                        mock(CfnOperationCaller.class), CfnResourceAccesses.unchecked()));
                discovered.add(new EventsArchiveCfnProvisioner(eventBridgeService,
                        AllowingAuthorizers.anyEventBridgeKey(), mock(CfnOperationCaller.class)));
            }
            if (batchService != null) {
                discovered.add(new BatchCfnProvisioner(batchService, CfnResourceAccesses.unchecked()));
                discovered.add(new BatchSchedulingPolicyCfnProvisioner(batchService));
                discovered.add(new BatchConsumableResourceCfnProvisioner(batchService));
            }
            if (rdsService != null) {
                discovered.add(new RdsCfnProvisioner(rdsService, mock(RdsFamilyIdentifiers.class), dynamicReferences,
                        rdsOperationCaller, mock(RdsExpressClusters.class),
                        CfnResourceAccesses.unchecked()));
                discovered.add(new RdsDbClusterEndpointCfnProvisioner(rdsService));
                discovered.add(new RdsFamilyGroupCfnProvisioner(rdsService));
                discovered.add(new RdsDbProxyCfnProvisioner(rdsService));
                discovered.add(new RdsDbProxyEndpointCfnProvisioner(rdsService));
                discovered.add(new RdsDbProxyTargetGroupCfnProvisioner(rdsService));
                discovered.add(new RdsOptionGroupCfnProvisioner(rdsService));
                discovered.add(new RdsSnapshotCfnProvisioner(rdsService));
                discovered.add(new RdsEventSubscriptionCfnProvisioner(rdsService));
                discovered.add(new RdsGlobalClusterCfnProvisioner(rdsService));
            }
            if (rdsIntegrationService != null) {
                discovered.add(new RdsIntegrationCfnProvisioner(rdsService, rdsIntegrationService));
            }
            if (secretsManagerService != null) {
                discovered.add(new SecretsManagerCfnProvisioner(secretsManagerService,
                        mock(SecretKeyAuthorizer.class), mock(CfnOperationCaller.class)));
                discovered.add(new SecretTargetAttachmentCfnProvisioner(
                        secretsManagerService, rdsService, docDbService, objectMapper));
                discovered.add(new SecretRotationScheduleCfnProvisioner(secretsManagerService,
                        CfnResourceAccesses.unchecked()));
            }
            if (secretsManagerService != null && sqsService != null && snsService != null && logsService != null
                    && kinesisService != null) {
                discovered.add(new ResourcePolicyCfnProvisioner(new CfnResourcePolicies(secretsManagerService,
                        sqsService, snsService, logsService, kinesisService, s3VectorsService, ecrService, bedrockService,
                        mock(BedrockAgentCoreResourcePolicyService.class), CfnResourceAccesses.unchecked(),
                        new ResourcePolicyValidator(arn -> true))));
            }
            if (wafV2Service != null) {
                discovered.add(new WafV2CfnProvisioner(wafV2Service));
                discovered.add(new WafV2RuleGroupCfnProvisioner(wafV2Service));
            }
            if (ec2Service != null && ssmService != null) {
                discovered.add(new Ec2KeyPairCfnProvisioner(ec2Service, ssmService));
            }
            if (ec2Service != null) {
                discovered.add(new Ec2VpcCfnProvisioner(ec2Service, mock(Ec2IpamService.class),
                        mock(Ec2VpcEncryptionControlService.class)));
                discovered.add(new Ec2VpcEncryptionControlCfnProvisioner(
                        mock(Ec2VpcEncryptionControlService.class), ec2Service));
                discovered.add(new Ec2SnapshotCfnProvisioner(ec2Service, mock(Ec2BlockPublicAccessService.class)));
                discovered.add(new Ec2CapacityReservationCfnProvisioner(ec2Service));
                discovered.add(new Ec2HostCfnProvisioner(ec2Service));
                discovered.add(new Ec2ClientVpnCfnProvisioner(mock(Ec2ClientVpnService.class), ec2Service));
                discovered.add(new Ec2IpamCfnProvisioner(mock(Ec2IpamService.class), ec2Service,
                        mock(CfnResourceAccess.class)));
                discovered.add(new Ec2DhcpCfnProvisioner(ec2Service));
                discovered.add(new Ec2EipAssociationCfnProvisioner(ec2Service));
                discovered.add(new Ec2VolumeCfnProvisioner(ec2Service, access));
                discovered.add(new Ec2VpcEndpointCfnProvisioner(ec2Service));
                discovered.add(new Ec2VpcGatewayAttachmentCfnProvisioner(ec2Service, mock(Ec2VpnGatewayService.class)));
                discovered.add(new Ec2VpcPeeringConnectionCfnProvisioner(ec2Service, access));
                discovered.add(new Ec2TransitGatewayCfnProvisioner(ec2Service));
                discovered.add(new Ec2TransitGatewayRouteCfnProvisioner(ec2Service));
                discovered.add(new Ec2TaggedResourceCfnProvisioner(ec2Service, mock(Ec2CustomerGatewayService.class),
                        mock(Ec2VpnGatewayService.class)));
                discovered.add(new Ec2VpnConnectionCfnProvisioner(mock(Ec2VpnConnectionService.class), ec2Service));
                discovered.add(new Ec2VpnRoutingCfnProvisioner(mock(Ec2VpnConnectionService.class),
                        mock(Ec2VpnGatewayService.class), CfnResourceAccesses.unchecked()));
                discovered.add(new Ec2PlacementGroupCfnProvisioner(mock(Ec2PlacementGroupService.class)));
                discovered.add(new Ec2NetworkAclCfnProvisioner(ec2Service));
                discovered.add(new Ec2SecurityGroupCfnProvisioner(ec2Service));
                discovered.add(new Ec2SecurityGroupRuleCfnProvisioner(ec2Service, access));
                discovered.add(new Ec2InstanceCfnProvisioner(ec2Service, ssmService,
                        ssmService == null ? null : stateManager(ssmService), access));
                discovered.add(new Ec2LaunchTemplateCfnProvisioner(ec2Service));
                discovered.add(new Ec2NetworkCfnProvisioner(ec2Service, mock(Ec2IpamService.class),
                        mock(Ec2AddressTransferService.class)));
                discovered.add(new Ec2NetworkInterfaceCfnProvisioner(ec2Service));
                discovered.add(new Ec2VpcCidrBlockCfnProvisioner(ec2Service, mock(Ec2IpamService.class)));
                discovered.add(new Ec2SubnetCidrBlockCfnProvisioner(ec2Service, mock(Ec2IpamService.class)));
                discovered.add(new Ec2SecurityGroupVpcAssociationCfnProvisioner(ec2Service));
                discovered.add(new Ec2FleetCfnProvisioner(mock(Ec2FleetService.class), ec2Service,
                        CfnResourceAccesses.unchecked()));
                discovered.add(new Ec2GatewayRouteTableCfnProvisioner(ec2Service, mock(Ec2VpnGatewayService.class)));
            }
            if (route53Service != null) {
                discovered.add(new Route53CfnProvisioner(route53Service, CfnResourceAccesses.unchecked()));
                discovered.add(new Route53DelegationCfnProvisioner(route53Service, mock(RegionResolver.class)));
                discovered.add(new Route53CidrCollectionCfnProvisioner(route53Service,
                        CfnResourceAccesses.unchecked()));
            }
            if (cloudTrailService != null) {
                discovered.add(new CloudTrailCfnProvisioner(cloudTrailService));
            }
            if (schedulerService != null) {
                discovered.add(new SchedulerScheduleGroupCfnProvisioner(schedulerService));
                discovered.add(new SchedulerScheduleCfnProvisioner(schedulerService,
                        mock(CfnOperationCaller.class)));
            }
            if (codeDeployService != null) {
                discovered.add(new CodeDeployCfnProvisioner(codeDeployService));
                discovered.add(new CodeDeployDeploymentGroupCfnProvisioner(codeDeployService));
            }
            if (emrService != null && emrHandler != null) {
                discovered.add(new EmrCfnProvisioner(emrService, emrHandler));
            }
            if (emrStudioService != null) {
                discovered.add(new EmrStudioCfnProvisioner(emrStudioService));
            }
            if (emrContainersService != null) {
                discovered.add(new EmrContainersCfnProvisioner(emrContainersService));
                discovered.add(new EmrContainersJobTemplateCfnProvisioner(emrContainersService));
            }
            if (emrServerlessService != null && emrServerlessJobRunService != null) {
                discovered.add(new EmrServerlessCfnProvisioner(emrServerlessService, emrServerlessJobRunService));
            }
            if (transferService != null) {
                discovered.add(new TransferCfnProvisioner(transferService));
            }
            if (elastiCacheService != null && elastiCacheMemcachedService != null) {
                discovered.add(new ElastiCacheCfnProvisioner(elastiCacheService, elastiCacheMemcachedService,
                        mock(ElastiCacheKeyAccess.class), mock(CfnOperationCaller.class)));
                discovered.add(new ElastiCacheParameterGroupCfnProvisioner(elastiCacheService));
                discovered.add(new ElastiCacheSnapshotCfnProvisioner(elastiCacheService,
                        mock(ElastiCacheKeyAccess.class), mock(CfnOperationCaller.class)));
            }
            if (elastiCacheServerlessService != null) {
                discovered.add(new ElastiCacheServerlessCfnProvisioner(elastiCacheServerlessService,
                        mock(ElastiCacheKeyAccess.class), mock(CfnOperationCaller.class)));
            }
            if (amplifyGen3Service != null && config != null) {
                discovered.add(new AmplifyGen3CfnProvisioner(amplifyGen3Service, config));
            }
            if (gen3NetworkConnectors != null) {
                discovered.add(new AmplifyGen3ConnectCfnProvisioner(amplifyGen3Service, gen3NetworkConnectors,
                        gen3Integrations, config));
            }
            if (gen3Domains != null) {
                discovered.add(new AmplifyGen3DomainCfnProvisioner(gen3Domains, amplifyGen3Service, config));
            }
            if (amplifyUiBuilderService != null && config != null) {
                discovered.add(new AmplifyUiBuilderCfnProvisioner(amplifyUiBuilderService, config));
            }
            if (mwaaService != null) {
                discovered.add(new MwaaCfnProvisioner(mwaaService, mock(MwaaKmsKey.class),
                        mock(CfnOperationCaller.class)));
            }
            if (openSearchService != null) {
                discovered.add(new OpenSearchCfnProvisioner(openSearchService, mock(CfnOperationCaller.class)));
            }
            if (redshiftService != null) {
                discovered.add(new RedshiftClusterCfnProvisioner(redshiftService, mock(CfnOperationCaller.class),
                        mock(RedshiftResourcePolicies.class), mock(RedshiftKeyAccess.class)));
                discovered.add(new RedshiftEventSubscriptionCfnProvisioner(redshiftService));
                discovered.add(new RedshiftIntegrationCfnProvisioner(redshiftService,
                        mock(RedshiftDynamoDbZeroEtlConsumer.class), mock(CfnOperationCaller.class),
                        mock(RedshiftKeyAccess.class)));
                discovered.add(new RedshiftSnapshotCfnProvisioner(redshiftService, mock(CfnOperationCaller.class),
                        mock(RedshiftKeyAccess.class)));
            }
            if (redshiftScheduledActionService != null) {
                discovered.add(new RedshiftScheduledActionCfnProvisioner(redshiftScheduledActionService,
                        CfnResourceAccesses.unchecked()));
            }
            if (redshiftServerlessService != null) {
                discovered.add(new RedshiftServerlessSnapshotCfnProvisioner(redshiftServerlessService));
                discovered.add(new RedshiftServerlessCfnProvisioner(redshiftServerlessService,
                        mock(CfnOperationCaller.class), mock(RedshiftServerlessSnapshotCopyService.class),
                        mock(RedshiftResourcePolicies.class), mock(RedshiftServerlessSharedSnapshots.class),
                        mock(RedshiftKeyAccess.class)));
            }
            if (codeBuildService != null) {
                discovered.add(new CodeBuildSourceCredentialCfnProvisioner(codeBuildService));
            }
            if (cloudMapService != null) {
                discovered.add(new CloudMapCfnProvisioner(cloudMapService));
                discovered.add(new CloudMapInstanceCfnProvisioner(cloudMapService));
            }
            if (eventBridgeV2Service != null) {
                discovered.add(new EventsV2CfnProvisioner(eventBridgeV2Service,
                        new EventBusV2KeyAuthorizer(mock(ForwardedRequestAuthorizer.class)),
                        mock(CfnOperationCaller.class)));
                discovered.add(new EventsV2ResourcePolicyCfnProvisioner(eventBridgeV2Service,
                        CfnResourceAccesses.unchecked()));
            }
            if (guardDutyService != null) {
                discovered.add(new GuardDutyMalwareProtectionPlanCfnProvisioner(guardDutyService));
                discovered.add(new GuardDutyDetectorCfnProvisioner(guardDutyService,
                        new RegionResolver("us-east-1", "000000000000")));
                discovered.add(new GuardDutyListCfnProvisioner(
                        new GuardDutyListService(guardDutyService), guardDutyService,
                        CfnResourceAccesses.unchecked(),
                        new RegionResolver("us-east-1", "000000000000")));
            }
            if (bedrockService != null) {
                discovered.add(new BedrockCfnProvisioner(bedrockService));
                discovered.add(new BedrockGuardrailCfnProvisioner(bedrockService, CfnResourceAccesses.unchecked(),
                        mock(GuardrailKeyAccess.class), mock(CfnOperationCaller.class)));
            }
            if (bedrockAgentCoreControlService != null && bedrockAgentCoreMemoryService != null) {
                discovered.add(new BedrockAgentCoreCfnProvisioner(bedrockAgentCoreControlService,
                        bedrockAgentCoreMemoryService, mock(CfnOperationCaller.class)));
                discovered.add(new BedrockAgentCoreToolCfnProvisioner(mock(BedrockAgentCoreToolsService.class)));
                discovered.add(new BedrockAgentCoreCredentialProviderCfnProvisioner(
                        mock(BedrockAgentCoreCredentialProviderService.class)));
                discovered.add(new BedrockAgentCoreHarnessCfnProvisioner(mock(BedrockAgentCoreHarnessRegistry.class)));
                discovered.add(new BedrockAgentCoreGatewayCfnProvisioner(mock(BedrockAgentCoreGatewayService.class),
                        mock(BedrockAgentCoreGatewayRuleService.class)));
            }
            return discovered;
        }

        public Builder s3Vectors(S3VectorsService v) {
            this.s3VectorsService = v;
            return this;
        }

        public Builder s3Tables(S3TablesService v) {
            this.s3TablesService = v;
            return this;
        }

        public Builder signer(SignerService v) {
            this.signerService = v;
            return this;
        }

        public Builder s3(S3Service v) {
            this.s3Service = v;
            return this;
        }

        public Builder presignedUrls(PreSignedUrlGenerator v) {
            this.presigner = v;
            return this;
        }

        public Builder sns(SnsService v) {
            this.snsService = v;
            return this;
        }

        public Builder ses(SesService v) {
            this.sesService = v;
            return this;
        }

        public Builder sesConfigurationSets(SesConfigurationSetService v) {
            this.sesConfigurationSetService = v;
            return this;
        }

        public Builder sesIdentity(SesIdentityService v) {
            this.sesIdentityService = v;
            return this;
        }

        public Builder sesReceiptRules(SesReceiptRuleService v) {
            this.sesReceiptRuleService = v;
            return this;
        }

        public Builder dynamoDb(DynamoDbService v) {
            this.dynamoDbService = v;
            return this;
        }

        public Builder lambda(LambdaService v) {
            this.lambdaService = v;
            return this;
        }

        public Builder lambdaCodeSigningConfig(LambdaCodeSigningConfigService v) {
            this.lambdaCodeSigningConfigService = v;
            return this;
        }

        public Builder appSync(AppSyncService v) {
            this.appSyncService = v;
            return this;
        }

        public Builder appConfig(AppConfigService v) {
            this.appConfigService = v;
            return this;
        }



        public Builder iam(IamService v) {
            this.iamService = v;
            return this;
        }

        public Builder ssm(SsmService v) {
            this.ssmService = v;
            return this;
        }

        public Builder ssmPatchBaselines(SsmPatchBaselineService value) {
            this.ssmPatchBaselines = value;
            return this;
        }

        public Builder ssmResourceDataSyncs(SsmResourceDataSyncService value) {
            this.ssmResourceDataSyncs = value;
            return this;
        }

        public Builder kms(KmsService v) {
            this.kmsService = v;
            return this;
        }

        public Builder verifiedPermissions(VerifiedPermissionsService v) {
            this.verifiedPermissionsService = v;
            return this;
        }

        public Builder secretsManager(SecretsManagerService v) {
            this.secretsManagerService = v;
            return this;
        }

        public Builder eventBridge(EventBridgeService v) {
            this.eventBridgeService = v;
            return this;
        }

        public Builder apiGateway(ApiGatewayService v) {
            this.apiGatewayService = v;
            return this;
        }

        public Builder applicationAutoScaling(ApplicationAutoScalingService v) {
            this.applicationAutoScalingService = v;
            return this;
        }

        public Builder apiGatewayV2(ApiGatewayV2Service v) {
            this.apiGatewayV2Service = v;
            return this;
        }

        public Builder ecr(EcrService v) {
            this.ecrService = v;
            return this;
        }

        public Builder pipes(PipesService v) {
            this.pipesService = v;
            return this;
        }

        public Builder cognito(CognitoService v) {
            this.cognitoService = v;
            return this;
        }

        public Builder lambdaLayer(LambdaLayerService v) {
            this.lambdaLayerService = v;
            return this;
        }

        public Builder objectMapper(ObjectMapper v) {
            this.objectMapper = v;
            return this;
        }

        public Builder customResourceResponseStore(CustomResourceResponseStore v) {
            this.customResourceResponseStore = v;
            return this;
        }

        public Builder reachableEndpoint(ContainerReachableEndpoint v) {
            this.reachableEndpoint = v;
            return this;
        }

        public Builder waitConditionSignals(WaitConditionSignals v) {
            this.waitConditionSignals = v;
            return this;
        }

        public Builder ecs(EcsService v) {
            this.ecsService = v;
            return this;
        }

        public Builder efs(EfsService v) {
            this.efsService = v;
            return this;
        }

        public Builder elbV2(ElbV2Service v) {
            this.elbV2Service = v;
            return this;
        }

        public Builder elbClassic(ElbClassicService v) {
            this.elbClassicService = v;
            return this;
        }

        public Builder stepFunctions(StepFunctionsService v) {
            this.stepFunctionsService = v;
            return this;
        }

        public Builder batch(BatchService v) {
            this.batchService = v;
            return this;
        }

        public Builder ec2(Ec2Service v) {
            this.ec2Service = v;
            return this;
        }

        public Builder rds(RdsService v) {
            return rds(v, mock(CfnOperationCaller.class));
        }

        public Builder rds(RdsService v, CfnOperationCaller operationCaller) {
            this.rdsService = v;
            this.rdsOperationCaller = operationCaller;
            return this;
        }

        public Builder rdsIntegrations(RdsIntegrationService v) {
            this.rdsIntegrationService = v;
            return this;
        }

        public Builder route53(Route53Service v) {
            this.route53Service = v;
            return this;
        }

        public Builder cloudTrail(CloudTrailService v) {
            this.cloudTrailService = v;
            return this;
        }

        public Builder scheduler(SchedulerService v) {
            this.schedulerService = v;
            return this;
        }

        public Builder codeDeploy(CodeDeployService v) {
            this.codeDeployService = v;
            return this;
        }

        public Builder emr(EmrService v) {
            this.emrService = v;
            return this;
        }

        public Builder emrHandler(EmrHandler v) {
            this.emrHandler = v;
            return this;
        }

        public Builder emrStudio(EmrStudioService v) {
            this.emrStudioService = v;
            return this;
        }

        public Builder emrContainers(EmrContainersService v) {
            this.emrContainersService = v;
            return this;
        }

        public Builder emrServerless(EmrServerlessService v) {
            this.emrServerlessService = v;
            return this;
        }

        public Builder emrServerlessJobRuns(EmrServerlessJobRunService v) {
            this.emrServerlessJobRunService = v;
            return this;
        }

        public Builder transfer(TransferService v) {
            this.transferService = v;
            return this;
        }

        public Builder eks(EksService v) {
            return eks(v, mock(CfnOperationCaller.class));
        }

        public Builder eks(EksService v, CfnOperationCaller operationCaller) {
            this.eksService = v;
            this.eksOperationCaller = operationCaller;
            return this;
        }

        public Builder logs(CloudWatchLogsService v) {
            this.logsService = v;
            return this;
        }

        public Builder kinesis(KinesisService v) {
            this.kinesisService = v;
            return this;
        }

        public Builder cloudWatchMetrics(CloudWatchMetricsService v) {
            this.cloudWatchMetricsService = v;
            return this;
        }

        public Builder autoScaling(AutoScalingService v) {
            this.autoScalingService = v;
            return this;
        }

        public Builder acm(AcmService v) {
            this.acmService = v;
            return this;
        }

        public Builder acmPca(AcmPcaService v) {
            this.acmPcaService = v;
            return this;
        }

        public Builder firehose(FirehoseService v) {
            this.firehoseService = v;
            return this;
        }

        public Builder docDb(DocDbService v) {
            this.docDbService = v;
            return this;
        }

        public Builder cloudFront(CloudFrontService v) {
            this.cloudFrontService = v;
            return this;
        }

        public Builder flowLog(FlowLogService v) {
            this.flowLogService = v;
            return this;
        }

        public Builder privateLink(Ec2PrivateLinkService v) {
            this.privateLinkService = v;
            return this;
        }

        public Builder cloudWatchDashboards(CloudWatchDashboardsService v) {
            this.cloudWatchDashboardsService = v;
            return this;
        }

        public Builder cloudWatchInsightRules(CloudWatchInsightRulesService v) {
            this.cloudWatchInsightRulesService = v;
            return this;
        }

        public Builder otelEnrichment(OTelEnrichmentService v) {
            this.otelEnrichmentService = v;
            return this;
        }

        public Builder resourceMetricsConfigurations(ResourceMetricsConfigurationService v) {
            this.resourceMetricsConfigurationService = v;
            return this;
        }

        public Builder observabilityAdmin(ObservabilityAdminService v) {
            this.observabilityAdminService = v;
            return this;
        }

        public Builder logsMetricFilters(CloudWatchLogsMetricFilterService v) {
            this.logsMetricFilterService = v;
            return this;
        }

        public Builder iotAuthorizer(IotAuthorizerService v) {
            this.iotAuthorizerService = v;
            return this;
        }

        public Builder iotDomainConfiguration(IotDomainConfigurationService v) {
            this.iotDomainConfigurationService = v;
            return this;
        }

        public Builder iot(IotService v) {
            this.iotService = v;
            return this;
        }

        public Builder lambdaMicrovms(LambdaMicrovmsService v) {
            this.lambdaMicrovmsService = v;
            return this;
        }

        public Builder lambdaWeb(LambdaWebService v) {
            this.lambdaWebService = v;
            return this;
        }

        public Builder awsConfig(AwsConfigService v) {
            this.awsConfigService = v;
            return this;
        }

        public Builder organizations(OrganizationsService v) {
            this.organizationsService = v;
            return this;
        }

        public Builder dsql(DsqlService v) {
            this.dsqlService = v;
            return this;
        }

        public Builder ssoAdmin(SsoAdminService v) {
            this.ssoAdminService = v;
            return this;
        }

        public Builder sqs(SqsService v) {
            this.sqsService = v;
            return this;
        }

        public Builder wafV2(WafV2Service v) {
            this.wafV2Service = v;
            return this;
        }

        public Builder backup(BackupService v) {
            this.backupService = v;
            return this;
        }

        /** The cache cluster provisioner needs both engines' services; name this and elastiCacheMemcached. */
        public Builder elastiCache(ElastiCacheService s) {
            this.elastiCacheService = s;
            return this;
        }

        public Builder elastiCacheMemcached(ElastiCacheMemcachedService s) {
            this.elastiCacheMemcachedService = s;
            return this;
        }

        public Builder elastiCacheServerless(ElastiCacheServerlessService s) {
            this.elastiCacheServerlessService = s;
            return this;
        }

        public Builder amplifyGen3Service(AmplifyGen3Service s) {
            this.amplifyGen3Service = s;
            return this;
        }

        public Builder gen3NetworkConnectors(Gen3NetworkConnectors s) {
            this.gen3NetworkConnectors = s;
            return this;
        }

        public Builder gen3Integrations(Gen3Integrations s) {
            this.gen3Integrations = s;
            return this;
        }

        public Builder gen3Domains(Gen3Domains s) {
            this.gen3Domains = s;
            return this;
        }

        public Builder amplifyUiBuilderService(AmplifyUiBuilderService s) {
            this.amplifyUiBuilderService = s;
            return this;
        }

        public Builder mwaaService(MwaaService s) {
            this.mwaaService = s;
            return this;
        }

        public Builder openSearchService(OpenSearchService s) {
            this.openSearchService = s;
            return this;
        }

        public Builder redshiftService(RedshiftService s) {
            this.redshiftService = s;
            return this;
        }

        public Builder redshift(RedshiftService s) {
            return redshiftService(s);
        }

        public Builder redshiftScheduledActionService(RedshiftScheduledActionService s) {
            this.redshiftScheduledActionService = s;
            return this;
        }

        public Builder redshiftServerlessService(RedshiftServerlessService s) {
            this.redshiftServerlessService = s;
            return this;
        }

        public Builder codeBuild(CodeBuildService v) {
            this.codeBuildService = v;
            return this;
        }

        public Builder cloudMap(CloudMapService v) {
            this.cloudMapService = v;
            return this;
        }

        public Builder eventBridgeV2(EventBridgeV2Service v) {
            this.eventBridgeV2Service = v;
            return this;
        }

        public Builder guardDuty(GuardDutyService v) {
            this.guardDutyService = v;
            return this;
        }

        public Builder bedrock(BedrockService v) {
            this.bedrockService = v;
            return this;
        }

        public Builder bedrockAgentCoreControl(BedrockAgentCoreControlService v) {
            this.bedrockAgentCoreControlService = v;
            return this;
        }

        public Builder bedrockAgentCoreMemory(BedrockAgentCoreMemoryService v) {
            this.bedrockAgentCoreMemoryService = v;
            return this;
        }

        public Builder registry(CloudFormationResourceRegistry v) {
            this.resourceRegistry = v;
            this.registryChosenByTest = true;
            return this;
        }

        public Builder dynamicReferences(CfnDynamicReferences v) {
            this.dynamicReferences = v;
            return this;
        }

        public Builder config(EmulatorConfig v) {
            this.config = v;
            return this;
        }

        /**
         * Wires {@link CfnDynamicReferences} from the services already named, the way CDI does in
         * production, so a test resolving {{@code resolve:ssm:...}} does not have to know that
         * resolution moved out of the provisioner.
         *
         * <p>Called before the registry is built, not only from {@link #build()}: RdsCfnProvisioner
         * takes it as a constructor argument, so inferring the provisioners needs it in hand.
         */
        private void ensureDynamicReferences() {
            if (dynamicReferences == null) {
                dynamicReferences = new CfnDynamicReferences(
                        CfnReadAccesses.unchecked(secretsManagerService, ssmService), objectMapper);
            }
        }

        /** The registry {@link #build()} would use: explicit if the test chose one, else inferred. */
        CloudFormationResourceRegistry buildRegistry() {
            return registryChosenByTest
                    ? resourceRegistry
                    : new CloudFormationResourceRegistry(inferredProvisioners());
        }

        /** Who may do what with a stack's resources; without one everyone may, as with IAM enforcement off. */
        Builder access(CfnResourceAccess access) {
            this.access = access;
            return this;
        }

        public CfnResourceDispatcher build() {
            if (!registryChosenByTest) {
                resourceRegistry = buildRegistry();
            }
            ensureDynamicReferences();
            return new CfnResourceDispatcher(
                    objectMapper,
                    resourceRegistry,
                    dynamicReferences,
                    config, access);
        }
    }

    /** A State Manager that evaluates nothing and deletes the associations {@code ssmService} keeps. */
    private static SsmStateManagerService stateManager(SsmService ssmService) {
        SsmStateManagerService stateManager = mock(SsmStateManagerService.class);
        doAnswer(call -> {
            ssmService.deleteAssociation(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                    call.getArgument(3));
            return null;
        }).when(stateManager).deleteAssociation(any(), any(), any(), any());
        return stateManager;
    }
}
