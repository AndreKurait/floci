package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.Sleeper;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.Ec2InstanceBlockDevices;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.EbsKeyUser;
import io.floci.aws.services.ec2.Ec2HostNames;
import io.floci.aws.services.ec2.Ec2InstanceLaunchSettings;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs;
import io.floci.aws.services.ec2.Ec2QueryHandler;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.InstanceBlockDeviceMappingChange;
import io.floci.aws.services.ec2.Ec2UserDataDecoder;
import io.floci.aws.services.ec2.InstancePlacementRequest;
import io.floci.aws.services.ec2.LaunchAddresses;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.SsmStateManagerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * CloudFormation provisioning for {@code AWS::EC2::Instance}. It delegates to {@link Ec2Service} so
 * the instance really launches, and sets the physical id to the real instance id so Ref and exports
 * resolve to a real {@code i-} id rather than a stub.
 */
@ApplicationScoped
public class Ec2InstanceCfnProvisioner implements CfnResourceProvisioner {

    private static final String INSTANCE = "AWS::EC2::Instance";

    // Declared values of createOnly properties, recorded so a later update compares against what
    // the template declared rather than what the instance carries: an instance a stack launched
    // before PrivateIpAddress was applied holds an auto-assigned address, and the zone an
    // AvailabilityZoneId names is a name once launched. The __Floci prefix keeps them off the
    // published Fn::GetAtt attributes.
    private static final String DECLARED_PRIVATE_IP_ATTR = "__FlociDeclaredPrivateIpAddress";
    private static final String DECLARED_AZ_ATTR = "__FlociDeclaredAvailabilityZone";
    private static final String DECLARED_AZ_ID_ATTR = "__FlociDeclaredAvailabilityZoneId";
    private static final String DECLARED_IPV6_COUNT_ATTR = "__FlociDeclaredIpv6AddressCount";
    private static final String DECLARED_IPV6_ADDRESSES_ATTR = "__FlociDeclaredIpv6Addresses";
    private static final String DECLARED_PLACEMENT_GROUP_ATTR = "__FlociDeclaredPlacementGroupName";
    private static final String DECLARED_CPU_OPTIONS_ATTR = "__FlociDeclaredCpuOptions";
    private static final String DECLARED_HIBERNATION_ATTR = "__FlociDeclaredHibernationOptions";
    private static final String DECLARED_ENCLAVE_ATTR = "__FlociDeclaredEnclaveOptions";
    // Keep the resolved primary interface so removal and parameter-only changes replace it too.
    private static final String DECLARED_PRIMARY_INTERFACE_ATTR = "__FlociDeclaredPrimaryNetworkInterface";
    private static final String DECLARED_FURTHER_INTERFACES_ATTR = "__FlociDeclaredFurtherNetworkInterfaces";
    // The instance profile declared last time, the instance's own or its launch template's, so an
    // update that drops it can be told from one that never declared one (the profile may have been
    // associated outside the stack).
    private static final String DECLARED_IAM_PROFILE_ATTR = "__FlociDeclaredIamInstanceProfile";
    // The MetadataOptions members declared last time, the instance's own or its launch template's, so
    // an update can return the ones it no longer declares to their launch defaults.
    private static final String DECLARED_METADATA_OPTIONS_ATTR = "__FlociDeclaredMetadataOptions";
    // The tag keys the last deployment wrote, as Ec2Tags.recordKeys records them, so an update
    // removes only those and keeps a tag added outside the stack.
    static final String DECLARED_TAG_KEYS_ATTR = "__FlociDeclaredTagKeys";
    // The __FlociDeclared records as they stood before a replacing update, for rollbackUpdate to put
    // back with the instance it restores; ReplacementCleanup leaves __Floci attributes alone.
    private static final String PRIOR_DECLARATIONS_ATTR = "__FlociPriorDeclarations";
    // What an update that kept the instance changed it from: its region, its settings, its
    // MetadataOptions, its PrivateDnsNameOptions, its termination protection, its volumes'
    // DeleteOnTermination and its instance profile if the update changed them, and its
    // __FlociDeclared records, for rollbackUpdate to put back.
    private static final String PRIOR_IN_PLACE_ATTR = "__FlociPriorInPlaceUpdate";
    // In its settings: whether the update stopped the instance and owes it a start, and its launch time at that stop.
    private static final String RESTARTS = "restarts";
    private static final String LAUNCHED = "launchTime";
    /** In that record: the DeleteOnTermination by volume. */
    private static final String FLAGS = "flags";
    // The Volumes and SsmAssociations the stack joined the instance to, so an update separates only those.
    private static final String DECLARED_JOINS_ATTR = "__FlociDeclaredJoins";
    private static final String DECLARED_PREFIX = "__FlociDeclared";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Logger LOG = Logger.getLogger(Ec2InstanceCfnProvisioner.class);

    /** How long a delete waits for a terminated instance and an update for a stopped one, and how often they look. */
    private static final Duration SETTLE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration SETTLE_POLL = Duration.ofMillis(250);

    private final Ec2Service ec2Service;
    private final Ec2InstanceJoins joins;
    private final CfnResourceAccess access;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;

    @Inject
    public Ec2InstanceCfnProvisioner(Ec2Service ec2Service, SsmService ssmService,
                                     SsmStateManagerService stateManager, CfnResourceAccess access) {
        this(ec2Service, ssmService, stateManager, access, System::nanoTime, Thread::sleep);
    }

