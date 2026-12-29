package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.transfer.TransferResourceType;
import io.floci.aws.services.transfer.TransferService;
import io.floci.aws.services.transfer.model.HomeDirectoryMapping;
import io.floci.aws.services.transfer.model.PosixProfile;
import io.floci.aws.services.transfer.model.Server;
import io.floci.aws.services.transfer.model.ServerSettings;
import io.floci.aws.services.transfer.model.SshPublicKey;
import io.floci.aws.services.transfer.model.User;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** CloudFormation lifecycle for Transfer Family servers and users. */
@ApplicationScoped
public class TransferCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Transfer::Server";
    private static final String USER_TYPE = "AWS::Transfer::User";
    private static final Set<String> USER_SUPPORTED_PROPERTIES = Set.of("ServerId", "UserName", "Role",
            "HomeDirectory", "HomeDirectoryType", "HomeDirectoryMappings", "SshPublicKeys", "Tags", "Policy",
            "PosixProfile");
    /**
     * "If you create a Transfer Family server using CloudFormation and accept the default security policy, the server is
     * assigned TransferSecurityPolicy-2018-11"
     * (https://docs.aws.amazon.com/transfer/latest/userguide/security-policies.html).
     */
    private static final String SECURITY_POLICY_DEFAULT = "TransferSecurityPolicy-2018-11";
    private static final Set<String> SUPPORTED_PROPERTIES = Set.of("Domain", "Protocols", "EndpointType",
            "EndpointDetails", "IdentityProviderType", "IdentityProviderDetails", "LoggingRole",
            "SecurityPolicyName", "Tags", "Certificate", "IpAddressType", "PostAuthenticationLoginBanner",
            "PreAuthenticationLoginBanner", "ProtocolDetails", "S3StorageOptions", "StructuredLogDestinations",
            "WorkflowDetails");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String UPDATE_SNAPSHOT = "__FlociTransferServerUpdateSnapshot";
    private static final String TEMPLATE_TAG_KEYS = "__FlociTransferServerTemplateTagKeys";
    private static final String USER_UPDATE_SNAPSHOT = "__FlociTransferUserUpdateSnapshot";
    private static final String UPDATE_SERVER = "transfer:UpdateServer";
    private static final String IMPORT_KEY = "transfer:ImportSshPublicKey";
    private static final String DELETE_KEY = "transfer:DeleteSshPublicKey";
    static final String TEMPLATE_SSH_KEYS = "__FlociTransferUserTemplateSshKeys";

    private final TransferService transferService;

    @Inject
    public TransferCfnProvisioner(TransferService transferService) {
        this.transferService = transferService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE, USER_TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (USER_TYPE.equals(resource.getResourceType())) {
            provisionUser(resource, props, ctx);
            return;
        }
        resource.getAttributes().remove(UPDATE_SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(resource);
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        validateProperties(TYPE, SUPPORTED_PROPERTIES, props);
        String domain = ctx.resolveOrDefault(props, "Domain", "S3");
        JsonNode protocolNode = props != null ? props.get("Protocols") : null;
        JsonNode resolvedProtocols = protocolNode != null ? ctx.engine().resolveNode(protocolNode) : null;
        boolean protocolsOmitted = resolvedProtocols == null || resolvedProtocols.isNull()
                || (resolvedProtocols.isString() && JsonNodes.asText(resolvedProtocols).isBlank());
        List<String> protocols = protocolsOmitted ? List.of("SFTP") : ctx.resolveStringList(props, "Protocols");
        if (protocols.isEmpty()) {
            throw new AwsException("ValidationError", "AWS::Transfer::Server Protocols must not be empty", 400);
        }
        String endpointType = ctx.resolveOrDefault(props, "EndpointType", "PUBLIC");
        Map<String, Object> endpointDetails = resolvedMap(props, "EndpointDetails", ctx,
                new TypeReference<Map<String, Object>>() {});
        String identityProviderType = ctx.resolveOrDefault(props, "IdentityProviderType", "SERVICE_MANAGED");
        Map<String, String> identityProviderDetails = resolvedMap(props, "IdentityProviderDetails", ctx,
                new TypeReference<Map<String, String>>() {});
        String loggingRole = ctx.resolveOptional(props, "LoggingRole");
        if (loggingRole != null && loggingRole.isBlank()) {
            loggingRole = null;
        }
        String givenSecurityPolicy = ctx.resolveOptional(props, "SecurityPolicyName");
        boolean givesSecurityPolicy = givenSecurityPolicy != null && !givenSecurityPolicy.isBlank();
        String securityPolicyName = givesSecurityPolicy ? givenSecurityPolicy : SECURITY_POLICY_DEFAULT;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        JsonNode resolvedProps = props != null ? ctx.engine().resolveNode(props) : MAPPER.createObjectNode();
        ServerSettings settings = ServerSettings.of(resolvedProps);
        ServerSettings.requireServed(domain, protocols, endpointType);

        Server server;
        Server existing = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                ? transferService.getServer(serverId(ctx.priorPhysicalId())) : null;
        boolean inPlace = existing != null && domain.equals(existing.getDomain());
        if (inPlace) {
            Map<String, String> previousTags = transferService.listTagsForResource(existing.getArn());
            String previousTemplateTagKeys = resource.getAttributes().get(TEMPLATE_TAG_KEYS);
            ConfigurationSnapshot previous = new ConfigurationSnapshot(existing.getServerId(),
                    existing.getProtocols(), existing.getEndpointType(), existing.getEndpointDetails(),
                    existing.getIdentityProviderType(), existing.getIdentityProviderDetails(),
                    existing.getLoggingRole(),
                    existing.getSecurityPolicyName(), previousTags, new ArrayList<>(tags.keySet()),
                    previousTemplateTagKeys, transferService.vpcEndpointSecurityGroups(existing.getServerId()),
                    existing.getSettings());
            // AWS's handler sends neither for a template that no longer has it, so the server keeps it.
            if (!givesSecurityPolicy && existing.getSecurityPolicyName() != null) {
                securityPolicyName = existing.getSecurityPolicyName();
            }
            if (identityProviderDetails == null && identityProviderType.equals(existing.getIdentityProviderType())) {
                identityProviderDetails = existing.getIdentityProviderDetails();
            }
            if (!ctx.changesTagsAlone(resource)) {
                boolean keepsPolicy = securityPolicyName.equals(existing.getSecurityPolicyName());
                ctx.requireUpdateCall(resource, UPDATE_SERVER, update(existing, protocols, endpointType,
                        givesSecurityPolicy ? securityPolicyName : null));
                ctx.undoneBy(resource, UPDATE_SERVER, update(existing, existing.getProtocols(),
                        existing.getEndpointType(), keepsPolicy && !givesSecurityPolicy ? null
                                : existing.getSecurityPolicyName()));
            }
            ObjectNode snapshot = MAPPER.valueToTree(previous);
            CfnRollback.noteTagsAlone(snapshot, resource, ctx);
            resource.getAttributes().put(UPDATE_SNAPSHOT, snapshot.toString());
            try {
                server = ctx.changesTagsAlone(resource) ? existing
                        : transferService.replaceServerConfiguration(existing.getServerId(), protocols, endpointType,
                                endpointDetails, identityProviderType, identityProviderDetails, loggingRole,
                                securityPolicyName, existing.getSettings().updatedByTemplate(settings));
                if (!ctx.leavesTags(resource)) {
                    reconcileTags(server.getArn(), MovedTags.dropped(managedTagKeys(previousTemplateTagKeys), tags),
                            ctx.givenTags(resource, tags));
                }
            } catch (RuntimeException failure) {
                if (!ctx.mayUndo(resource)) {
                    throw failure;
                }
                try {
                    rollbackUpdate(resource);
                    resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                } catch (RuntimeException restoreFailure) {
                    resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not restore Transfer server " + existing.getServerId() + ": "
                                    + restoreFailure.getMessage());
                    failure.addSuppressed(restoreFailure);
                }
                throw failure;
            }
        } else {
            ctx.requireCreate(resource, props, existing != null);
            ctx.requireCreateAs(resource, asCreated(resolvedProps, protocols, endpointType, securityPolicyName));
            server = transferService.createServer(ctx.region(), domain, protocols, endpointType, endpointDetails,
                    identityProviderType, identityProviderDetails, loggingRole, securityPolicyName, tags, settings);
        }
        recordServer(resource, server);
        resource.getAttributes().put(TEMPLATE_TAG_KEYS, MAPPER.valueToTree(tags.keySet()).toString());
        // Not by the physical ID alone: a server that an older stack holds by its ID gets its ARN in place.
        if (!inPlace) {
            ReplacementCleanup.record(resource, ctx, attributesBefore);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (USER_TYPE.equals(resourceType)) {
            UserRef ref = parseUserArn(physicalId);
            CfnDeletes.safeDelete("Transfer user", physicalId,
                    () -> transferService.deleteUser(ref.serverId(), ref.userName()), "ResourceNotFoundException");
            return;
        }
        CfnDeletes.safeDelete("Transfer server", physicalId,
                () -> transferService.deleteServer(serverId(physicalId)), "ResourceNotFoundException");
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(
                    USER_TYPE.equals(resource.getResourceType()) ? USER_UPDATE_SNAPSHOT : UPDATE_SNAPSHOT);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (USER_TYPE.equals(resource.getResourceType())) {
            if (resource.getAttributes().containsKey(USER_UPDATE_SNAPSHOT)) {
                restoreUser(resource);
                return true;
            }
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        String saved = resource.getAttributes().get(UPDATE_SNAPSHOT);
        if (ReplacementCleanup.rollback(resource, this::delete) || saved == null) {
            return true;
        }
        ConfigurationSnapshot previous;
        boolean tagsAlone;
        try {
            JsonNode snapshot = MAPPER.readTree(saved);
            tagsAlone = CfnRollback.takeTagsAlone(snapshot);
            previous = MAPPER.treeToValue(snapshot, ConfigurationSnapshot.class);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read Transfer server update snapshot", e);
        }
        Server server = tagsAlone ? transferService.getServer(previous.serverId())
                : transferService.replaceServerConfiguration(previous.serverId(), previous.protocols(),
                previous.endpointType(), previous.endpointDetails(), previous.identityProviderType(),
                previous.identityProviderDetails(), previous.loggingRole(), previous.securityPolicyName(),
                previous.settings());
        if (!tagsAlone && previous.endpointSecurityGroupIds() != null
                && !previous.endpointSecurityGroupIds().isEmpty()) {
            transferService.restoreVpcEndpointSecurityGroups(previous.serverId(), previous.endpointSecurityGroupIds());
        }
        reconcileTags(server.getArn(), previous.newTagKeys(), previous.tags());
        recordServer(resource, server);
        if (previous.previousTemplateTagKeys() == null) {
            resource.getAttributes().remove(TEMPLATE_TAG_KEYS);
        } else {
            resource.getAttributes().put(TEMPLATE_TAG_KEYS, previous.previousTemplateTagKeys());
        }
        resource.getAttributes().remove(UPDATE_SNAPSHOT);
        return true;
    }

    /**
     * What decides who may send the UpdateServer request of {@code server}: AWS's handler always sends its protocols
     * and its endpoint type, the default ones for a template without them, and a security policy only where it has one.
     */
    private static ObjectNode update(Server server, List<String> protocols, String endpointType,
                                     String securityPolicyName) {
        ObjectNode request = MAPPER.createObjectNode().put("ServerId", server.getServerId())
                .put("EndpointType", endpointType);
        request.set("Protocols", MAPPER.valueToTree(protocols));
        if (securityPolicyName != null) {
            request.put("SecurityPolicyName", securityPolicyName);
        }
        return request;
    }

    /** The properties the server is created from, with the defaults AWS's handler sends for those left out. */
    private static ObjectNode asCreated(JsonNode properties, List<String> protocols, String endpointType,
                                        String securityPolicyName) {
        ObjectNode created = MAPPER.createObjectNode();
        properties.properties().forEach(property -> created.set(property.getKey(), property.getValue()));
        created.set("Protocols", MAPPER.valueToTree(protocols));
        return created.put("EndpointType", endpointType).put("SecurityPolicyName", securityPolicyName);
    }

    private static void recordServer(StackResource resource, Server server) {
        resource.setPhysicalId(server.getArn());
        resource.getAttributes().put("ServerId", server.getServerId());
        resource.getAttributes().put("Arn", server.getArn());
        resource.getAttributes().put("State", server.getState());
    }

    private static String serverId(String physicalId) {
        if (!AwsArnUtils.isArn(physicalId)) {
            return physicalId;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(physicalId);
        if (!"transfer".equals(arn.service()) || !arn.resource().startsWith(TransferResourceType.SERVER.prefix())) {
            throw new AwsException("ValidationError", "Invalid Transfer server ARN: " + physicalId, 400);
        }
        return arn.resource().substring(TransferResourceType.SERVER.prefix().length());
    }

    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        List<String> staleTags = managedKeys.stream().filter(key -> !desired.containsKey(key)).toList();
        if (!staleTags.isEmpty()) {
            transferService.untagResource(arn, staleTags);
        }
        if (!desired.isEmpty()) {
            transferService.tagResource(arn, desired);
        }
    }

    @RegisterForReflection
    private record ConfigurationSnapshot(String serverId, List<String> protocols, String endpointType,
                                         Map<String, Object> endpointDetails, String identityProviderType,
                                         Map<String, String> identityProviderDetails, String loggingRole,
                                         String securityPolicyName, Map<String, String> tags,
                                         List<String> newTagKeys, String previousTemplateTagKeys,
                                         List<String> endpointSecurityGroupIds, ServerSettings settings) {
    }

    private static List<String> managedTagKeys(String stored) {
        if (stored == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(stored, new TypeReference<List<String>>() {});
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read Transfer server template tag keys", e);
        }
    }

    private void provisionUser(StackResource resource, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        validateProperties(USER_TYPE, USER_SUPPORTED_PROPERTIES, props);
        String serverId = requiredUserProperty(props, "ServerId", ctx);
        String userName = requiredUserProperty(props, "UserName", ctx);
        String role = requiredUserProperty(props, "Role", ctx);
        String homeDirectory = ctx.resolveOptional(props, "HomeDirectory");
        String homeDirectoryType = ctx.resolveOptional(props, "HomeDirectoryType");
        List<HomeDirectoryMapping> mappings = homeDirectoryMappings(props, ctx);
        List<String> sshKeys = ctx.resolveStringList(props, "SshPublicKeys");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String policy = ctx.resolveOptional(props, "Policy");
        PosixProfile posixProfile = posixProfile(props, ctx);

        UserRef prior = ctx.isUpdate() ? parseUserArn(ctx.priorPhysicalId()) : null;
        boolean inPlace = prior != null && prior.serverId().equals(serverId) && prior.userName().equals(userName);
        User user;
        if (inPlace) {
            user = updateUserInPlace(resource, props, ctx, serverId, userName, role, homeDirectory,
                    homeDirectoryType, mappings, sshKeys, tags, policy, posixProfile);
        } else {
            ctx.requireCreate(resource, props, prior != null);
            user = createUserWithKeys(serverId, ctx.region(), userName, role, homeDirectory, homeDirectoryType,
                    mappings, sshKeys, tags, policy, posixProfile);
        }
        resource.setPhysicalId(user.getArn());
        resource.getAttributes().put("Arn", user.getArn());
        resource.getAttributes().put(TEMPLATE_TAG_KEYS, MAPPER.valueToTree(tags.keySet()).toString());
        // One that a skipped rollback left stays on record where the update leaves the keys, so that the update that
        // changes them takes it off the user.
        if (!inPlace || attributesBefore.get(TEMPLATE_SSH_KEYS) == null
                || !ctx.leaves(USER_TYPE, props, "SshPublicKeys")) {
            resource.getAttributes().put(TEMPLATE_SSH_KEYS, MAPPER.valueToTree(sshKeys).toString());
        }
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    private User createUserWithKeys(String serverId, String region, String userName, String role,
                                    String homeDirectory, String homeDirectoryType,
                                    List<HomeDirectoryMapping> mappings, List<String> sshKeys,
                                    Map<String, String> tags, String policy, PosixProfile posixProfile) {
        return transferService.createUser(serverId, region, userName, role,
                homeDirectory != null && !homeDirectory.isBlank() ? homeDirectory : null,
                homeDirectoryType != null && !homeDirectoryType.isBlank() ? homeDirectoryType : null,
                mappings, tags, policy, posixProfile, sshKeys);
    }

    private User updateUserInPlace(StackResource resource, JsonNode props, ProvisionContext ctx, String serverId,
                                   String userName, String role, String homeDirectory, String homeDirectoryType,
                                   List<HomeDirectoryMapping> mappings, List<String> sshKeys,
                                   Map<String, String> tags, String policy, PosixProfile posixProfile) {
        User existing = transferService.getUser(serverId, userName);
        String previousTemplateTagKeys = resource.getAttributes().get(TEMPLATE_TAG_KEYS);
        String previousTemplateSshKeys = resource.getAttributes().get(TEMPLATE_SSH_KEYS);
        UserSnapshot previous = snapshotUser(serverId, existing,
                transferService.listTagsForResource(existing.getArn()), new ArrayList<>(tags.keySet()),
                sshKeys, previousTemplateTagKeys, previousTemplateSshKeys);
        boolean leavesSshKeys = ctx.leaves(USER_TYPE, props, "SshPublicKeys");
        Set<String> managedSshKeys = managedValues(previousTemplateSshKeys);
        if (!leavesSshKeys) {
            Set<String> held = previous.sshKeys().stream().map(SnapshotKey::body).collect(Collectors.toSet());
            ObjectNode request = MAPPER.createObjectNode().put("ServerId", serverId).put("UserName", userName);
            if (held.stream().anyMatch(key -> managedSshKeys.contains(key) && !sshKeys.contains(key))) {
                ctx.requireMove(resource, DELETE_KEY, IMPORT_KEY, request);
            }
            if (!held.containsAll(sshKeys)) {
                ctx.requireMove(resource, IMPORT_KEY, DELETE_KEY, request);
            }
        }
        ObjectNode snapshot = MAPPER.valueToTree(previous);
        CfnRollback.noteTagsAlone(snapshot, resource, ctx);
        resource.getAttributes().put(USER_UPDATE_SNAPSHOT, snapshot.toString());
        try {
            // The keys and the tags have actions of their own, so each is written only where the update changes it.
            User user = ctx.leavesAllBut(USER_TYPE, props, "SshPublicKeys", "Tags") ? existing
                    : transferService.updateUser(serverId, userName, role,
                            homeDirectory != null && !homeDirectory.isBlank() ? homeDirectory : "/",
                            homeDirectoryType != null && !homeDirectoryType.isBlank() ? homeDirectoryType : "PATH",
                            mappings, policy, posixProfile);
            if (!leavesSshKeys) {
                reconcileSshKeys(user, sshKeys, managedSshKeys);
            }
            if (!ctx.leavesTags(resource)) {
                reconcileTags(user.getArn(), MovedTags.dropped(managedTagKeys(previousTemplateTagKeys), tags),
                        ctx.givenTags(resource, tags));
            }
            return user;
        } catch (RuntimeException failure) {
            if (!ctx.mayUndo(resource)) {
                throw failure;
            }
            try {
                restoreUser(resource);
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            } catch (RuntimeException restoreFailure) {
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore Transfer user " + userName + ": " + restoreFailure.getMessage());
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
    }

    private static UserSnapshot snapshotUser(String serverId, User user, Map<String, String> tags,
                                             List<String> newTagKeys, List<String> updateSshKeys,
                                             String previousTemplateTagKeys, String previousTemplateSshKeys) {
        List<SnapshotMapping> mappings = new ArrayList<>();
        if (user.getHomeDirectoryMappings() != null) {
            for (HomeDirectoryMapping mapping : user.getHomeDirectoryMappings()) {
                mappings.add(new SnapshotMapping(mapping.getEntry(), mapping.getTarget()));
            }
        }
        List<SnapshotKey> keys = new ArrayList<>();
        if (user.getSshPublicKeys() != null) {
            for (SshPublicKey key : user.getSshPublicKeys()) {
                keys.add(new SnapshotKey(key.getSshPublicKeyId(), key.getSshPublicKeyBody(),
                        key.getDateImported() != null ? key.getDateImported().toString() : null));
            }
        }
        return new UserSnapshot(serverId, user.getUserName(), user.getRole(), user.getHomeDirectory(),
                user.getHomeDirectoryType(), mappings, keys, new HashMap<>(tags), newTagKeys,
                new ArrayList<>(updateSshKeys), previousTemplateTagKeys, previousTemplateSshKeys,
                user.getPolicy(), user.getPosixProfile());
    }

    private void restoreUser(StackResource resource) {
        UserSnapshot previous;
        boolean tagsAlone;
        try {
            JsonNode snapshot = MAPPER.readTree(resource.getAttributes().get(USER_UPDATE_SNAPSHOT));
            tagsAlone = CfnRollback.takeTagsAlone(snapshot);
            previous = MAPPER.treeToValue(snapshot, UserSnapshot.class);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read Transfer user update snapshot", e);
        }
        User user = tagsAlone ? transferService.getUser(previous.serverId(), previous.userName())
                : restoreUserSettings(previous);
        reconcileTags(user.getArn(), previous.newTagKeys(), previous.tags());
        restoreAttribute(resource, TEMPLATE_TAG_KEYS, previous.previousTemplateTagKeys());
        restoreAttribute(resource, TEMPLATE_SSH_KEYS, previous.previousTemplateSshKeys());
        resource.getAttributes().remove(USER_UPDATE_SNAPSHOT);
    }

    private User restoreUserSettings(UserSnapshot previous) {
        List<HomeDirectoryMapping> mappings = new ArrayList<>();
        for (SnapshotMapping mapping : previous.mappings()) {
            mappings.add(new HomeDirectoryMapping(mapping.entry(), mapping.target()));
        }
        User user = transferService.updateUser(previous.serverId(), previous.userName(), previous.role(),
                previous.homeDirectory(), previous.homeDirectoryType(), mappings, null, null);
        transferService.restoreUserSettings(previous.serverId(), previous.userName(), previous.policy(),
                previous.posixProfile());
        Set<String> previousIds = new HashSet<>();
        Set<String> presentIds = new HashSet<>();
        for (SnapshotKey key : previous.sshKeys()) {
            previousIds.add(key.id());
        }
        for (SshPublicKey key : user.getSshPublicKeys() != null ? user.getSshPublicKeys() : List.<SshPublicKey>of()) {
            if (previousIds.contains(key.getSshPublicKeyId())) {
                presentIds.add(key.getSshPublicKeyId());
            } else if (previous.updateSshKeys().contains(key.getSshPublicKeyBody())) {
                transferService.deleteSshPublicKey(previous.serverId(), previous.userName(), key.getSshPublicKeyId());
            }
        }
        for (SnapshotKey key : previous.sshKeys()) {
            if (!presentIds.contains(key.id())) {
                transferService.restoreSshPublicKey(previous.serverId(), previous.userName(),
                        new SshPublicKey(key.id(), key.body(),
                                key.dateImported() != null ? Instant.parse(key.dateImported()) : Instant.now()));
            }
        }
        return user;
    }

    private static void restoreAttribute(StackResource resource, String name, String value) {
        if (value == null) {
            resource.getAttributes().remove(name);
        } else {
            resource.getAttributes().put(name, value);
        }
    }

    @RegisterForReflection
    private record SnapshotMapping(String entry, String target) {
    }

    @RegisterForReflection
    private record SnapshotKey(String id, String body, String dateImported) {
    }

    @RegisterForReflection
    private record UserSnapshot(String serverId, String userName, String role, String homeDirectory,
                                String homeDirectoryType, List<SnapshotMapping> mappings,
                                List<SnapshotKey> sshKeys, Map<String, String> tags, List<String> newTagKeys,
                                List<String> updateSshKeys, String previousTemplateTagKeys,
                                String previousTemplateSshKeys, String policy, PosixProfile posixProfile) {
    }

    private static Set<String> managedValues(String stored) {
        return new HashSet<>(managedTagKeys(stored));
    }

    private void reconcileSshKeys(User user, List<String> desired, Set<String> managed) {
        List<SshPublicKey> current = user.getSshPublicKeys() != null ? user.getSshPublicKeys() : List.of();
        Set<String> currentBodies = new HashSet<>();
        for (SshPublicKey key : current) {
            if (desired.contains(key.getSshPublicKeyBody())) {
                currentBodies.add(key.getSshPublicKeyBody());
            } else if (managed.contains(key.getSshPublicKeyBody())) {
                transferService.deleteSshPublicKey(serverIdOf(user), user.getUserName(), key.getSshPublicKeyId());
            }
        }
        for (String body : desired) {
            if (currentBodies.add(body)) {
                transferService.importSshPublicKey(serverIdOf(user), user.getUserName(), body);
            }
        }
    }

    private static String serverIdOf(User user) {
        return parseUserArn(user.getArn()).serverId();
    }

    private static String requiredUserProperty(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", USER_TYPE + " requires property " + name, 400);
        }
        return value;
    }

    private static PosixProfile posixProfile(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("PosixProfile") || props.get("PosixProfile").isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("PosixProfile"));
        if (resolved == null || resolved.isNull()) {
            return null;
        }
        if (!resolved.isObject()) {
            throw new AwsException("ValidationError", USER_TYPE + " PosixProfile must be an object", 400);
        }
        List<Long> secondaryGids = null;
        JsonNode gids = resolved.path("SecondaryGids");
        if (gids.isArray()) {
            secondaryGids = new ArrayList<>();
            for (JsonNode gid : gids) {
                secondaryGids.add(posixId(gid));
            }
        }
        return new PosixProfile(posixId(resolved.path("Uid")), posixId(resolved.path("Gid")), secondaryGids);
    }

    private static Long posixId(JsonNode node) {
        if (node.isNumber()) {
            return node.longValue();
        }
        if (node.isString()) {
            try {
                return Long.parseLong(node.asString("").trim());
            } catch (NumberFormatException expected) {
                return null; // the service refuses a value that is not a number, naming the member
            }
        }
        return null;
    }

    private static List<HomeDirectoryMapping> homeDirectoryMappings(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("HomeDirectoryMappings") || props.get("HomeDirectoryMappings").isNull()) {
            return new ArrayList<>();
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("HomeDirectoryMappings"));
        if (resolved == null || resolved.isNull()) {
            return new ArrayList<>();
        }
        if (!resolved.isArray()) {
            throw new AwsException("ValidationError", USER_TYPE + " HomeDirectoryMappings must be a list", 400);
        }
        List<HomeDirectoryMapping> mappings = new ArrayList<>();
        for (JsonNode mapping : resolved) {
            mappings.add(new HomeDirectoryMapping(JsonNodes.asText(mapping.path("Entry"), null),
                    JsonNodes.asText(mapping.path("Target"), null)));
        }
        return mappings;
    }

    private static UserRef parseUserArn(String physicalId) {
        if (AwsArnUtils.isArn(physicalId)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(physicalId);
            if ("transfer".equals(arn.service()) && arn.resource().startsWith(TransferResourceType.USER.prefix())) {
                String[] parts = arn.resource().substring(TransferResourceType.USER.prefix().length()).split("/", 2);
                if (parts.length == 2) {
                    return new UserRef(parts[0], parts[1]);
                }
            }
        }
        throw new AwsException("ValidationError", "Invalid Transfer user ARN: " + physicalId, 400);
    }

    private record UserRef(String serverId, String userName) {
    }

    private static void validateProperties(String type, Set<String> supported, JsonNode props) {
        if (props == null || props.isNull()) {
            return;
        }
        if (!props.isObject()) {
            throw new AwsException("ValidationError", type + " Properties must be an object", 400);
        }
        props.propertyNames().iterator().forEachRemaining(name -> {
            if (!supported.contains(name)) {
                throw new AwsException("ValidationError",
                        type + " property " + name + " is not supported by Floci", 400);
            }
        });
    }

    private static <T> T resolvedMap(JsonNode props, String name, ProvisionContext ctx, TypeReference<T> type) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        if (resolved == null || resolved.isNull()
                || (resolved.isString() && JsonNodes.asText(resolved).isBlank())) {
            return null;
        }
        if (!resolved.isObject()) {
            throw new AwsException("ValidationError", "AWS::Transfer::Server " + name + " must be an object", 400);
        }
        return MAPPER.convertValue(resolved, type);
    }
}
