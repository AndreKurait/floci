package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.datasync.DataSyncService;
import io.floci.aws.services.datasync.model.DataSyncLocation;
import io.floci.aws.services.datasync.model.DataSyncLocationType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the locations of AWS DataSync: a type for each kind of storage, all with the same life. */
@ApplicationScoped
public class DataSyncLocationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String AZURE_BLOB = "AWS::DataSync::LocationAzureBlob";
    private static final String EFS = "AWS::DataSync::LocationEFS";
    private static final String FSX_LUSTRE = "AWS::DataSync::LocationFSxLustre";
    private static final String FSX_ONTAP = "AWS::DataSync::LocationFSxONTAP";
    private static final String FSX_OPEN_ZFS = "AWS::DataSync::LocationFSxOpenZFS";
    private static final String FSX_WINDOWS = "AWS::DataSync::LocationFSxWindows";
    private static final String HDFS = "AWS::DataSync::LocationHDFS";
    private static final String NFS = "AWS::DataSync::LocationNFS";
    private static final String OBJECT_STORAGE = "AWS::DataSync::LocationObjectStorage";
    private static final String S3 = "AWS::DataSync::LocationS3";
    private static final String SMB = "AWS::DataSync::LocationSMB";

    private final DataSyncService dataSync;

    @Inject
    public DataSyncLocationCfnProvisioner(DataSyncService dataSync) {
        this.dataSync = dataSync;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(AZURE_BLOB, EFS, FSX_LUSTRE, FSX_ONTAP, FSX_OPEN_ZFS, FSX_WINDOWS, HDFS, NFS, OBJECT_STORAGE, S3,
                SMB);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case AZURE_BLOB -> location(r, DataSyncLocationType.AZURE_BLOB, azureBlob(values), tags, creates, ctx);
            case EFS -> location(r, DataSyncLocationType.EFS, take(values, "EfsFilesystemArn", "Ec2Config",
                    "AccessPointArn", "FileSystemAccessRoleArn", "InTransitEncryption", "Subdirectory"),
                    tags, creates, ctx);
            case FSX_LUSTRE -> location(r, DataSyncLocationType.FSX_LUSTRE,
                    take(values, "FsxFilesystemArn", "SecurityGroupArns", "Subdirectory"), tags, creates, ctx);
            case FSX_ONTAP -> location(r, DataSyncLocationType.FSX_ONTAP, take(values, "StorageVirtualMachineArn",
                    "SecurityGroupArns", "Protocol", "Subdirectory"), tags, creates, ctx);
            case FSX_OPEN_ZFS -> location(r, DataSyncLocationType.FSX_OPEN_ZFS, take(values, "FsxFilesystemArn",
                    "SecurityGroupArns", "Protocol", "Subdirectory"), tags, creates, ctx);
            case FSX_WINDOWS -> location(r, DataSyncLocationType.FSX_WINDOWS, take(values, "FsxFilesystemArn",
                    "SecurityGroupArns", "User", "Domain", "Password", "CmkSecretConfig", "CustomSecretConfig",
                    "Subdirectory"), tags, creates, ctx);
            case HDFS -> location(r, DataSyncLocationType.HDFS, take(values, "NameNodes", "BlockSize",
                    "ReplicationFactor", "KmsKeyProviderUri", "QopConfiguration", "AuthenticationType", "SimpleUser",
                    "KerberosPrincipal", "KerberosKeytab", "KerberosKrb5Conf", "AgentArns", "CmkSecretConfig",
                    "CustomSecretConfig", "Subdirectory"), tags, creates, ctx);
            case NFS -> location(r, DataSyncLocationType.NFS,
                    take(values, "ServerHostname", "OnPremConfig", "MountOptions", "Subdirectory"), tags, creates, ctx);
            case OBJECT_STORAGE -> location(r, DataSyncLocationType.OBJECT_STORAGE, take(values, "ServerHostname",
                    "ServerPort", "ServerProtocol", "ServerCertificate", "BucketName", "AccessKey", "SecretKey",
                    "FederatedIdentity", "AgentArns", "CmkSecretConfig", "CustomSecretConfig", "Subdirectory"),
                    tags, creates, ctx);
            case S3 -> location(r, DataSyncLocationType.S3,
                    take(values, "S3BucketArn", "S3Config", "S3StorageClass", "Subdirectory"), tags, creates, ctx);
            case SMB -> location(r, DataSyncLocationType.SMB, take(values, "ServerHostname", "User", "Domain",
                    "Password", "AgentArns", "MountOptions", "AuthenticationType", "DnsIpAddresses",
                    "KerberosPrincipal", "KerberosKeytab", "KerberosKrb5Conf", "CmkSecretConfig",
                    "CustomSecretConfig", "Subdirectory"), tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + type);
        }
        settle(r, tags, digest);
    }

    /** The only type whose properties have other names than the members of its requests. */
    private static ObjectNode azureBlob(JsonNode values) {
        ObjectNode request = take(values, "AzureBlobContainerUrl", "AzureBlobAuthenticationType",
                "AzureBlobSasConfiguration", "AzureBlobType", "AzureAccessTier", "AgentArns", "FederatedIdentity",
                "CmkSecretConfig", "CustomSecretConfig", "Subdirectory");
        rename(request, "AzureBlobContainerUrl", "ContainerUrl");
        rename(request, "AzureBlobAuthenticationType", "AuthenticationType");
        rename(request, "AzureBlobSasConfiguration", "SasConfiguration");
        rename(request, "AzureBlobType", "BlobType");
        rename(request, "AzureAccessTier", "AccessTier");
        if (request.path("SasConfiguration") instanceof ObjectNode token) {
            rename(token, "AzureBlobSasToken", "Token");
        }
        return request;
    }

    private void location(StackResource r, DataSyncLocationType type, ObjectNode request, Map<String, String> tags,
                          boolean creates, ProvisionContext ctx) {
        if (creates) {
            DataSyncCfnProvisioner.addTags(request, tags);
            r.setPhysicalId(dataSync.createLocation(type, request, ctx.region()).getLocationArn());
        } else {
            request.put("LocationArn", r.getPhysicalId());
            change(r, r.getPhysicalId(), tags, ctx, () -> dataSync.updateLocation(type, request));
        }
        DataSyncLocation location = dataSync.getLocation(r.getPhysicalId());
        r.getAttributes().put("LocationArn", location.getLocationArn());
        r.getAttributes().put("LocationUri", location.getLocationUri());
        if (type == DataSyncLocationType.FSX_ONTAP) {
            r.getAttributes().put("FsxFilesystemArn", text(location.getConfiguration(), "FsxFilesystemArn"));
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return dataSync.getLocation(physicalId).getConfiguration();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        dataSync.restoreLocation(physicalId, held);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return dataSync.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        dataSync.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        dataSync.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (dataSync.exists(physicalId)) {
                dataSync.deleteLocation(physicalId);
            }
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