    /** For tests that put the wait for termination on a timeline they control. */
    Ec2InstanceCfnProvisioner(Ec2Service ec2Service, SsmService ssmService, SsmStateManagerService stateManager,
                              CfnResourceAccess access, LongSupplier nanoTime, Sleeper sleeper) {
        this.ec2Service = ec2Service;
        this.joins = new Ec2InstanceJoins(ec2Service, ssmService, stateManager, access);
        this.access = access;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INSTANCE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        List<Tag> tags = Ec2Tags.validatedTags(desiredTags);
        requireNoAdditionalInfo(ctx.isUpdate() ? ctx.written(INSTANCE, props) : props, ctx);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String imageId = ctx.resolveOptional(props, "ImageId");
        String instanceType = ctx.resolveOptional(props, "InstanceType");
        String keyName = ctx.resolveOptional(props, "KeyName");
        String ownImageId = declaredText(imageId);
        String ownKeyName = declaredText(keyName);

        // An instance may reference a LaunchTemplate for its config; fields the
        // properties don't set resolve from the template's data, as on AWS.
        JsonNode ltRef = props != null ? engine.resolveNode(props.get("LaunchTemplate")) : null;
        String ltId = ltRef != null ? JsonNodes.asText(ltRef.path("LaunchTemplateId"), null) : null;
        String ltName = ltRef != null ? JsonNodes.asText(ltRef.path("LaunchTemplateName"), null) : null;
        // Only look one up when the property actually names a template. An Fn::If that selects
        // AWS::NoValue resolves to an empty node here, which on AWS means the property is absent
        // (launch without a template), so it must not turn into an InvalidLaunchTemplateId.NotFound.
        LaunchTemplate template = null;
        LaunchTemplateData ltData = null;
        if (ltRef != null && ltRef.isObject() && (ltId != null || ltName != null)) {
            // A LaunchTemplate the stack references but that does not resolve is a real error, as on
            // AWS: let it fail the resource rather than silently launching with default config.
            template = ec2Service.launchTemplateVersion(region, ltId, ltName,
                    JsonNodes.asText(ltRef.path("Version"), null));
            ltData = template.getData();
            if (imageId == null || imageId.isBlank()) {
                imageId = ltData.getImageId();
            }
            if (instanceType == null || instanceType.isBlank()) {
                instanceType = ltData.getInstanceType();
            }
            if (keyName == null || keyName.isBlank()) {
                keyName = ltData.getKeyName();
            }
        }
        // The instance's own MetadataOptions win member by member over its template's, as
        // RunInstances merges a request over the launch template it names.
        LaunchTemplateData.MetadataOptions metadataOptions = Ec2CfnMetadataOptions.over(
                ltData != null ? ltData.getMetadataOptions() : null,
                props != null ? Ec2CfnMetadataOptions.read("MetadataOptions", props.get("MetadataOptions"),
                        Ec2CfnMetadataOptions.INSTANCE_SHAPE, engine) : null);
        LaunchTemplateData.PrivateDnsNameOptions hostNames = hostNames(props, ctx);
        ObjectNode declaredJoins = props == null ? Ec2InstanceJoins.read(null) : Ec2InstanceJoins.declared(
                engine.resolveNodeOmittingNoValue(props.get("Volumes")),
                engine.resolveNodeOmittingNoValue(props.get("SsmAssociations")));
        // Checked before anything changes: a reused instance gets its options last, after its
        // type, groups, user data, profile and tags, so a bad value found there would leave it half
        // updated.
        Ec2Service.validateMetadataOptions(metadataOptions);
        if (instanceType == null || instanceType.isBlank()) {
            instanceType = "t3.micro";
        }
        String subnetId = ctx.resolveOptional(engine.omitNoValue(props), "SubnetId");
        JsonNode primaryInterface = primaryNetworkInterface(props, engine);
        String furtherInterfaces = furtherNetworkInterfaces(props, engine);
        // What the stack has already does not stop an update that keeps the instance.
        boolean checksInterfaces = primaryInterface != null && !ctx.takesFormerValues()
                && (!ctx.isUpdate() || ctx.changes(INSTANCE, props).requiresReplacement()
                || !ctx.leaves(INSTANCE, props, "SecurityGroupIds", "SecurityGroups", "NetworkInterfaces"));
        String privateIpAddress = ctx.resolveOptional(props, "PrivateIpAddress");
        Ec2LaunchTemplateInputs.validateInstancePlacement(subnetId, declaredText(privateIpAddress), checksInterfaces);
        Boolean associatePublicIp = null;
        if (primaryInterface != null) {
            // The primary interface places the launch. Resolve it before the update check so a
            // changed interface subnet replaces the instance just as an instance-level subnet does.
            subnetId = ctx.resolveOptional(primaryInterface, "SubnetId");
            String assocRaw = ctx.resolveOptional(primaryInterface, "AssociatePublicIpAddress");
            if (assocRaw != null && !assocRaw.isBlank()) {
                associatePublicIp = Boolean.parseBoolean(assocRaw);
            }
        }
        // RunInstances merges the template into the request, where its groups are instance-level ones.
        Ec2LaunchTemplateInputs.validateInstanceGroups(declaresGroups(props, "SecurityGroupIds", engine)
                || declaresGroups(props, "SecurityGroups", engine) || ltData != null
                && ltData.getSecurityGroupIds() != null && !ltData.getSecurityGroupIds().isEmpty(), checksInterfaces);
        List<String> securityGroupIds = resolveSecurityGroupIds(props, primaryInterface, engine);
        String availabilityZone = ctx.resolveOptional(props, "AvailabilityZone");
        String availabilityZoneId = declaredText(ctx.resolveOptional(props, "AvailabilityZoneId"));
        String launchZone = zoneForLaunch(region, availabilityZone, availabilityZoneId);
        Integer ipv6AddressCount = ctx.resolveOptionalInt(props, "Ipv6AddressCount");
        List<String> ipv6Addresses = ipv6Addresses(props, engine);
        // Checked before anything changes, as RunInstances checks them.
        Ec2Service.requireIpv6Source(ipv6Addresses.isEmpty() ? null : "Ipv6Addresses", ipv6AddressCount);
        Ec2LaunchTemplateInputs.validateInstanceIpv6(!ipv6Addresses.isEmpty() || ipv6AddressCount != null,
                checksInterfaces);
        Ec2InstanceLaunchSettings declaredSettings = declaredLaunchSettings(ctx, props, engine);
        Map<String, String> declaredCreateOnly = declaredCreateOnly(privateIpAddress, availabilityZone,
                availabilityZoneId, ipv6AddressCount, ipv6Addresses, declaredSettings);
        // "You must provide base64-encoded text."
        String encodedUserData = declaredText(ctx.resolveOptional(props, "UserData"));
        String userData = Ec2UserDataDecoder.decode(encodedUserData);
        boolean ownUserData = encodedUserData != null;
        if (!ownUserData && ltData != null) {
            userData = Ec2UserDataDecoder.decodeIfMissing(ltData.getUserData(), ltData.getEncodedUserData());
            encodedUserData = ltData.getEncodedUserData();
        }
        // The property names a profile; it is resolved to the ARN here, at provision time, as the
        // RunInstances handler resolves IamInstanceProfile.Name, so an unknown name fails the resource.
        // Without it the launch template's profile applies, as RunInstances falls back to the
        // template's when the request names none.
        String iamInstanceProfileArn = resolveIamInstanceProfileArn(ctx.resolveOptional(props, "IamInstanceProfile"));
        if (iamInstanceProfileArn == null) {
            iamInstanceProfileArn = ec2Service.iamInstanceProfileArn(ltData);
        }
        // Read, and checked, before anything changes: a reused instance gets them with its other
        // mutable properties, so a bad value found later would leave it half updated.
        Boolean monitoring = ctx.resolveOptionalBoolean(props, "Monitoring");
        Boolean sourceDestCheck = ctx.resolveOptionalBoolean(props, "SourceDestCheck");
        Boolean ebsOptimized = ctx.resolveOptionalBoolean(props, "EbsOptimized");
        Boolean disableApiTermination = ctx.resolveOptionalBoolean(props, "DisableApiTermination");
        Boolean propagateTags = ctx.resolveOptionalBoolean(props, "PropagateTagsToVolumeOnCreation");
        String shutdownBehavior = shutdownBehavior(ctx.resolveOptional(props, "InstanceInitiatedShutdownBehavior"));
        String tenancy = declaredText(ctx.resolveOptional(props, "Tenancy"));
        String cpuCredits = cpuCredits(props, engine);

        // On update, keep the existing instance unless a createOnly property changed, its LaunchTemplate
        // among them, or was dropped. Where the templates do not show it, a changed ImageId, SubnetId
        // or KeyName is compared against the instance, which carries them, and a changed
        // PrivateIpAddress or AvailabilityZone against the value declared last time, see
        // DECLARED_PRIVATE_IP_ATTR. A mutable-only change (tags, and the like) reuses the instance:
        // launching unconditionally would leak the prior one every update. An image or key of the
        // launch template replaces it only where the former template is not there to compare: a
        // $Latest that moved on since is the same LaunchTemplate.
        boolean comparesTemplates = ctx.priorProperties() != null;
        Instance prior = ctx.isUpdate() ? findInstance(region, ctx.priorPhysicalId()) : null;
        if (prior != null && !ctx.changes(INSTANCE, props).requiresReplacement()
                && !createOnlyChanged(prior, comparesTemplates ? ownImageId : imageId, subnetId,
                        comparesTemplates ? ownKeyName : keyName)
                && !primaryInterfaceChanged(attributesBefore, primaryInterface, ctx)
                && !furtherInterfacesChanged(attributesBefore, furtherInterfaces, props, ctx)
                && !declaredCreateOnlyChanged(attributesBefore, declaredCreateOnly)) {
            // A reused instance still has its mutable properties reconciled to the template rather
            // than left at their prior values; re-read it so the published attributes reflect them.
            // One the update leaves is not written again: it may have been changed outside the stack since.
            LaunchTemplateData.MetadataOptions metadataOptionsToApply =
                    ctx.leaves(INSTANCE, props, "MetadataOptions") ? null
                            : Ec2CfnMetadataOptions.toApply(Ec2CfnMetadataOptions.parseDeclaredMembers(
                                    attributesBefore.get(DECLARED_METADATA_OPTIONS_ATTR)), metadataOptions);
            String profileToApply = ctx.leaves(INSTANCE, props, "IamInstanceProfile")
                    ? prior.getIamInstanceProfileArn() : iamInstanceProfileArn;
            if (profileToApply != null && !profileToApply.equals(prior.getIamInstanceProfileArn())) {
                ctx.passRoles(r, props, List.of(
                        new RoleRequest("ec2:AssociateIamInstanceProfile", profileRequest(profileToApply))));
            }
            requireProfileChange(r, prior, profileToApply, attributesBefore.get(DECLARED_IAM_PROFILE_ATTR), ctx);
            PropertyChanges.Kind userDataChange = ctx.changes(INSTANCE, props).kindOf("UserData");
            boolean rewritesUserData = !ctx.leaves(INSTANCE, props, "UserData")
                    && (ownUserData || userDataChange == PropertyChanges.Kind.DROPPED
                    || userDataChange == PropertyChanges.Kind.CHANGED)
                    && userDataDiffers(prior, userData, encodedUserData);
            boolean hostNamesChange = hostNames != null
                    && ctx.changes(INSTANCE, props).written().contains("PrivateDnsNameOptions")
                    && Ec2HostNames.changes(prior, hostNames);
            boolean hostnameTypeChange = hostNamesChange && Ec2HostNames.changesType(prior, hostNames);
            JsonNode written = ctx.written(INSTANCE, props);
            InstancePlacementRequest move = move(prior.getPlacement(), written, ctx);
            String kernelId = unlessSame(ctx.resolveOptional(written, "KernelId"), prior.getKernelId());
            String ramdiskId = unlessSame(ctx.resolveOptional(written, "RamdiskId"), prior.getRamdiskId());
            boolean restarts = (rewritesUserData || hostnameTypeChange || move != null || kernelId != null
                    || ramdiskId != null) && !isStopped(prior);
            boolean owesStart = !restarts && owesStart(r, prior);
            if (restarts) {
                requireRestart(r, prior, ctx, "ec2:StopInstances", "ec2:StartInstances");
            } else if (owesStart) {
                requireRestart(r, prior, ctx, "ec2:StartInstances");
            }
            if (move != null) {
                ctx.undoneBy(r, "ec2:ModifyInstancePlacement",
                        placementRequest(prior.getInstanceId(), placedAs(prior.getPlacement())));
            }
            ObjectNode joinsBefore = Ec2InstanceJoins.read(attributesBefore.get(DECLARED_JOINS_ATTR));
            ObjectNode joinsAfter = Ec2InstanceJoins.after(joinsBefore, declaredJoins,
                    ctx.changes(INSTANCE, props).written());
            List<Ec2InstanceJoins.Step> joining = Ec2InstanceJoins.steps(joinsBefore, joinsAfter);
            requireJoins(r, prior.getInstanceId(), joining, true, ctx);
            List<InstanceBlockDeviceMappingChange> flags = terminationFlags(r, prior, props, ctx);
            List<InstanceBlockDeviceMappingChange> flagsBefore = List.of();
            if (!flags.isEmpty()) {
                String modify = "ec2:ModifyInstanceAttribute";
                ObjectNode request = flagsRequest(prior.getInstanceId(), flags);
                ctx.requireUpdateCall(r, modify, request);
                flagsBefore = ec2Service.checkInstanceBlockDeviceMappings(region, prior.getInstanceId(), flags);
                // The request that undoes it names the same devices, and no condition key has the values it gives.
                ctx.undoneBy(r, modify, request);
            }
            LaunchTemplateData.MetadataOptions optionsBefore = prior.effectiveMetadataOptions();
            boolean metadataOptionsChange = metadataOptionsToApply != null
                    && Ec2CfnMetadataOptions.changes(optionsBefore, metadataOptionsToApply);
            if (metadataOptionsChange) {
                // The generated needs read what the template declares, not what one it drops is reset to.
                String modify = "ec2:ModifyInstanceMetadataOptions";
                ctx.requireUpdateCall(r, modify,
                        Ec2CfnMetadataOptions.request(prior.getInstanceId(), metadataOptionsToApply));
                ctx.undoneBy(r, modify,
                        Ec2CfnMetadataOptions.request(prior.getInstanceId(), optionsBefore));
            }
            Set<String> dropped = ctx.changes(INSTANCE, props).dropped();
            // What the template drops is its launch template's again, else the default.
            Boolean writtenMonitoring = ctx.resolveOptionalBoolean(written, "Monitoring");
            if (writtenMonitoring == null && dropped.contains("Monitoring") && ltData != null
                    && ltData.getMonitoring() != null) {
                writtenMonitoring = ltData.getMonitoring().getEnabled();
                if (Boolean.TRUE.equals(writtenMonitoring) && !"enabled".equals(prior.getMonitoring())) {
                    // The generated needs read the drop, which turns it off where no launch template turns it on.
                    ObjectNode monitored = MAPPER.createObjectNode();
                    monitored.putArray("InstanceIds").add(prior.getInstanceId());
                    ctx.requireUpdateCall(r, "ec2:MonitorInstances", monitored);
                    ctx.undoneBy(r, "ec2:UnmonitorInstances", monitored);
                }
            }
            Boolean writtenCheck = ctx.resolveOptionalBoolean(written, "SourceDestCheck");
            Boolean writtenEbs = ctx.resolveOptionalBoolean(written, "EbsOptimized");
            String writtenBehavior =
                    shutdownBehavior(ctx.resolveOptional(written, "InstanceInitiatedShutdownBehavior"));
            Set<String> ownedTags = Ec2Tags.ownedKeys(r, DECLARED_TAG_KEYS_ATTR, ctx);
            Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, prior.getInstanceId());
            ObjectNode tagsBefore = null;
            if (!ctx.leavesTags(r) && Ec2Tags.changesOwned(ownedTags, desiredTags, currentTags)) {
                tagsBefore = MAPPER.createObjectNode();
                Ec2Tags.snapshotOwned(tagsBefore, ownedTags, desiredTags, currentTags,
                        attributesBefore.get(DECLARED_TAG_KEYS_ATTR));
            }
            String profileBefore = prior.getIamInstanceProfileArn();
            boolean profileChange = profileChange(prior, profileToApply,
                    attributesBefore.get(DECLARED_IAM_PROFILE_ATTR)) != ProfileChange.NONE;
            Boolean declaredTermination = ctx.resolveOptionalBoolean(written, "DisableApiTermination");
            Boolean wantedTermination = declaredTermination != null ? declaredTermination
                    : dropped.contains("DisableApiTermination") ? Boolean.valueOf(ltData != null
                    && Boolean.TRUE.equals(ltData.getDisableApiTermination())) : null;
            Boolean terminationBefore = wantedTermination != null
                    && wantedTermination != prior.isDisableApiTermination() ? prior.isDisableApiTermination() : null;
            ObjectNode settings = settings(prior, move != null);
            if (owesStart) {
                oweStart(settings, prior);
            }
            CfnRollback.noteTagsAlone(settings, r, ctx);
            // Saved on every update that keeps the instance, also one that changes no EC2 setting but
            // only what is declared, so a rollback can always put the declarations back.
            r.getAttributes().put(PRIOR_IN_PLACE_ATTR, priorInPlaceUpdate(region,
                    metadataOptionsChange ? optionsBefore : null, profileChange, profileBefore, attributesBefore,
                    settings, terminationBefore,
                    hostNamesChange ? Ec2HostNames.of(prior) : null, tagsBefore, flagsBefore));
            // When a change fails, those before it are undone here: the engine then takes the resource as it
            // was before the update.
            try {
                reconcileMutableProperties(region, prior,
                        ctx.leaves(INSTANCE, props, "InstanceType") ? null : instanceType,
                        ctx.leaves(INSTANCE, props, "SecurityGroupIds", "SecurityGroups", "NetworkInterfaces")
                                ? List.of() : securityGroupIds);
                if (rewritesUserData) {
                    rewriteUserData(r, region, prior, userData, encodedUserData);
                }
                if (move != null) {
                    whileStopped(r, region, prior, () -> ec2Service.modifyInstancePlacement(region,
                            prior.getInstanceId(), move, false));
                }
                if (kernelId != null || ramdiskId != null) {
                    whileStopped(r, region, prior,
                            () -> changeKernel(region, prior.getInstanceId(), kernelId, ramdiskId));
                }
                reconcileInstanceSettings(region, prior, writtenMonitoring, writtenCheck, writtenEbs, writtenBehavior,
                        dropped);
                if (tagsBefore != null) {
                    Ec2Tags.reconcileOwned(ec2Service, region, prior.getInstanceId(),
                            MovedTags.dropped(ownedTags, desiredTags), ctx.givenTags(r, desiredTags), currentTags);
                }
                joins.make(region, prior.getInstanceId(), joining, failure -> couldNotUndo(r, failure));
                putOrRemove(r, DECLARED_JOINS_ATTR, Ec2InstanceJoins.written(joinsAfter));
                if (hostNamesChange) {
                    changeHostNames(r, region, prior, hostNames);
                }
                reconcileIamInstanceProfile(region, prior, profileToApply,
                        attributesBefore.get(DECLARED_IAM_PROFILE_ATTR));
                if (profileChange) {
                    undoneByProfileBefore(r, ctx, profileBefore, requireInstance(region, prior.getInstanceId()));
                }
                if (metadataOptionsChange) {
                    ec2Service.modifyInstanceMetadataOptions(region, prior.getInstanceId(), metadataOptionsToApply);
                }
                if (!flags.isEmpty()) {
                    ec2Service.modifyInstanceBlockDeviceMappings(region, prior.getInstanceId(), flags);
                }
                if (terminationBefore != null) {
                    ec2Service.modifyInstanceAttribute(region, prior.getInstanceId(), "disableApiTermination",
                            wantedTermination.toString());
                }
                if (owesStart) {
                    start(region, prior);
                }
            } catch (RuntimeException failure) {
                undoFailedInPlaceUpdate(r, ctx, failure);
                throw failure;
            }
            ctx.noteChange(true);
            Instance reconciled = findInstance(region, prior.getInstanceId());
            Instance current = reconciled != null ? reconciled : prior;
            r.setPhysicalId(current.getInstanceId());
            publishInstanceAttributes(r, current);
            storeDeclaredCreateOnly(r, declaredCreateOnly);
            putOrRemove(r, DECLARED_PRIMARY_INTERFACE_ATTR,
                    primaryInterface == null ? null : primaryInterface.toString());
            putOrRemove(r, DECLARED_FURTHER_INTERFACES_ATTR, furtherInterfaces);
            putOrRemove(r, DECLARED_IAM_PROFILE_ATTR, iamInstanceProfileArn);
            putOrRemove(r, DECLARED_METADATA_OPTIONS_ATTR, Ec2CfnMetadataOptions.declaredMembers(metadataOptions));
            Ec2Tags.recordKeys(r, DECLARED_TAG_KEYS_ATTR, desiredTags);
            return;
        }

        ctx.requireCreate(r, props, prior != null);
        r.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        if (ctx.isUpdate()) {
            r.getAttributes().put(PRIOR_DECLARATIONS_ATTR, declarations(attributesBefore));
        }
        // The options a template cannot set keep the defaults the shorter runInstances overloads
        // give them. A replacement that keeps its PrivateIpAddress fails with InvalidIPAddress.InUse
        // while the prior instance still holds it, as on AWS, which creates the replacement first.
        List<LaunchTemplateData.BlockDeviceMapping> mappings = blockDeviceMappings(props, engine, ltData);
        List<Tag> asked = tags.stream().filter(tag -> !SystemTags.given(tag.getKey())).toList();
        MultivaluedMap<String, String> request = Ec2CfnLaunchRequest.of(
                property -> props == null ? null : engine.resolveNodeOmittingNoValue(props.get(property)), template,
                launchZone, asked, Boolean.TRUE.equals(propagateTags));
        ctx.requireCreateRequest("ec2:RunInstances", SentRequest.form(request));
        if (declaresGroups(props, "SecurityGroups", engine)) {
            // Read here alone: a change of them replaces the instance.
            if (request.containsKey("SubnetId")) {
                throw new AwsException("InvalidParameterCombination",
                        Ec2LaunchTemplateInputs.GROUP_NAMES_AND_SUBNET, 400);
            }
            securityGroupIds = ec2Service.launchSecurityGroupIds(region, request);
        }
        String existingInterface = request.getFirst("NetworkInterface.1.NetworkInterfaceId");
        Boolean deleteInterface = ctx.resolveOptionalBoolean(primaryInterface, "DeleteOnTermination");
        LaunchAddresses addresses = LaunchAddresses.of(request);
        if (primaryInterface != null) {
            privateIpAddress = LaunchAddresses.primary(request);
        }
        List<Tag> instanceTags = tags;
        List<Tag> templateVolumeTags = List.of();
        List<Tag> templateInterfaceTags = List.of();
        boolean spot = false;
        LaunchTemplateData.CapacityReservationSpecification capacity = null;
        // What RunInstances takes from the template beside this request, its groups and its interface among it.
        LaunchTemplateData taken = ltData == null ? null : Ec2LaunchTemplateInputs.taken(ltData, request);
        if (ltData != null) {
            if (primaryInterface == null && !ltData.getNetworkInterfaces().isEmpty()) {
                requireNoneBesideInterfaces(request);
            }
            if (securityGroupIds.isEmpty()) {
                securityGroupIds = taken.getSecurityGroups().isEmpty() ? taken.getSecurityGroupIds()
                        : ec2Service.templateSecurityGroupIds(region, taken, primaryInterface != null
                                || !ltData.getNetworkInterfaces().isEmpty(), request.getFirst("SubnetId"));
            }
            LaunchTemplateData.NetworkInterface placed = taken.primaryNetworkInterface();
            if (placed != null) {
                subnetId = placed.getSubnetId();
                privateIpAddress = LaunchAddresses.primary(placed);
                associatePublicIp = placed.getAssociatePublicIpAddress();
                existingInterface = placed.getNetworkInterfaceId();
                // It has groups of its own, so the instance's would be left out of the launch.
                Ec2LaunchTemplateInputs.validateInstanceGroups(!ctx.takesFormerValues()
                        && (declaresGroups(props, "SecurityGroupIds", engine)
                        || declaresGroups(props, "SecurityGroups", engine)), declaredText(existingInterface) != null);
                deleteInterface = placed.getDeleteOnTermination();
            }
            addresses = addresses.from(ltData, placed);
            ebsOptimized = ebsOptimized != null ? ebsOptimized : taken.getEbsOptimized();
            shutdownBehavior = shutdownBehavior != null ? shutdownBehavior
                    : ltData.getInstanceInitiatedShutdownBehavior();
            if (cpuCredits == null && ltData.getCreditSpecification() != null) {
                cpuCredits = ltData.getCreditSpecification().getCpuCredits();
            }
            if (launchZone == null && ltData.getPlacement() != null) {
                launchZone = zoneForLaunch(region, ltData.getPlacement().getAvailabilityZone(),
                        declaredText(ltData.getPlacement().getAvailabilityZoneId()));
            }
            spot = ltData.getInstanceMarketOptions() != null
                    && "spot".equals(ltData.getInstanceMarketOptions().getMarketType());
            capacity = taken.getCapacityReservationSpecification();
            // Checked before the launch, as RunInstances checks them.
            instanceTags = Ec2QueryHandler.withTemplateTags(taken.getInstanceTags(), tags);
            templateVolumeTags = Ec2QueryHandler.withTemplateTags(
                    taken.tagsForResource(Ec2ResourceType.VOLUME.typeName()), List.of());
            templateInterfaceTags = Ec2QueryHandler.withTemplateTags(
                    taken.tagsForResource(Ec2ResourceType.NETWORK_INTERFACE.typeName()), List.of());
        }
        Ec2LaunchTemplateInputs.validateInterfaceDeletion(existingInterface, deleteInterface);
        // What the properties declare wins over the template's, whole setting by whole setting. Checked before
        // the launch creates anything, as RunInstances checks them.
        Ec2InstanceLaunchSettings launchSettings = Ec2InstanceLaunchSettings.ofLaunch(request,
                InstancePlacementRequest.ofLaunch(request, taken), ltData);
        ec2Service.validateInstanceLaunchSettings(region, instanceType, launchSettings);
        ctx.passRoles(r, props,
                List.of(new RoleRequest("ec2:RunInstances", profileRequest(iamInstanceProfileArn))));
        Reservation reservation;
        try (EbsKeyUser.Scope keys = Ec2VolumeCfnProvisioner.keyUser(access, region).enter()) {
            reservation = ec2Service.runInstances(region, imageId, instanceType, 1, 1, keyName,
                    securityGroupIds, subnetId, null, instanceTags, userData, iamInstanceProfileArn,
                    associatePublicIp, existingInterface, 0, launchZone, metadataOptions, cpuCredits,
                    encodedUserData, false, launchSettings.placement().hostId(), tenancy, mappings, spot,
                    privateIpAddress, capacity, deleteInterface, shutdownBehavior, addresses);
        }
        Instance instance = reservation.getInstances().get(0);
        if (!reservation.getRefusedInstanceIds().isEmpty()) {
            throw new AwsException("AccessDenied", "Instance " + instance.getInstanceId()
                    + " was terminated at launch (" + instance.getStateReasonMessage() + "): the KMS key of one of its"
                    + " volumes cannot be used, or not by who makes the stack's requests.", 403);
        }
        r.setPhysicalId(instance.getInstanceId());
        r.getAttributes().put("InstanceId", instance.getInstanceId());
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        ec2Service.tagLaunch(region, reservation, templateVolumeTags, templateInterfaceTags);
        ec2Service.applyInstanceLaunchSettings(region, instance.getInstanceId(),
                launchSettings.withoutProtection());
        if (Boolean.FALSE.equals(sourceDestCheck)) {
            // RunInstances has no such member, so it takes a request of its own.
            ctx.requireCall(r, "ec2:ModifyInstanceAttribute", JsonNodeFactory.instance.objectNode()
                    .put("InstanceId", instance.getInstanceId())
                    .set("SourceDestCheck", JsonNodeFactory.instance.objectNode().put("Value", false)));
        }
        reconcileInstanceSettings(region, instance, monitoring, sourceDestCheck, ebsOptimized, null, Set.of());
        ec2Service.awaitContainerLaunch(instance);
        if (Boolean.TRUE.equals(propagateTags) && !asked.isEmpty()) {
            tagVolumesAttachedAtLaunch(region, instance.getInstanceId(), asked);
        }
        List<Ec2InstanceJoins.Step> joining = Ec2InstanceJoins.steps(Ec2InstanceJoins.read(null), declaredJoins);
        requireJoins(r, instance.getInstanceId(), joining, false, ctx);
        if (!joining.isEmpty()) {
            // An emulated launch without a container runs from the first time somebody looks at it.
            findInstance(region, instance.getInstanceId());
        }
        joins.make(region, instance.getInstanceId(), joining, failure -> { });
        putOrRemove(r, DECLARED_JOINS_ATTR, Ec2InstanceJoins.written(declaredJoins));
        // The last changes before the rollback mark is lifted: a protected instance refuses the
        // delete a failed launch step would roll back with.
        if (Boolean.TRUE.equals(launchSettings.options().getDisableApiStop())) {
            ec2Service.modifyInstanceAttribute(region, instance.getInstanceId(), "disableApiStop", "true");
        }
        if (Boolean.TRUE.equals(launchSettings.options().getDisableApiTermination())) {
            ec2Service.modifyInstanceAttribute(region, instance.getInstanceId(), "disableApiTermination", "true");
        }
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        // Re-read once the launch settles, as CloudFormation's own stabilization does, so the
        // published State is the settled instance's rather than the pending one RunInstances returned.
        Instance launched = findInstance(region, instance.getInstanceId());
        publishInstanceAttributes(r, launched != null ? launched : instance);
        storeDeclaredCreateOnly(r, declaredCreateOnly);
        putOrRemove(r, DECLARED_PRIMARY_INTERFACE_ATTR,
                primaryInterface == null ? null : primaryInterface.toString());
        putOrRemove(r, DECLARED_FURTHER_INTERFACES_ATTR, furtherInterfaces);
        putOrRemove(r, DECLARED_IAM_PROFILE_ATTR, iamInstanceProfileArn);
        putOrRemove(r, DECLARED_METADATA_OPTIONS_ATTR, Ec2CfnMetadataOptions.declaredMembers(metadataOptions));
        Ec2Tags.recordKeys(r, DECLARED_TAG_KEYS_ATTR, desiredTags);
    }

    /**
     * PropagateTagsToVolumeOnCreation: the instance's tags go onto the volumes attached when it
     * launched, its root volume and the ones its block device mappings create. A volume attached
     * later is none of them.
     */
    private void tagVolumesAttachedAtLaunch(String region, String instanceId, List<Tag> tags) {
        List<String> volumeIds = ec2Service.instanceVolumeAttachments(region, instanceId).stream()
                .map(VolumeAttachment::getVolumeId).toList();
        if (!volumeIds.isEmpty()) {
            ec2Service.createTags(region, volumeIds, tags);
        }
    }

    /**
     * The {@code DeleteOnTermination} an update that keeps the instance gives to its volumes, compared with the
     * previous template's and not with the volumes: an update that leaves it alone takes back nothing that was set
     * outside the stack. One the template no longer sets stays as it is on its volume. After a failed update that
     * could not be undone a volume may have what that one gave it, so each one still attached gets its own again.
     */
    private List<InstanceBlockDeviceMappingChange> terminationFlags(StackResource r, Instance prior, JsonNode props,
                                                                    ProvisionContext ctx) {
        if (ctx.leaves(INSTANCE, props, Ec2InstanceBlockDevices.PROPERTY)) {
            return List.of();
        }
        Map<String, String> before;
        try {
            JsonNode given = ctx.priorProperties();
            before = Ec2InstanceBlockDevices.terminationFlags(given == null ? null : ctx.priorEngine()
                    .resolveNodeOmittingNoValue(given.path(Ec2InstanceBlockDevices.PROPERTY)));
        } catch (RuntimeException e) {
            // Without the devices of before nothing says that they changed, so the volumes keep theirs.
            LOG.warnv("The previous BlockDeviceMappings of {0} could not be read, its volumes stay as they are: {1}",
                    r.getLogicalId(), e.getMessage());
            return List.of();
        }
        if (ctx.writesAll()) {
            ec2Service.instanceVolumeAttachments(prior.getRegion(), prior.getInstanceId())
                    .forEach(volume -> before.remove(Ec2InstanceBlockDevices.device(volume.getDevice())));
        }
        List<InstanceBlockDeviceMappingChange> flags = new ArrayList<>();
        JsonNode mappings = typedDevices(props, ctx.engine());
        if (mappings != null) {
            for (JsonNode mapping : mappings) {
                JsonNode flag = mapping.path("Ebs").path("DeleteOnTermination");
                String device = Ec2InstanceBlockDevices.device(mapping.path("DeviceName"));
                if (flag.isBoolean() && !String.valueOf(flag.booleanValue()).equals(before.get(device))) {
                    flags.add(new InstanceBlockDeviceMappingChange(device, null, flag.booleanValue()));
                }
            }
        }
        return flags;
    }

    /** The ModifyInstanceAttribute request that gives {@code flags} to the volumes, by their devices. */
    private static ObjectNode flagsRequest(String instanceId, List<InstanceBlockDeviceMappingChange> flags) {
        ObjectNode request = MAPPER.createObjectNode().put("InstanceId", instanceId);
        ArrayNode mappings = request.putArray("BlockDeviceMappings");
        flags.forEach(flag -> mappings.addObject().put("DeviceName", flag.deviceName()).putObject("Ebs")
                .put("DeleteOnTermination", flag.deleteOnTermination()));
        return request;
    }

    /** The BlockDeviceMappings as the property's schema types them, or null without any. */
    private static JsonNode typedDevices(JsonNode props, CloudFormationTemplateEngine engine) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(engine);
        JsonNode mappings = types.readProperty(INSTANCE, props, "BlockDeviceMappings");
        types.finish();
        return mappings;
    }

    private static List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings(
            JsonNode props, CloudFormationTemplateEngine engine, LaunchTemplateData template) {
        JsonNode mappings = typedDevices(props, engine);
        if (mappings == null && template == null) {
            return null;
        }
        List<LaunchTemplateData.BlockDeviceMapping> devices = new ArrayList<>();
        if (mappings != null) {
            for (JsonNode mapping : mappings) {
                ObjectNode device = (ObjectNode) ApiShapeConverter.convert(mapping, ApiShapeConverter.OMIT_NULL_PROPERTIES);
                if (device.has("noDevice")) {
                    // CloudFormation uses an empty map for the empty string EC2 expects.
                    device.put("noDevice", "");
                }
                devices.add(MAPPER.treeToValue(device, LaunchTemplateData.BlockDeviceMapping.class));
            }
        }
        return Ec2LaunchTemplateInputs.uncheckedLaunchMappings(template, devices);
    }

    private Instance findInstance(String region, String instanceId) {
        List<Reservation> reservations = CfnLookups.findOrNull("EC2 instance", instanceId,
                () -> ec2Service.describeInstances(region, List.of(instanceId), null), "InvalidInstanceID.NotFound");
        if (reservations == null) {
            // The prior instance was terminated out of band; treat it as gone so the update
            // creates a fresh one instead of failing outright, the same way delete() tolerates it.
            return null;
        }
        for (Reservation reservation : reservations) {
            for (Instance instance : reservation.getInstances()) {
                if (instanceId.equals(instance.getInstanceId()) && !isTerminated(instance)) {
                    return instance;
                }
            }
        }
        return null;
    }

    // A terminated instance lingers in the store, so reusing it would point Ref at a dead instance.
    private static boolean isTerminated(Instance instance) {
        InstanceState state = instance.getState();
        String name = state == null ? null : state.getName();
        return "terminated".equals(name) || "shutting-down".equals(name);
    }

    private static boolean createOnlyChanged(Instance prior, String imageId, String subnetId, String keyName) {
        return changed(imageId, prior.getImageId())
                || changed(subnetId, prior.getSubnetId())
                || changed(keyName, prior.getKeyName());
    }

    /** A property forces replacement only when the template declares a value that differs. */
    private static boolean changed(String declared, String actual) {
        return declared != null && !declared.equals(actual);
    }

    private static JsonNode primaryNetworkInterface(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode interfaces = props != null ? engine.resolveNodeOmittingNoValue(props.get("NetworkInterfaces")) : null;
        if (interfaces == null || interfaces.isNull() || interfaces.isMissingNode()) {
            return null;
        }
        if (!interfaces.isArray()) {
            throw new AwsException("InvalidParameterValue", "NetworkInterfaces must be a list", 400);
        }
        if (interfaces.isEmpty()) {
            return null;
        }
        JsonNode primary = null;
        for (JsonNode networkInterface : interfaces) {
            CfnPropertyTypes.requireType("NetworkInterfaces", networkInterface, JsonNodeType.OBJECT);
            if (!networkInterface.hasNonNull("DeviceIndex")) {
                throw new AwsException("InvalidParameterValue",
                        "Each network interface must specify a device index", 400);
            }
            if ("0".equals(JsonNodes.asText(networkInterface.path("DeviceIndex")))) {
                if (primary != null) {
                    throw new AwsException("InvalidParameterValue",
                            "Network interfaces must have unique device indices", 400);
                }
                primary = networkInterface;
            }
        }
        if (primary == null) {
            throw new AwsException("InvalidParameterValue",
                    "Network interfaces must include a primary interface with device index 0", 400);
        }
        return primary;
    }

    /** The declared interfaces beside the primary one as JSON text, null for none. */
    private static String furtherNetworkInterfaces(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode interfaces = props != null ? engine.resolveNodeOmittingNoValue(props.get("NetworkInterfaces")) : null;
        if (interfaces == null || !interfaces.isArray()) {
            return null;
        }
        ArrayNode further = MAPPER.createArrayNode();
        interfaces.valueStream().filter(each -> !"0".equals(JsonNodes.asText(each.path("DeviceIndex"))))
                .forEach(further::add);
        return further.isEmpty() ? null : further.toString();
    }

    /** A stack created before they were launched and recorded gets them once its template changes them. */
    private static boolean furtherInterfacesChanged(Map<String, String> priorAttributes, String further,
                                                    JsonNode props, ProvisionContext ctx) {
        String previous = priorAttributes.get(DECLARED_FURTHER_INTERFACES_ATTR);
        return previous != null ? !previous.equals(further) : further != null && ctx.priorProperties() != null
                && ctx.changes(INSTANCE, props).kindOf("NetworkInterfaces") != PropertyChanges.Kind.UNCHANGED;
    }

    private static boolean primaryInterfaceChanged(Map<String, String> priorAttributes,
                                                   JsonNode primaryInterface, ProvisionContext ctx) {
        String previous = priorAttributes.get(DECLARED_PRIMARY_INTERFACE_ATTR);
        if (previous != null) {
            try {
                return !MAPPER.readTree(previous).equals(primaryInterface);
            } catch (JacksonException e) {
                throw new IllegalStateException("Cannot read the previously declared primary network interface", e);
            }
        }
        // A stack created before this declaration was recorded still exposes property presence.
        JsonNode prior = ctx.priorProperties();
        if (prior == null) {
            return false;
        }
        JsonNode interfaces = prior.get("NetworkInterfaces");
        boolean previouslyPresent = interfaces != null && !interfaces.isNull()
                && !(interfaces.isArray() && interfaces.isEmpty());
        return previouslyPresent != (primaryInterface != null);
    }

    private List<String> resolveSecurityGroupIds(JsonNode props, JsonNode primaryInterface,
                                                 CloudFormationTemplateEngine engine) {
        JsonNode groups = primaryInterface != null ? primaryInterface.get("GroupSet") : props == null ? null
                : engine.resolveNodeOmittingNoValue(props.get("SecurityGroupIds"));
        List<String> securityGroupIds = new ArrayList<>();
        if (groups != null && !groups.isNull() && !groups.isMissingNode()) {
            CfnPropertyTypes.requireType(primaryInterface == null ? "SecurityGroupIds" : "GroupSet",
                    groups, JsonNodeType.ARRAY);
            for (JsonNode sg : groups) {
                String group = engine.resolve(sg);
                if (group != null && !group.isBlank()) {
                    securityGroupIds.add(group);
                }
            }
        }
        return securityGroupIds;
    }

    /** Refuses a request that places the instance itself beside its launch template's interfaces, as RunInstances does. */
    private static void requireNoneBesideInterfaces(MultivaluedMap<String, String> request) {
        Ec2LaunchTemplateInputs.validateInstancePlacement(request.getFirst("SubnetId"),
                request.getFirst("PrivateIpAddress"), true);
        Ec2LaunchTemplateInputs.validateInstanceIpv6(
                request.keySet().stream().anyMatch(member -> member.startsWith("Ipv6Address")), true);
    }

    /** Whether the instance itself names a group. Blank entries, as of an empty list parameter, name none. */
    private static boolean declaresGroups(JsonNode props, String property, CloudFormationTemplateEngine engine) {
        JsonNode groups = props == null ? null : engine.resolveNodeOmittingNoValue(props.get(property));
        return groups != null && groups.valueStream().anyMatch(group -> !JsonNodes.asText(group).isBlank());
    }

    /**
     * Applies the mutable properties CloudFormation allows to change without replacing the instance,
     * through the same Ec2Service calls the API actions use: a changed InstanceType is resized in
     * place, a changed SecurityGroupIds set is reattached. Only a declared SecurityGroupIds is
     * reconciled, so a template that omits it does not strip what the instance already has (it may have
     * been set outside the stack). The IamInstanceProfile and then the MetadataOptions are applied after
     * it, as their "No interruption" updates allow, by the caller.
     */
    private void reconcileMutableProperties(String region, Instance prior, String instanceType,
                                            List<String> securityGroupIds) {
        if (instanceType != null && !instanceType.isBlank()
                && !instanceType.equals(prior.getInstanceType())) {
            ec2Service.modifyInstanceAttribute(region, prior.getInstanceId(), "instanceType", instanceType);
        }
        if (!securityGroupIds.isEmpty() && !sameSecurityGroups(prior, securityGroupIds)) {
            ec2Service.modifyInstanceGroups(region, prior.getInstanceId(), securityGroupIds);
        }
    }

    /**
     * Whether the instance has other user data than this. One launched while the encoded text was taken for the user
     * data itself has it as well, until the property changes: a rewrite restarts the instance.
     */
    private static boolean userDataDiffers(Instance prior, String userData, String encodedUserData) {
        return !Objects.equals(userData, prior.getUserData())
                && (encodedUserData == null || !encodedUserData.equals(prior.getUserData()));
    }

    /**
     * Brings the instance's detailed monitoring, source/destination check, EBS optimization and shutdown
     * behavior to the declared ones, through the calls MonitorInstances and ModifyInstanceAttribute make.
     * A property the template does not declare is left alone, except that one the previous template
     * declared and this one drops goes back to the default EC2 documents for it: monitoring off,
     * source/destination checking on and shutdown stopping the instance. No page names a default for
     * EbsOptimized, which depends on the instance type, so a dropped one stays.
     */
    private void reconcileInstanceSettings(String region, Instance instance, Boolean monitoring,
                                           Boolean sourceDestCheck, Boolean ebsOptimized,
                                           String shutdownBehavior, Set<String> dropped) {
        String instanceId = instance.getInstanceId();
        Boolean wantedMonitoring = monitoring != null ? monitoring : dropped.contains("Monitoring") ? Boolean.FALSE : null;
        if (wantedMonitoring != null && wantedMonitoring != "enabled".equals(instance.getMonitoring())) {
            ec2Service.setInstanceMonitoring(region, List.of(instanceId), wantedMonitoring);
        }
        Boolean wantedCheck = sourceDestCheck != null ? sourceDestCheck
                : dropped.contains("SourceDestCheck") ? Boolean.TRUE : null;
        if (wantedCheck != null && wantedCheck != instance.isSourceDestCheck()) {
            ec2Service.modifyInstanceAttribute(region, instanceId, "sourceDestCheck", wantedCheck.toString());
        }
        if (ebsOptimized != null && ebsOptimized != instance.isEbsOptimized()) {
            ec2Service.modifyInstanceAttribute(region, instanceId, "ebsOptimized", ebsOptimized.toString());
        }
        String wantedBehavior = shutdownBehavior != null ? shutdownBehavior
                : dropped.contains("InstanceInitiatedShutdownBehavior") ? "stop" : null;
        if (wantedBehavior != null && !wantedBehavior.equals(
                Objects.requireNonNullElse(instance.getInstanceInitiatedShutdownBehavior(), "stop"))) {
            ec2Service.modifyInstanceAttribute(region, instanceId, "instanceInitiatedShutdownBehavior", wantedBehavior);
        }
    }

    /** InstanceInitiatedShutdownBehavior is stop or terminate; an absent one is null, which EC2 takes as stop. */
    private static String shutdownBehavior(String declared) {
        String behavior = declaredText(declared);
        if (behavior != null && !"stop".equals(behavior) && !"terminate".equals(behavior)) {
            throw new AwsException("InvalidParameterValue", "Value (" + behavior
                    + ") for parameter instanceInitiatedShutdownBehavior is invalid. Valid values are 'stop' and 'terminate'.",
                    400);
        }
        return behavior;
    }

    private static String declaredText(String declared) {
        return declared == null || declared.isBlank() ? null : declared;
    }

    /** CreditSpecification.CPUCredits, which the launch validates, or null when the instance declares none. */
    private static String cpuCredits(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode credit = props == null ? null : engine.resolveNode(props.get("CreditSpecification"));
        if (credit == null || !credit.isObject()) {
            return null;
        }
        return declaredText(JsonNodes.asText(credit.path("CPUCredits"), null));
    }

    private static boolean isStopped(Instance instance) {
        return instance.getState() != null && "stopped".equals(instance.getState().getName());
    }

    /** Requires the requests of {@code steps}, and has the rollback ask for those that undo them ({@code undone}). */
    private static void requireJoins(StackResource r, String instanceId, List<Ec2InstanceJoins.Step> steps,
                                     boolean undone, ProvisionContext ctx) {
        for (Ec2InstanceJoins.Step step : steps) {
            ctx.requireUpdateCall(r, step.operation(), step.request(instanceId));
            if (undone) {
                ctx.undoneBy(r, step.undone().operation(), step.undone().request(instanceId));
            }
        }
    }

    /**
     * Requires the requests that stop the instance for a change and start it again, before anything changes, and
     * has the rollback ask for them.
     */
    private static void requireRestart(StackResource r, Instance prior, ProvisionContext ctx, String... operations) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("InstanceIds").add(prior.getInstanceId());
        for (String operation : operations) {
            ctx.requireUpdateCall(r, operation, request);
            ctx.undoneBy(r, operation, request);
        }
    }

    /**
     * User data can only be modified on a stopped instance, so a running one is stopped for the
     * rewrite and started again after it, as CloudFormation's "some interruptions" update does; an
     * instance that was already stopped is left stopped.
     */
    private void rewriteUserData(StackResource r, String region, Instance prior, String userData,
                                 String encodedUserData) {
        whileStopped(r, region, prior, () -> ec2Service.modifyInstanceUserData(region, prior.getInstanceId(), userData,
                encodedUserData));
    }

    /** Another hostname type is taken by a stopped instance only, the other options by a running one too. */
    private void changeHostNames(StackResource r, String region, Instance instance,
                                 LaunchTemplateData.PrivateDnsNameOptions options) {
        Runnable change = () -> ec2Service.modifyPrivateDnsNameOptions(region, instance.getInstanceId(), options,
                false);
        if (Ec2HostNames.changesType(instance, options)) {
            whileStopped(r, region, instance, change);
        } else {
            change.run();
        }
    }

    /**
     * What ModifyInstancePlacement is asked for an instance that {@code placed} has: the Tenancy, HostId and Affinity
     * the update writes, those it has already left out, or null when it has them all.
     */
    private static InstancePlacementRequest move(Placement placed, JsonNode written, ProvisionContext ctx) {
        InstancePlacementRequest has = placedAs(placed);
        String tenancy = unlessSame(ctx.resolveOptional(written, "Tenancy"), has.tenancy());
        String hostId = unlessSame(ctx.resolveOptional(written, "HostId"), has.hostId());
        String affinity = unlessSame(ctx.resolveOptional(written, "Affinity"), has.affinity());
        return tenancy == null && hostId == null && affinity == null ? null
                : new InstancePlacementRequest(tenancy, hostId, affinity, null, null, null);
    }

    private static String unlessSame(String wanted, String has) {
        String declared = declaredText(wanted);
        return declared == null || declared.equals(has) ? null : declared;
    }

    /** The request that puts an instance back where {@code placed} has it: only a host's has a host and an affinity. */
    private static InstancePlacementRequest placedAs(Placement placed) {
        String tenancy = placed == null || placed.getTenancy() == null ? "default" : placed.getTenancy();
        if (!"host".equals(tenancy)) {
            return new InstancePlacementRequest(tenancy, null, null, null, null, null);
        }
        return new InstancePlacementRequest(tenancy, placed.getHostId(),
                Objects.requireNonNullElse(placed.getAffinity(), "default"), null, null, null);
    }

    private static ObjectNode placementRequest(String instanceId, InstancePlacementRequest placement) {
        ObjectNode request = MAPPER.createObjectNode().put("InstanceId", instanceId)
                .put("Tenancy", placement.tenancy());
        if (placement.hostId() != null) {
            request.put("HostId", placement.hostId()).put("Affinity", placement.affinity());
        }
        return request;
    }

    /** Gives a stopped instance the kernel and the RAM disk that are not null. */
    private void changeKernel(String region, String instanceId, String kernelId, String ramdiskId) {
        if (kernelId != null) {
            ec2Service.modifyInstanceAttribute(region, instanceId, "kernel", kernelId);
        }
        if (ramdiskId != null) {
            ec2Service.modifyInstanceAttribute(region, instanceId, "ramdisk", ramdiskId);
        }
    }

    private void whileStopped(StackResource r, String region, Instance instance, Runnable change) {
        if (isStopped(instance)) {
            change.run();
            return;
        }
        String instanceId = instance.getInstanceId();
        ec2Service.stopInstances(region, List.of(instanceId));
        try {
            recordOwedStart(r, requireInstance(region, instanceId));
            awaitStopped(region, instanceId);
            change.run();
        } finally {
            start(region, instance);
        }
    }

    /** Each stop is recorded, as each start gives the instance another launch time. */
    private static void recordOwedStart(StackResource r, Instance stopped) {
        JsonNode record = savedInPlaceUpdate(r);
        // A record of an earlier version may hold no settings.
        if (record != null && record.path("settings") instanceof ObjectNode settings) {
            oweStart(settings, stopped);
            r.getAttributes().put(PRIOR_IN_PLACE_ATTR, record.toString());
        }
    }

    private static void oweStart(ObjectNode settings, Instance stopped) {
        settings.put(RESTARTS, true).put(LAUNCHED, String.valueOf(stopped.getLaunchTime()));
    }

    /**
     * Whether an update stopped the instance and could neither start it again nor undo that. Another launch time shows
     * that it has been started since, so a stop after it was its user's.
     */
    private static boolean owesStart(StackResource r, Instance instance) {
        JsonNode prior = savedInPlaceUpdate(r);
        if (prior == null) {
            return false;
        }
        JsonNode settings = prior.path("settings");
        return settings.path(RESTARTS).asBoolean(false) && isStopped(instance)
                // A record of an earlier version does not say when the instance was launched.
                && (!settings.has(LAUNCHED)
                || String.valueOf(instance.getLaunchTime()).equals(JsonNodes.asText(settings.path(LAUNCHED))));
    }

    private void start(String region, Instance instance) {
        ec2Service.startInstances(region, List.of(instance.getInstanceId()));
        Instance started = findInstance(region, instance.getInstanceId());
        ec2Service.awaitContainerStart(started != null ? started : instance);
    }

    /** The request that changes an instance's profile. */
    private enum ProfileChange {
        NONE, ASSOCIATE, REPLACE, DISASSOCIATE
    }

    /**
     * What gives the instance the profile {@code desiredArn}. With none desired, its profile is disassociated only
     * when {@code priorDeclaredArn} says the stack declared one last time, on the instance or its launch template.
     */
    private static ProfileChange profileChange(Instance prior, String desiredArn, String priorDeclaredArn) {
        String currentArn = prior.getIamInstanceProfileArn();
        if (desiredArn == null) {
            return priorDeclaredArn != null && currentArn != null ? ProfileChange.DISASSOCIATE : ProfileChange.NONE;
        }
        return currentArn == null ? ProfileChange.ASSOCIATE
                : desiredArn.equals(currentArn) ? ProfileChange.NONE : ProfileChange.REPLACE;
    }

    /**
     * Requires the request that {@link #reconcileIamInstanceProfile} is about to make. The generated needs hold no
     * instance for one that names it by its association, whose ID no template has.
     */
    private static void requireProfileChange(StackResource r, Instance prior, String desiredArn,
                                             String priorDeclaredArn, ProvisionContext ctx) {
        switch (profileChange(prior, desiredArn, priorDeclaredArn)) {
            case ASSOCIATE -> ctx.requireUpdateCall(r, "ec2:AssociateIamInstanceProfile",
                    profileRequest(desiredArn).put("InstanceId", prior.getInstanceId()));
            case REPLACE -> ctx.requireUpdateCall(r, "ec2:ReplaceIamInstanceProfileAssociation",
                    profileRequest(desiredArn).setAll(associationRequest(prior)));
            case DISASSOCIATE -> {
                ctx.requireUpdateCall(r, "ec2:DisassociateIamInstanceProfile", associationRequest(prior));
                ctx.undoneBy(r, "ec2:AssociateIamInstanceProfile",
                        profileRequest(prior.getIamInstanceProfileArn()).put("InstanceId", prior.getInstanceId()));
            }
            case NONE -> { }
        }
    }

    /**
     * Has the rollback ask for the request that gives the instance {@code profileBefore} again, or none when it is
     * null. It names the instance by the association that the change made, so it can be told only once that is there.
     */
    private static void undoneByProfileBefore(StackResource r, ProvisionContext ctx, String profileBefore,
                                              Instance changed) {
        if (profileBefore == null) {
            ctx.undoneBy(r, "ec2:DisassociateIamInstanceProfile", associationRequest(changed));
        } else if (changed.getIamInstanceProfileArn() != null) {
            ctx.undoneBy(r, "ec2:ReplaceIamInstanceProfileAssociation",
                    profileRequest(profileBefore).setAll(associationRequest(changed)));
        }
    }

    /** Makes the {@link #profileChange} there is. */
    private void reconcileIamInstanceProfile(String region, Instance prior, String desiredArn,
                                             String priorDeclaredArn) {
        String associationId = Ec2Service.iamInstanceProfileAssociationId(prior);
        switch (profileChange(prior, desiredArn, priorDeclaredArn)) {
            case ASSOCIATE -> ec2Service.associateIamInstanceProfile(region, prior.getInstanceId(), desiredArn);
            case REPLACE -> ec2Service.replaceIamInstanceProfileAssociation(region, associationId, desiredArn);
            case DISASSOCIATE -> ec2Service.disassociateIamInstanceProfile(region, associationId);
            case NONE -> { }
        }
    }

    private static ObjectNode associationRequest(Instance instance) {
        return MAPPER.createObjectNode().put("AssociationId", Ec2Service.iamInstanceProfileAssociationId(instance));
    }

    private static ObjectNode profileRequest(String profileArn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putObject("IamInstanceProfile").put("Arn", profileArn);
        return request;
    }

    private String resolveIamInstanceProfileArn(String nameOrArn) {
        if (nameOrArn == null || nameOrArn.isBlank()) {
            return null;
        }
        return AwsArnUtils.looksLikeArn(nameOrArn) ? nameOrArn : ec2Service.resolveIamInstanceProfileName(nameOrArn);
    }

    private static boolean sameSecurityGroups(Instance prior, List<String> desired) {
        List<GroupIdentifier> current = prior.getSecurityGroups();
        if (current == null) {
            return desired.isEmpty();
        }
        Set<String> currentIds = new HashSet<>();
        for (GroupIdentifier group : current) {
            currentIds.add(group.getGroupId());
        }
        return currentIds.equals(new HashSet<>(desired));
    }

    /**
     * Whether a createOnly property recorded as declared (PrivateIpAddress, AvailabilityZone,
     * AvailabilityZoneId, Ipv6AddressCount, Ipv6Addresses, PlacementGroupName, CpuOptions,
     * HibernationOptions, EnclaveOptions) changed since the last provision. It is
     * compared against the value declared then and recorded on the resource, not the instance's own,
     * for the reasons given at {@link #DECLARED_PRIVATE_IP_ATTR}. A property with no recorded prior
     * value is not treated as changed, so adopting this behavior does not replace instances whose
     * template did not actually change; the value is recorded from this provision on, and a later
     * change to it then forces replacement.
     */
    private static boolean declaredCreateOnlyChanged(Map<String, String> priorAttributes,
                                                     Map<String, String> declared) {
        for (Map.Entry<String, String> entry : declared.entrySet()) {
            if (recordedValueChanged(priorAttributes.get(entry.getKey()), entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean recordedValueChanged(String priorDeclared, String nowDeclared) {
        String now = (nowDeclared == null || nowDeclared.isBlank()) ? null : nowDeclared;
        return priorDeclared != null && !priorDeclared.equals(now);
    }

    private static Map<String, String> declaredCreateOnly(String privateIpAddress, String availabilityZone,
                                                          String availabilityZoneId, Integer ipv6AddressCount,
                                                          List<String> ipv6Addresses,
                                                          Ec2InstanceLaunchSettings settings) {
        Map<String, String> declared = new LinkedHashMap<>();
        declared.put(DECLARED_PRIVATE_IP_ATTR, privateIpAddress);
        declared.put(DECLARED_AZ_ATTR, availabilityZone);
        declared.put(DECLARED_AZ_ID_ATTR, availabilityZoneId);
        declared.put(DECLARED_IPV6_COUNT_ATTR, ipv6AddressCount == null ? null : ipv6AddressCount.toString());
        declared.put(DECLARED_IPV6_ADDRESSES_ATTR, ipv6Addresses.isEmpty() ? null : String.join(",", ipv6Addresses));
        declared.put(DECLARED_PLACEMENT_GROUP_ATTR, settings.placementGroupName());
        declared.put(DECLARED_CPU_OPTIONS_ATTR, settings.cpuOptions() == null ? null
                : settings.cpuOptions().getCoreCount() + "x" + settings.cpuOptions().getThreadsPerCore());
        declared.put(DECLARED_HIBERNATION_ATTR, settings.hibernationOptions() == null ? null
                : String.valueOf(settings.hibernationOptions().getConfigured()));
        declared.put(DECLARED_ENCLAVE_ATTR, settings.enclaveOptions() == null ? null
                : String.valueOf(settings.enclaveOptions().getEnabled()));
        return declared;
    }

    /**
     * PlacementGroupName, CpuOptions, HibernationOptions and EnclaveOptions as the properties declare them. An
     * option block that resolves to nothing, or none of whose members is set, is not declared.
     */
    private static Ec2InstanceLaunchSettings declaredLaunchSettings(ProvisionContext ctx, JsonNode props,
                                                                    CloudFormationTemplateEngine engine) {
        String placementGroup = declaredText(ctx.resolveOptional(props, "PlacementGroupName"));
        LaunchTemplateData.CpuOptions cpu = null;
        JsonNode cpuNode = declaredObject(props, "CpuOptions", engine);
        if (cpuNode != null) {
            Integer cores = ctx.resolveOptionalInt(cpuNode, "CoreCount");
            Integer threads = ctx.resolveOptionalInt(cpuNode, "ThreadsPerCore");
            if (cores != null || threads != null) {
                cpu = new LaunchTemplateData.CpuOptions();
                cpu.setCoreCount(cores);
                cpu.setThreadsPerCore(threads);
            }
        }
        LaunchTemplateData.HibernationOptions hibernation = null;
        JsonNode hibernationNode = declaredObject(props, "HibernationOptions", engine);
        Boolean configured = hibernationNode == null ? null
                : ctx.resolveOptionalBoolean(hibernationNode, "Configured");
        if (configured != null) {
            hibernation = new LaunchTemplateData.HibernationOptions();
            hibernation.setConfigured(configured);
        }
        LaunchTemplateData.EnclaveOptions enclave = null;
        JsonNode enclaveNode = declaredObject(props, "EnclaveOptions", engine);
        Boolean enabled = enclaveNode == null ? null : ctx.resolveOptionalBoolean(enclaveNode, "Enabled");
        if (enabled != null) {
            enclave = new LaunchTemplateData.EnclaveOptions();
            enclave.setEnabled(enabled);
        }
        return new Ec2InstanceLaunchSettings(InstancePlacementRequest.inGroup(placementGroup), cpu, hibernation,
                enclave);
    }

    /**
     * "This property is reserved for internal use. If you use it, the stack fails with this error: Bad property set:
     * [Testing this property] (Service: AmazonEC2; Status Code: 400; Error Code: InvalidParameterCombination".
     */
    private static void requireNoAdditionalInfo(JsonNode props, ProvisionContext ctx) {
        String additionalInfo = declaredText(ctx.resolveOptional(props, "AdditionalInfo"));
        if (additionalInfo != null) {
            throw new AwsException("InvalidParameterCombination", "Bad property set: [" + additionalInfo + "]", 400);
        }
    }

    private static LaunchTemplateData.PrivateDnsNameOptions hostNames(JsonNode props, ProvisionContext ctx) {
        JsonNode options = declaredObject(props, "PrivateDnsNameOptions", ctx.engine());
        return options == null ? null : Ec2HostNames.declared("PrivateDnsNameOptions",
                declaredText(ctx.resolveOptional(options, "HostnameType")),
                ctx.resolveOptionalBoolean(options, "EnableResourceNameDnsARecord"),
                ctx.resolveOptionalBoolean(options, "EnableResourceNameDnsAAAARecord"));
    }

    private static JsonNode declaredObject(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode node = engine.resolveNodeOmittingNoValue(props.get(name));
        return node != null && node.isObject() ? node : null;
    }

    private static void storeDeclaredCreateOnly(StackResource r, Map<String, String> declared) {
        declared.forEach((key, value) -> putOrRemove(r, key, value));
    }

    /**
     * The zone a launch is placed in: AvailabilityZone, or the zone AvailabilityZoneId names, as the
     * RunInstances placement is read. Both together are refused, and an id the region does not publish.
     */
    private static String zoneForLaunch(String region, String availabilityZone, String availabilityZoneId) {
        String zone = declaredText(availabilityZone);
        if (availabilityZoneId == null) {
            return zone;
        }
        if (zone != null) {
            throw new AwsException("InvalidParameterCombination",
                    "You cannot specify both AvailabilityZone and AvailabilityZoneId", 400);
        }
        return Ec2Service.zoneNameForZoneId(region, availabilityZoneId);
    }

    private static List<String> ipv6Addresses(JsonNode props, CloudFormationTemplateEngine engine) {
        List<String> addresses = new ArrayList<>();
        JsonNode declared = props == null ? null : engine.resolveNodeOmittingNoValue(props.get("Ipv6Addresses"));
        if (declared != null && declared.isArray()) {
            for (JsonNode item : declared) {
                String address = item.has("Ipv6Address") ? declaredText(engine.resolve(item.get("Ipv6Address"))) : null;
                if (address != null) {
                    addresses.add(address);
                }
            }
        }
        return addresses;
    }

    private static void putOrRemove(StackResource r, String key, String value) {
        if (value != null && !value.isBlank()) {
            r.getAttributes().put(key, value);
        } else {
            r.getAttributes().remove(key);
        }
    }

    private void publishInstanceAttributes(StackResource r, Instance instance) {
        // Each attribute is written when present and removed when absent, so a replacement never
        // inherits the prior instance's value: on update the resource still carries the old
        // attributes, so a new instance that lacks a PublicIp must not keep the old one. The put
        // calls stay literal so CfnSchemaCoverageTest still sees these attributes as published.
        r.getAttributes().put("InstanceId", instance.getInstanceId());
        String availabilityZone = instance.getPlacement() != null
                ? instance.getPlacement().getAvailabilityZone() : null;
        if (instance.getPrivateIpAddress() != null) {
            r.getAttributes().put("PrivateIp", instance.getPrivateIpAddress());
        } else {
            r.getAttributes().remove("PrivateIp");
        }
        if (instance.getPublicIpAddress() != null) {
            r.getAttributes().put("PublicIp", instance.getPublicIpAddress());
        } else {
            r.getAttributes().remove("PublicIp");
        }
        if (instance.getPrivateDnsName() != null) {
            r.getAttributes().put("PrivateDnsName", instance.getPrivateDnsName());
        } else {
            r.getAttributes().remove("PrivateDnsName");
        }
        if (instance.getPublicDnsName() != null) {
            r.getAttributes().put("PublicDnsName", instance.getPublicDnsName());
        } else {
            r.getAttributes().remove("PublicDnsName");
        }
        if (availabilityZone != null) {
            r.getAttributes().put("AvailabilityZone", availabilityZone);
        } else {
            r.getAttributes().remove("AvailabilityZone");
        }
        if (instance.getVpcId() != null) {
            r.getAttributes().put("VpcId", instance.getVpcId());
        } else {
            r.getAttributes().remove("VpcId");
        }
        // The schema's State is a nested object, so Fn::GetAtt exposes its members in dotted form
        // (State.Code, State.Name), the same shape as an RDS Endpoint; there is no bare State.
        InstanceState state = instance.getState();
        if (state != null && state.getName() != null) {
            r.getAttributes().put("State.Code", String.valueOf(state.getCode()));
            r.getAttributes().put("State.Name", state.getName());
        } else {
            r.getAttributes().remove("State.Code");
            r.getAttributes().remove("State.Name");
        }
    }

    /** Reconciles the instance tags to the template when the instance is kept in place. */
    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, PRIOR_IN_PLACE_ATTR, before -> {
            Instance instance = requireInstance(CfnRollback.snapshotText(before, "region"), resource.getPhysicalId());
            if (before.path("settings") instanceof ObjectNode settings) {
                settings.setAll(settings(instance, settings.has("placement")));
            }
            if (before.has("options")) {
                before.set("options", options(instance.effectiveMetadataOptions()));
            }
            if (before.has("hostNames")) {
                before.set("hostNames", MAPPER.valueToTree(Ec2HostNames.of(instance)));
            }
            if (before.path(FLAGS) instanceof ObjectNode flags) {
                // A volume detached since then has none.
                ObjectNode now = MAPPER.createObjectNode();
                ec2Service.instanceVolumeAttachments(instance.getRegion(), instance.getInstanceId()).stream()
                        .filter(attachment -> flags.has(attachment.getVolumeId())).forEach(attachment ->
                                now.put(attachment.getVolumeId(), attachment.isDeleteOnTermination()));
                before.set(FLAGS, now);
            }
            return before;
        });
    }

    /**
     * Undoes a replacement through the cleanup record, and puts back the {@code __FlociDeclared}
     * records of the instance it restores, so a retried update compares against what that instance
     * was declared with. The cleanup names the prior instance again before it deletes the
     * replacement, so when that delete throws the records go back too: a rollback that then skips
     * this resource, or is forced, never calls here again.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String physicalIdBefore = resource.getPhysicalId();
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource, this::delete);
        } catch (RuntimeException e) {
            if (!Objects.equals(physicalIdBefore, resource.getPhysicalId())) {
                try {
                    restoreSavedDeclarations(resource);
                } catch (RuntimeException restoreFailure) {
                    e.addSuppressed(restoreFailure);
                }
            }
            throw e;
        }
        if (replaced) {
            restoreSavedDeclarations(resource);
            resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        }
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        return replaced || restoreInPlaceUpdate(resource);
    }

    private void undoFailedInPlaceUpdate(StackResource resource, ProvisionContext ctx, RuntimeException failure) {
        if (!ctx.mayUndo(resource)) {
            return;
        }
        try {
            restoreInPlaceUpdate(resource);
        } catch (RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            couldNotUndo(resource, restoreFailure);
        }
    }

    private static void couldNotUndo(StackResource resource, RuntimeException failure) {
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                "Could not undo the failed update of " + resource.getPhysicalId() + ": " + failure.getMessage());
    }

    /** An undo that did not complete is tried again by the next rollback, or its start by the next update. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, PRIOR_IN_PLACE_ATTR);
    }

    private static JsonNode savedInPlaceUpdate(StackResource resource) {
        String saved = resource.getAttributes().get(PRIOR_IN_PLACE_ATTR);
        if (saved == null) {
            return null;
        }
        try {
            return MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved in-place update of " + resource.getLogicalId(), e);
        }
    }

    /**
     * Undoes an update that kept the instance: puts back its settings, the MetadataOptions, the
     * PrivateDnsNameOptions, the termination protection, the volumes' DeleteOnTermination, the instance
     * profile and the tags, if it changed them, and the instance's {@code __FlociDeclared} records, so a stack
     * rollback leaves neither settings nor declarations the stack no longer has.
     */
    private boolean restoreInPlaceUpdate(StackResource resource) {
        JsonNode prior = savedInPlaceUpdate(resource);
        if (prior == null) {
            return false;
        }
        String region = JsonNodes.asText(prior.path("region"));
        JsonNode hostNames = prior.path("hostNames");
        if (hostNames.isObject()) {
            restoreHostNames(resource, region,
                    MAPPER.treeToValue(hostNames, LaunchTemplateData.PrivateDnsNameOptions.class));
        }
        JsonNode profile = prior.path("profile");
        if (profile.isObject()) {
            restoreIamInstanceProfile(region, resource.getPhysicalId(),
                    profile.path("arn").isString() ? JsonNodes.asText(profile.path("arn")) : null);
        }
        JsonNode options = prior.path("options");
        if (options.isObject()) {
            LaunchTemplateData.MetadataOptions restored = new LaunchTemplateData.MetadataOptions();
            restored.setHttpTokens(JsonNodes.asText(options.path("HttpTokens"), null));
            restored.setHttpEndpoint(JsonNodes.asText(options.path("HttpEndpoint"), null));
            restored.setHttpProtocolIpv6(JsonNodes.asText(options.path("HttpProtocolIpv6"), null));
            restored.setInstanceMetadataTags(JsonNodes.asText(options.path("InstanceMetadataTags"), null));
            if (options.path("HttpPutResponseHopLimit").isInt()) {
                restored.setHttpPutResponseHopLimit(JsonNodes.intValue(options.path("HttpPutResponseHopLimit")));
            }
            ec2Service.modifyInstanceMetadataOptions(region, resource.getPhysicalId(), restored);
        }
        restoreTerminationFlags(region, resource.getPhysicalId(), prior.path(FLAGS));
        JsonNode termination = prior.path("disableApiTermination");
        if (termination.isBoolean()) {
            ec2Service.modifyInstanceAttribute(region, resource.getPhysicalId(), "disableApiTermination",
                    String.valueOf(JsonNodes.asBoolean(termination, false)));
        }
        JsonNode tags = prior.path("tags");
        if (tags.isObject()) {
            Ec2Tags.restoreOwned(ec2Service, region, resource.getPhysicalId(), resource, DECLARED_TAG_KEYS_ATTR, tags);
        }
        // A record of an earlier version holds no settings, and says whether the update changed any.
        boolean settingsHeld = prior.has("settings");
        if (settingsHeld) {
            if (!CfnRollback.takeTagsAlone(prior.path("settings"))) {
                restoreSettings(resource, region, prior.path("settings"));
            }
            Instance restored = requireInstance(region, resource.getPhysicalId());
            if (owesStart(resource, restored)) {
                start(region, restored);
            }
        }
        joins.make(region, resource.getPhysicalId(), Ec2InstanceJoins.steps(
                Ec2InstanceJoins.read(resource.getAttributes().get(DECLARED_JOINS_ATTR)),
                Ec2InstanceJoins.read(JsonNodes.asText(prior.path("declarations").path(DECLARED_JOINS_ATTR), null))),
                failure -> { });
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(DECLARED_PREFIX));
        prior.path("declarations").properties().iterator()
                .forEachRemaining(e -> resource.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        publishInstanceAttributes(resource, requireInstance(region, resource.getPhysicalId()));
        return settingsHeld || !JsonNodes.asBoolean(prior.path("otherChanges"), true);
    }

    /** Gives each volume back the DeleteOnTermination it had. One detached since then has none to give back. */
    private void restoreTerminationFlags(String region, String instanceId, JsonNode flags) {
        for (Map.Entry<String, JsonNode> flag : flags.properties()) {
            InstanceBlockDeviceMappingChange former = new InstanceBlockDeviceMappingChange(null, flag.getKey(),
                    JsonNodes.asBoolean(flag.getValue(), true));
            try {
                ec2Service.modifyInstanceBlockDeviceMappings(region, instanceId, List.of(former));
            } catch (AwsException e) {
                if (!"InvalidParameterValue".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("Volume {0} is no longer attached to {1}", flag.getKey(), instanceId);
            }
        }
    }

    /** What {@link #restoreSettings} puts back, where the instance is placed only if the update moves it. */
    private static ObjectNode settings(Instance instance, boolean moves) {
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("instanceType", instance.getInstanceType());
        ArrayNode groups = settings.putArray("groups");
        if (instance.getSecurityGroups() != null) {
            instance.getSecurityGroups().forEach(group -> groups.add(group.getGroupId()));
        }
        settings.put("userData", instance.getUserData());
        settings.put("encodedUserData", instance.getEncodedUserData());
        settings.put("monitoring", "enabled".equals(instance.getMonitoring()));
        settings.put("sourceDestCheck", instance.isSourceDestCheck());
        settings.put("ebsOptimized", instance.isEbsOptimized());
        settings.put("shutdownBehavior",
                Objects.requireNonNullElse(instance.getInstanceInitiatedShutdownBehavior(), "stop"));
        settings.put("kernelId", instance.getKernelId());
        settings.put("ramdiskId", instance.getRamdiskId());
        if (moves) {
            InstancePlacementRequest placed = placedAs(instance.getPlacement());
            settings.putObject("placement").put("tenancy", placed.tenancy()).put("hostId", placed.hostId())
                    .put("affinity", placed.affinity());
        }
        return settings;
    }

    private void restoreSettings(StackResource resource, String region, JsonNode settings) {
        String instanceId = resource.getPhysicalId();
        Instance current = requireInstance(region, instanceId);
        reconcileMutableProperties(region, current, JsonNodes.asText(settings.path("instanceType"), null),
                settings.path("groups").valueStream().map(JsonNodes::asText).toList());
        String userData = JsonNodes.asText(settings.path("userData"), null);
        String encodedUserData = JsonNodes.asText(settings.path("encodedUserData"), null);
        if (!Objects.equals(userData, current.getUserData())
                || !Objects.equals(encodedUserData, current.getEncodedUserData())) {
            rewriteUserData(resource, region, current, userData, encodedUserData);
        }
        JsonNode placement = settings.path("placement");
        if (placement.isObject()) {
            InstancePlacementRequest before = new InstancePlacementRequest(
                    JsonNodes.asText(placement.path("tenancy")), JsonNodes.asText(placement.path("hostId"), null),
                    JsonNodes.asText(placement.path("affinity"), null), null, null, null);
            if (!before.equals(placedAs(current.getPlacement()))) {
                whileStopped(resource, region, current,
                        () -> ec2Service.modifyInstancePlacement(region, instanceId, before, false));
            }
        }
        String kernelId = JsonNodes.asText(settings.path("kernelId"), null);
        String ramdiskId = JsonNodes.asText(settings.path("ramdiskId"), null);
        // A record written before instances had them says nothing of either.
        if (settings.has("kernelId") && (!Objects.equals(kernelId, current.getKernelId())
                || !Objects.equals(ramdiskId, current.getRamdiskId()))) {
            whileStopped(resource, region, current, () -> {
                ec2Service.modifyInstanceAttribute(region, instanceId, "kernel", kernelId);
                ec2Service.modifyInstanceAttribute(region, instanceId, "ramdisk", ramdiskId);
            });
        }
        reconcileInstanceSettings(region, current, settings.path("monitoring").asBoolean(),
                settings.path("sourceDestCheck").asBoolean(), settings.path("ebsOptimized").asBoolean(),
                JsonNodes.asText(settings.path("shutdownBehavior")), Set.of());
    }

    /**
     * Gives the instance back the profile {@code arnBefore}, or none when it is null. An instance gone
     * since the update fails the rollback rather than reporting a profile it could not put back.
     */
    private void restoreIamInstanceProfile(String region, String instanceId, String arnBefore) {
        Instance current = requireInstance(region, instanceId);
        // The current profile counts as declared, so it is disassociated when there was none before.
        reconcileIamInstanceProfile(region, current, arnBefore, current.getIamInstanceProfileArn());
    }

    private void restoreHostNames(StackResource resource, String region,
                                  LaunchTemplateData.PrivateDnsNameOptions before) {
        Instance current = requireInstance(region, resource.getPhysicalId());
        if (Ec2HostNames.changes(current, before)) {
            changeHostNames(resource, region, current, before);
        }
    }

    private Instance requireInstance(String region, String instanceId) {
        Instance current = findInstance(region, instanceId);
        if (current == null) {
            throw new AwsException("InvalidInstanceID.NotFound", "The instance ID '" + instanceId + "' does not exist",
                    400);
        }
        return current;
    }

    /**
     * What {@link #restoreInPlaceUpdate} needs, as a JSON object: {@code settings} is what
     * {@link #settings} took, {@code options} the instance's
     * MetadataOptions before the update, or null when the update left them as they were, and
     * {@code profile} holds the instance profile ARN before the update, null for none, only when the
     * update changed it, and {@code disableApiTermination} the attribute and {@code hostNames} the
     * PrivateDnsNameOptions before the update, only when the update changed them, as {@code tags} is
     * what {@link Ec2Tags#snapshotOwned} took of its tags.
     */
    private static String priorInPlaceUpdate(String region, LaunchTemplateData.MetadataOptions options,
                                             boolean profileChanged, String profileBefore,
                                             Map<String, String> attributesBefore, ObjectNode settings,
                                             Boolean terminationBefore,
                                             LaunchTemplateData.PrivateDnsNameOptions hostNamesBefore,
                                             ObjectNode tagsBefore,
                                             List<InstanceBlockDeviceMappingChange> flagsBefore) {
        ObjectNode saved = MAPPER.createObjectNode();
        saved.put("region", region);
        saved.set("settings", settings);
        if (options != null) {
            saved.set("options", options(options));
        }
        if (profileChanged) {
            saved.putObject("profile").put("arn", profileBefore);
        }
        if (terminationBefore != null) {
            saved.put("disableApiTermination", terminationBefore);
        }
        if (hostNamesBefore != null) {
            saved.set("hostNames", MAPPER.valueToTree(hostNamesBefore));
        }
        if (tagsBefore != null) {
            saved.set("tags", tagsBefore);
        }
        if (!flagsBefore.isEmpty()) {
            ObjectNode flags = saved.putObject(FLAGS);
            flagsBefore.forEach(flag -> flags.put(flag.volumeId(), flag.deleteOnTermination()));
        }
        ObjectNode declared = saved.putObject("declarations");
        attributesBefore.forEach((key, value) -> {
            if (key.startsWith(DECLARED_PREFIX) && value != null) {
                declared.put(key, value);
            }
        });
        return saved.toString();
    }

    private static ObjectNode options(LaunchTemplateData.MetadataOptions options) {
        return MAPPER.createObjectNode().put("HttpTokens", options.getHttpTokens())
                .put("HttpPutResponseHopLimit", options.getHttpPutResponseHopLimit())
                .put("HttpEndpoint", options.getHttpEndpoint())
                .put("HttpProtocolIpv6", options.getHttpProtocolIpv6())
                .put("InstanceMetadataTags", options.getInstanceMetadataTags());
    }

    /** The {@code __FlociDeclared} attributes of {@code attributes}, as a JSON object. */
    private static String declarations(Map<String, String> attributes) {
        ObjectNode declared = MAPPER.createObjectNode();
        attributes.forEach((key, value) -> {
            if (key.startsWith(DECLARED_PREFIX) && value != null) {
                declared.put(key, value);
            }
        });
        return declared.toString();
    }

    /** Puts back the records {@link #declarations} saved, if any, and drops the saved copy. */
    private static void restoreSavedDeclarations(StackResource resource) {
        String saved = resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        if (saved == null) {
            return;
        }
        JsonNode prior;
        try {
            prior = MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved declarations of " + resource.getLogicalId(), e);
        }
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(DECLARED_PREFIX));
        prior.properties().iterator().forEachRemaining(e -> resource.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
    }

    /**
     * Terminates the instance and waits until EC2 reports it {@code terminated} (or gone). With
     * real containers the instance sits in {@code shutting-down} until the container manager's
     * executor finishes, and a subnet or VPC delete that follows in the same stack delete refuses
     * a resident that is still shutting down. In mock mode the terminate is synchronous, so the
     * first describe already sees {@code terminated}.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // Tolerate an instance already terminated out of band, so DeleteStack does not fail on it.
        // An instance with termination protection set is refused, as on AWS: the stack update that
        // clears DisableApiTermination comes first.
        CfnDeletes.safeDelete("EC2 instance", physicalId,
                () -> {
                    ec2Service.requireTerminationAllowed(region, List.of(physicalId));
                    ec2Service.terminateInstances(region, List.of(physicalId));
                },
                "InvalidInstanceID.NotFound");
        awaitTerminated(region, physicalId);
    }

    private void awaitTerminated(String region, String instanceId) {
        awaitSettled(instanceId, "terminated", () -> isTerminatedOrGone(region, instanceId));
    }

    /** A container takes its time to stop, and the instance is {@code stopping} until then. */
    private void awaitStopped(String region, String instanceId) {
        awaitSettled(instanceId, "stopped", () -> isStopped(requireInstance(region, instanceId)));
    }

    private void awaitSettled(String instanceId, String state, BooleanSupplier settled) {
        long started = nanoTime.getAsLong();
        while (!settled.getAsBoolean()) {
            if (nanoTime.getAsLong() - started >= SETTLE_TIMEOUT.toNanos()) {
                throw new AwsException("ValidationError", "Instance " + instanceId
                        + " did not reach " + state + " within " + SETTLE_TIMEOUT.toSeconds() + "s", 400);
            }
            try {
                sleeper.sleep(SETTLE_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("ValidationError",
                        "Interrupted while waiting for instance " + instanceId + " to reach " + state, 400);
            }
        }
    }

    private boolean isTerminatedOrGone(String region, String instanceId) {
        List<Reservation> reservations = CfnLookups.findOrNull("EC2 instance", instanceId,
                () -> ec2Service.describeInstances(region, List.of(instanceId), null), "InvalidInstanceID.NotFound");
        if (reservations == null) {
            return true;
        }
        for (Reservation reservation : reservations) {
            for (Instance instance : reservation.getInstances()) {
                if (instanceId.equals(instance.getInstanceId())) {
                    InstanceState state = instance.getState();
                    return state != null && "terminated".equals(state.getName());
                }
            }
        }
        return true;
    }
}
