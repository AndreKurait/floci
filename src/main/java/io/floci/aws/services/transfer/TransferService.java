package io.floci.aws.services.transfer;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.OldNameKeys;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.transfer.model.HomeDirectoryMapping;
import io.floci.aws.services.transfer.model.PosixProfile;
import io.floci.aws.services.transfer.model.Server;
import io.floci.aws.services.transfer.model.ServerSettings;
import io.floci.aws.services.transfer.model.SshPublicKey;
import io.floci.aws.services.transfer.model.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

@ApplicationScoped
public class TransferService {

    private static final Logger LOG = Logger.getLogger(TransferService.class);

    private static final String CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int MAX_USER_POLICY_LENGTH = 2048;
    private static final int MAX_SECONDARY_GIDS = 16;
    private static final long MAX_POSIX_ID = 4294967295L;
    /**
     * "TransferSecurityPolicy-2024-01 is the default security policy attached to your server when creating a server
     * using the console, API, or CLI"
     * (https://docs.aws.amazon.com/transfer/latest/userguide/security-policies.html).
     */
    private static final String DEFAULT_SECURITY_POLICY = "TransferSecurityPolicy-2024-01";

    private final AccountAwareStorageBackend<Server> serverStore;
    private final AccountAwareStorageBackend<User> userStore;
    private final AccountAwareStorageBackend<Map<String, String>> tagStore;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2Service;
    private final SignedMarkers listMarkers = new SignedMarkers();

    @Inject
    public TransferService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                           Ec2Service ec2Service) {
        this.serverStore = factory.create("transfer", "transfer-servers.json",
                new TypeReference<Map<String, Server>>() {});
        this.userStore = factory.create("transfer", "transfer-users.json",
                new TypeReference<Map<String, User>>() {});
        this.tagStore = factory.create("transfer", "transfer-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.regionResolver = regionResolver;
        this.ec2Service = ec2Service;
        registerLegacyOwners();
    }

    /**
     * A server or user saved before accounts kept their own, under a key with no account prefix, is its ARN's
     * account's, and the tags kept for it go with it, the rest of them staying the default account's.
     */
    private void registerLegacyOwners() {
        Function<Server, String> serverOwner = server -> AwsArnUtils.accountOrDefault(server.getArn(), null);
        Function<User, String> userOwner = user -> AwsArnUtils.accountOrDefault(user.getArn(), null);
        moveLegacyTags(serverStore, serverOwner, Server::getArn, TransferResourceType.SERVER, 1);
        moveLegacyTags(userStore, userOwner, User::getArn, TransferResourceType.USER, 2);
        AccountAwareStorageBackend.registerLegacyOwner(tagStore, tags -> null);
        AccountAwareStorageBackend.registerLegacyOwner(serverStore, serverOwner);
        AccountAwareStorageBackend.registerLegacyOwner(userStore, userOwner);
    }

    /**
     * Moves the tags of each record of {@code records} still under a key with no account prefix to its owner. A
     * record and its tags are each kept under a key with or without the Region before it, from when keys carried none,
     * and one may have been rewritten without the other, so both layouts of the tags are looked for.
     * {@code slashesWithRegion} is how many slashes a record key has when it carries the Region.
     */
    private <R> void moveLegacyTags(AccountAwareStorageBackend<R> records, Function<R, String> owner,
                                    Function<R, String> arnOf, TransferResourceType type, int slashesWithRegion) {
        for (boolean sameLayout : new boolean[] {true, false}) {
            AccountAwareStorageBackend.moveLegacyFollowers(records, owner, tagStore,
                    (key, record) -> tagKey(key, arnOf.apply(record), type, slashesWithRegion, sameLayout));
        }
    }

    /** The key the tags of the record kept under {@code recordKey} are under, in the layout of the key or the other. */
    private static String tagKey(String recordKey, String arn, TransferResourceType type, int slashesWithRegion,
                                 boolean sameLayout) {
        boolean scoped = recordKey.chars().filter(c -> c == '/').count() == slashesWithRegion;
        int slash = scoped ? recordKey.indexOf('/') : -1;
        String tagged = type.prefix() + recordKey.substring(slash + 1);
        if (scoped != sameLayout) {
            return tagged;
        }
        return scopedKey(scoped ? recordKey.substring(0, slash) : AwsArnUtils.parse(arn).region(), tagged);
    }

    // ── Servers ───────────────────────────────────────────────────────────────

    public Server createServer(String region,
                               String domain,
                               List<String> protocols,
                               String endpointType,
                               Map<String, Object> endpointDetails,
                               String identityProviderType,
                               Map<String, String> identityProviderDetails,
                               String loggingRole,
                               String securityPolicyName,
                               Map<String, String> tags) {
        return createServer(region, domain, protocols, endpointType, endpointDetails, identityProviderType,
                identityProviderDetails, loggingRole, securityPolicyName, tags, ServerSettings.NONE);
    }

    public Server createServer(String region,
                               String domain,
                               List<String> protocols,
                               String endpointType,
                               Map<String, Object> endpointDetails,
                               String identityProviderType,
                               Map<String, String> identityProviderDetails,
                               String loggingRole,
                               String securityPolicyName,
                               Map<String, String> tags,
                               ServerSettings settings) {
        ServerSettings.requireServed(domain, protocols, endpointType);
        String serverId = generateServerId();
        region = currentRegion();
        String arn = regionResolver.buildArn("transfer", region, TransferResourceType.SERVER.prefix() + serverId);

        Server server = new Server();
        server.setServerId(serverId);
        server.setArn(arn);
        server.setState("ONLINE");
        server.setDomain(domain != null ? domain : "S3");
        server.setProtocols(protocols != null && !protocols.isEmpty() ? protocols : List.of("SFTP"));
        server.setEndpointType(endpointType != null ? endpointType : "PUBLIC");
        server.setEndpointDetails(endpointDetails);
        server.setIdentityProviderType(identityProviderType != null ? identityProviderType : "SERVICE_MANAGED");
        server.setIdentityProviderDetails(identityProviderDetails);
        server.setLoggingRole(loggingRole);
        server.setSecurityPolicyName(securityPolicyName != null ? securityPolicyName : DEFAULT_SECURITY_POLICY);
        server.setSettings(settings);
        server.setHostKeyFingerprint("SHA256:AAAAflociemulatedkey" + serverId.substring(2, 10));
        server.setTags(tags != null ? tags : new HashMap<>());
        server.setCreationTime(Instant.now());

        try {
            syncVpcEndpoint(server, false);
            putServer(server);
            if (tags != null && !tags.isEmpty()) {
                putTags(TransferResourceType.SERVER.prefix() + serverId, tags);
            }
        } catch (RuntimeException failure) {
            try {
                deleteVpcEndpoint(server);
                deleteServerRecord(server);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }

        return server;
    }

    public Server getServer(String serverId) {
        return findServer(serverId).orElseThrow(() ->
                new AwsException("ResourceNotFoundException",
                        "Server " + serverId + " does not exist.", 404));
    }

    public synchronized void deleteServer(String serverId) {
        // AWS deletes a server in any state: the DeleteServer API defines no
        // state precondition (and no ConflictException at all).
        Server server = getServer(serverId);
        deleteVpcEndpoint(server);
        deleteServerRecord(server);
        migrateLegacyUsers(currentAccount(), currentRegion(), serverId);
        for (User user : userStore.scanForAccount(currentAccount(),
                k -> k.startsWith(scopedKey(currentRegion(), serverId) + "/"))) {
            deleteUserRecord(user);
        }
    }

    public PaginatedResult<Server> listServers(String nextToken, int maxResults) {
        migrateLegacyServers(currentAccount(), currentRegion());
        List<Server> all = new ArrayList<>(serverStore.scanForAccount(currentAccount(),
                k -> k.startsWith(currentRegion() + "/")));
        String scope = "transfer:servers:" + currentAccount() + ":" + currentRegion() + ":";
        return Pagination.paginate(all, Server::getServerId, maxResults, nextToken, listMarkers,
                scope, token -> new AwsException("InvalidNextTokenException", "Invalid NextToken.", 400));
    }

    public Server startServer(String serverId) {
        Server server = getServer(serverId);
        if (!"OFFLINE".equals(server.getState())) {
            throw new AwsException("ConflictException",
                    "Server is not in OFFLINE state.", 409);
        }
        server.setState("ONLINE");
        putServer(server);
        return server;
    }

    public Server stopServer(String serverId) {
        Server server = getServer(serverId);
        if (!"ONLINE".equals(server.getState())) {
            throw new AwsException("ConflictException",
                    "Server is not in ONLINE state.", 409);
        }
        server.setState("OFFLINE");
        putServer(server);
        return server;
    }

    public synchronized Server updateServer(String serverId,
                               List<String> protocols,
                               String endpointType,
                               Map<String, Object> endpointDetails,
                               Map<String, String> identityProviderDetails,
                               String loggingRole,
                               String securityPolicyName) {
        return updateServer(serverId, protocols, endpointType, endpointDetails, null, identityProviderDetails,
                loggingRole, securityPolicyName, ServerSettings.NONE);
    }

    /** Settings the request leaves out stay as they are, and each it gives replaces the one held. */
    public synchronized Server updateServer(String serverId,
                               List<String> protocols,
                               String endpointType,
                               Map<String, Object> endpointDetails,
                               String identityProviderType,
                               Map<String, String> identityProviderDetails,
                               String loggingRole,
                               String securityPolicyName,
                               ServerSettings settings) {
        ServerSettings.requireServed(null, protocols, endpointType);
        Server server = getServer(serverId);
        if (settings != null) {
            server.setSettings(server.getSettings().mergedWith(settings));
        }
        if (protocols != null && !protocols.isEmpty()) {
            server.setProtocols(protocols);
        }
        if (endpointType != null) {
            server.setEndpointType(endpointType);
        }
        if (endpointDetails != null) {
            server.setEndpointDetails(mergedEndpointDetails(server.getEndpointDetails(), endpointDetails));
        }
        if (identityProviderType != null) {
            server.setIdentityProviderType(identityProviderType);
        }
        if (identityProviderDetails != null) {
            server.setIdentityProviderDetails(identityProviderDetails);
        }
        if (loggingRole != null) {
            server.setLoggingRole(loggingRole);
        }
        if (securityPolicyName != null) {
            server.setSecurityPolicyName(securityPolicyName);
        }
        syncVpcEndpoint(server, false);
        putServer(server);
        return server;
    }

    /** Reconciles mutable server properties, including ones removed from a CloudFormation template. */
    public synchronized Server replaceServerConfiguration(String serverId,
                                             List<String> protocols,
                                             String endpointType,
                                             Map<String, Object> endpointDetails,
                                             Map<String, String> identityProviderDetails,
                                             String loggingRole,
                                             String securityPolicyName) {
        return replaceServerConfiguration(serverId, protocols, endpointType, endpointDetails, null,
                identityProviderDetails, loggingRole, securityPolicyName, null);
    }

    /**
     * As above, and with {@code settings}, as they are, in place of the ones held: none leaves them alone. So does no
     * {@code identityProviderType}.
     */
    public synchronized Server replaceServerConfiguration(String serverId,
                                             List<String> protocols,
                                             String endpointType,
                                             Map<String, Object> endpointDetails,
                                             String identityProviderType,
                                             Map<String, String> identityProviderDetails,
                                             String loggingRole,
                                             String securityPolicyName,
                                             ServerSettings settings) {
        Server server = getServer(serverId);
        if (settings != null) {
            server.setSettings(settings);
        }
        server.setProtocols(protocols);
        server.setEndpointType(endpointType);
        server.setEndpointDetails(endpointDetails);
        if (identityProviderType != null) {
            server.setIdentityProviderType(identityProviderType);
        }
        server.setIdentityProviderDetails(identityProviderDetails);
        server.setLoggingRole(loggingRole);
        server.setSecurityPolicyName(securityPolicyName);
        syncVpcEndpoint(server, true);
        putServer(server);
        return server;
    }

    /**
     * The details an UpdateServer request leaves: the members it names replace the stored ones and the rest stay, so
     * an update that names only {@code AddressAllocationIds} keeps the server's VPC and subnets. An empty object
     * clears them.
     */
    private static Map<String, Object> mergedEndpointDetails(Map<String, Object> stored, Map<String, Object> requested) {
        if (requested.isEmpty() || stored == null) {
            return requested;
        }
        Map<String, Object> merged = new LinkedHashMap<>(stored);
        merged.putAll(requested);
        return merged;
    }

    /**
     * Keeps the server's VPC endpoint in step with its endpoint type, VPC and subnets. For {@code EndpointType=VPC}
     * AWS creates an interface endpoint in the server's VPC and subnets, with the security groups the request names
     * or the VPC's default one, and reports its id as {@code EndpointDetails.VpcEndpointId}. Floci creates it only
     * when EC2 knows the VPC, at least one subnet of it and every named security group of it, so a server named
     * against a network EC2 has no record of keeps its details as given. UpdateServer leaves the security groups
     * to EC2's ModifyVpcEndpoint, as on AWS, so an update in the same VPC moves only the subnets; a CloudFormation
     * update ({@code applyGroups}) also moves the endpoint to the groups its template names.
     */
    private void syncVpcEndpoint(Server server, boolean applyGroups) {
        if (ec2Service == null) {
            return;
        }
        String region = currentRegion();
        String vpcId = "VPC".equals(server.getEndpointType()) ? detailText(server, "VpcId") : null;
        List<String> subnetIds = detailList(server, "SubnetIds");
        boolean placeable = vpcId != null && knownNetwork(region, vpcId, subnetIds);
        VpcEndpoint current = currentVpcEndpoint(server);
        if (current != null && placeable && vpcId.equals(current.getVpcId())) {
            List<String> groupIds = applyGroups ? detailList(server, "SecurityGroupIds") : List.of();
            moveVpcEndpoint(region, current, subnetIds, groupIds);
            return;
        }
        server.setVpcEndpointId(null);
        Optional<List<String>> groupIds = placeable
                ? endpointGroups(region, vpcId, detailList(server, "SecurityGroupIds"))
                : Optional.empty();
        if (groupIds.isPresent()) {
            VpcEndpoint endpoint = ec2Service.createVpcEndpoint(region, vpcId,
                    AwsRegionFacts.vpcEndpointServiceName(region, "transfer.server"), "Interface", List.of(),
                    subnetIds, groupIds.get(), false, null, List.of());
            server.setVpcEndpointId(endpoint.getVpcEndpointId());
        }
        if (current != null) {
            ec2Service.deleteEachVpcEndpoint(region, List.of(current.getVpcEndpointId()));
        }
    }

    /**
     * The security groups of the server's VPC endpoint as EC2 holds them now, which may differ from the server's
     * {@code SecurityGroupIds} after a ModifyVpcEndpoint. Empty when the server has no endpoint.
     */
    public synchronized List<String> vpcEndpointSecurityGroups(String serverId) {
        VpcEndpoint current = currentVpcEndpoint(getServer(serverId));
        return current == null ? List.of() : List.copyOf(current.getSecurityGroupIds());
    }

    /** Puts the server's VPC endpoint back on {@code groupIds}, as a CloudFormation rollback does. */
    public synchronized void restoreVpcEndpointSecurityGroups(String serverId, List<String> groupIds) {
        VpcEndpoint current = currentVpcEndpoint(getServer(serverId));
        if (current != null) {
            moveVpcEndpoint(currentRegion(), current, current.getSubnetIds(), groupIds);
        }
    }

    private VpcEndpoint currentVpcEndpoint(Server server) {
        if (ec2Service == null || server.getVpcEndpointId() == null) {
            return null;
        }
        return ec2Service.describeVpcEndpoints(currentRegion(), List.of(),
                Map.of("vpc-endpoint-id", List.of(server.getVpcEndpointId()))).stream().findFirst().orElse(null);
    }

    /**
     * Moves an endpoint to {@code subnetIds} and, when {@code groupIds} names groups EC2 knows in the endpoint's
     * VPC, to those groups; otherwise it keeps its groups.
     */
    private void moveVpcEndpoint(String region, VpcEndpoint current, List<String> subnetIds, List<String> groupIds) {
        List<String> wantedGroups = groupIds.isEmpty()
                || endpointGroups(region, current.getVpcId(), groupIds).isEmpty() ? List.of() : groupIds;
        List<String> addedSubnets = missingFrom(current.getSubnetIds(), subnetIds);
        List<String> removedSubnets = missingFrom(subnetIds, current.getSubnetIds());
        List<String> addedGroups = wantedGroups.isEmpty() ? List.of()
                : missingFrom(current.getSecurityGroupIds(), wantedGroups);
        List<String> removedGroups = wantedGroups.isEmpty() ? List.of()
                : missingFrom(wantedGroups, current.getSecurityGroupIds());
        if (!addedSubnets.isEmpty() || !removedSubnets.isEmpty()
                || !addedGroups.isEmpty() || !removedGroups.isEmpty()) {
            ec2Service.modifyVpcEndpoint(region, current.getVpcEndpointId(), List.of(), List.of(),
                    addedSubnets, removedSubnets, addedGroups, removedGroups, null, null, null);
        }
    }

    private static List<String> missingFrom(List<String> present, List<String> wanted) {
        return wanted.stream().filter(id -> !present.contains(id)).distinct().toList();
    }

    /** Whether EC2 knows the VPC and each subnet, at least one, in it. */
    private boolean knownNetwork(String region, String vpcId, List<String> subnetIds) {
        if (subnetIds.isEmpty() || ec2Service.describeVpcs(region, List.of(vpcId), Map.of()).isEmpty()) {
            return false;
        }
        List<Subnet> subnets = ec2Service.describeSubnets(region, subnetIds, Map.of());
        return subnets.size() == new HashSet<>(subnetIds).size()
                && subnets.stream().allMatch(subnet -> vpcId.equals(subnet.getVpcId()));
    }

    /**
     * The security groups a new endpoint in {@code vpcId} takes: the requested ones, or the VPC's default one. None
     * when EC2 does not know each requested group in that VPC. An existing endpoint keeps whatever groups EC2 has
     * since given it.
     */
    private Optional<List<String>> endpointGroups(String region, String vpcId, List<String> requestedGroupIds) {
        if (requestedGroupIds.isEmpty()) {
            return Optional.of(ec2Service.defaultSecurityGroupOf(region, vpcId)
                    .map(group -> List.of(group.getGroupId())).orElse(List.of()));
        }
        long knownInVpc = ec2Service.describeSecurityGroups(region, requestedGroupIds, List.of(), Map.of()).stream()
                .filter(group -> vpcId.equals(group.getVpcId())).map(SecurityGroup::getGroupId).distinct().count();
        return knownInVpc == new HashSet<>(requestedGroupIds).size()
                ? Optional.of(requestedGroupIds) : Optional.empty();
    }

    private void deleteVpcEndpoint(Server server) {
        if (ec2Service != null && server.getVpcEndpointId() != null) {
            ec2Service.deleteEachVpcEndpoint(currentRegion(), List.of(server.getVpcEndpointId()));
            server.setVpcEndpointId(null);
        }
    }

    private static String detailText(Server server, String field) {
        Map<String, Object> details = server.getEndpointDetails();
        return details != null && details.get(field) instanceof String text && !text.isEmpty() ? text : null;
    }

    private static List<String> detailList(Server server, String field) {
        Map<String, Object> details = server.getEndpointDetails();
        if (details == null || !(details.get(field) instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    // ── Users ─────────────────────────────────────────────────────────────────

    public User createUser(String serverId, String region, String userName, String role,
                           String homeDirectory, String homeDirectoryType,
                           List<HomeDirectoryMapping> homeDirectoryMappings,
                           Map<String, String> tags, String policy, PosixProfile posixProfile) {
        return createUser(serverId, region, userName, role, homeDirectory, homeDirectoryType,
                homeDirectoryMappings, tags, policy, posixProfile, List.of());
    }

    /**
     * Creates the user together with its public keys. A key that cannot be stored removes the user
     * again, so a failed call leaves nothing behind and can be retried.
     */
    public User createUser(String serverId, String region, String userName, String role,
                           String homeDirectory, String homeDirectoryType,
                           List<HomeDirectoryMapping> homeDirectoryMappings,
                           Map<String, String> tags, String policy, PosixProfile posixProfile,
                           List<String> sshPublicKeyBodies) {
        User user = storeUser(serverId, userName, role, homeDirectory, homeDirectoryType,
                homeDirectoryMappings, tags, policy, posixProfile);
        try {
            for (String body : sshPublicKeyBodies) {
                importSshPublicKey(serverId, userName, body);
            }
        } catch (RuntimeException failure) {
            try {
                deleteUser(serverId, userName);
            } catch (RuntimeException cleanupFailure) {
                LOG.warnv(cleanupFailure, "Could not remove Transfer user {0} on {1} after a failed key import",
                        userName, serverId);
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        return getUser(serverId, userName);
    }

    private User storeUser(String serverId, String userName, String role,
                           String homeDirectory, String homeDirectoryType,
                           List<HomeDirectoryMapping> homeDirectoryMappings,
                           Map<String, String> tags, String policy, PosixProfile posixProfile) {
        getServer(serverId);
        requireUserSettings(policy, posixProfile);
        String key = userKey(serverId, userName);
        if (findUser(serverId, userName).isPresent()) {
            throw new AwsException("ResourceExistsException",
                    "User " + userName + " already exists on server " + serverId + ".", 400);
        }

        String region = currentRegion();
        String arn = regionResolver.buildArn("transfer", region, TransferResourceType.USER.prefix() + serverId + "/" + userName);
        User user = new User();
        user.setUserName(userName);
        user.setArn(arn);
        user.setRole(role);
        user.setHomeDirectory(homeDirectory != null ? homeDirectory : "/");
        user.setHomeDirectoryType(homeDirectoryType != null ? homeDirectoryType : "PATH");
        user.setHomeDirectoryMappings(homeDirectoryMappings != null ? homeDirectoryMappings : List.of());
        user.setSshPublicKeys(new ArrayList<>());
        user.setTags(tags != null ? tags : new HashMap<>());
        user.setPolicy(policy != null && !policy.isEmpty() ? policy : null);
        user.setPosixProfile(posixProfile);

        putUser(user);

        if (tags != null && !tags.isEmpty()) {
            putTags(TransferResourceType.USER.prefix() + key, tags);
        }

        return user;
    }

    public User getUser(String serverId, String userName) {
        getServer(serverId);
        return findUser(serverId, userName).orElseThrow(() ->
                new AwsException("ResourceNotFoundException",
                        "User " + userName + " does not exist on server " + serverId + ".", 404));
    }

    public void deleteUser(String serverId, String userName) {
        deleteUserRecord(getUser(serverId, userName));
    }

    public PaginatedResult<User> listUsers(String serverId, String nextToken, int maxResults) {
        getServer(serverId);
        migrateLegacyUsers(currentAccount(), currentRegion(), serverId);
        List<User> all = new ArrayList<>(userStore.scanForAccount(currentAccount(),
                k -> k.startsWith(scopedKey(currentRegion(), serverId) + "/")));
        String scope = "transfer:users:" + currentAccount() + ":" + currentRegion() + ":" + serverId + ":";
        return Pagination.paginate(all, User::getUserName, maxResults, nextToken, listMarkers,
                scope, token -> new AwsException("InvalidNextTokenException", "Invalid NextToken.", 400));
    }

    public User updateUser(String serverId, String userName, String role,
                           String homeDirectory, String homeDirectoryType,
                           List<HomeDirectoryMapping> homeDirectoryMappings,
                           String policy, PosixProfile posixProfile) {
        User user = getUser(serverId, userName);
        requireUserSettings(policy, posixProfile);
        if (role != null) user.setRole(role);
        if (homeDirectory != null) user.setHomeDirectory(homeDirectory);
        if (homeDirectoryType != null) user.setHomeDirectoryType(homeDirectoryType);
        if (homeDirectoryMappings != null) user.setHomeDirectoryMappings(homeDirectoryMappings);
        if (policy != null) user.setPolicy(policy.isEmpty() ? null : policy);
        if (posixProfile != null) user.setPosixProfile(posixProfile);
        putUser(user);
        return user;
    }

    /**
     * Puts the session policy and POSIX profile back exactly as they were, including none at all, so a
     * CloudFormation rollback does not leave a setting an update added.
     */
    public void restoreUserSettings(String serverId, String userName, String policy, PosixProfile posixProfile) {
        User user = getUser(serverId, userName);
        user.setPolicy(policy);
        user.setPosixProfile(posixProfile);
        putUser(user);
    }

    private static void requireUserSettings(String policy, PosixProfile posixProfile) {
        if (policy != null) {
            if (policy.length() > MAX_USER_POLICY_LENGTH) {
                throw new AwsException("InvalidRequestException",
                        "Policy must be at most " + MAX_USER_POLICY_LENGTH + " characters.", 400);
            }
            if (!policy.chars().allMatch(c -> c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c <= 0xFF))) {
                throw new AwsException("InvalidRequestException",
                        "Policy contains a character the session policy pattern does not allow.", 400);
            }
        }
        if (posixProfile == null) {
            return;
        }
        requirePosixId("PosixProfile.Uid", posixProfile.uid(), true);
        requirePosixId("PosixProfile.Gid", posixProfile.gid(), true);
        List<Long> secondaryGids = posixProfile.secondaryGids() != null ? posixProfile.secondaryGids() : List.of();
        if (secondaryGids.size() > MAX_SECONDARY_GIDS) {
            throw new AwsException("InvalidRequestException",
                    "PosixProfile.SecondaryGids must have at most " + MAX_SECONDARY_GIDS + " entries.", 400);
        }
        for (Long gid : secondaryGids) {
            requirePosixId("PosixProfile.SecondaryGids", gid, false);
        }
    }

    private static void requirePosixId(String name, Long value, boolean required) {
        if (value == null) {
            if (required) {
                throw new AwsException("InvalidRequestException", name + " is required.", 400);
            }
            throw new AwsException("InvalidRequestException", name + " must hold numbers.", 400);
        }
        if (value < 0 || value > MAX_POSIX_ID) {
            throw new AwsException("InvalidRequestException",
                    name + " must be between 0 and " + MAX_POSIX_ID + ".", 400);
        }
    }

    // ── SSH Keys ──────────────────────────────────────────────────────────────

    public SshPublicKey importSshPublicKey(String serverId, String userName, String sshPublicKeyBody) {
        User user = getUser(serverId, userName);
        String keyId = "key-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        SshPublicKey key = new SshPublicKey(keyId, sshPublicKeyBody, Instant.now());
        List<SshPublicKey> keys = new ArrayList<>(user.getSshPublicKeys() != null ? user.getSshPublicKeys() : List.of());
        keys.add(key);
        user.setSshPublicKeys(keys);
        putUser(user);
        return key;
    }

    /**
     * Puts back a key exactly as it was, keeping its id and import date, so a CloudFormation rollback
     * does not hand callers a new id for a key they already hold. A key already present is left alone.
     */
    public void restoreSshPublicKey(String serverId, String userName, SshPublicKey key) {
        User user = getUser(serverId, userName);
        List<SshPublicKey> keys = new ArrayList<>(user.getSshPublicKeys() != null ? user.getSshPublicKeys() : List.of());
        if (keys.stream().anyMatch(k -> k.getSshPublicKeyId().equals(key.getSshPublicKeyId()))) {
            return;
        }
        keys.add(key);
        user.setSshPublicKeys(keys);
        putUser(user);
    }

    public void deleteSshPublicKey(String serverId, String userName, String sshPublicKeyId) {
        User user = getUser(serverId, userName);
        List<SshPublicKey> keys = new ArrayList<>(user.getSshPublicKeys() != null ? user.getSshPublicKeys() : List.of());
        boolean removed = keys.removeIf(k -> k.getSshPublicKeyId().equals(sshPublicKeyId));
        if (!removed) {
            throw new AwsException("ResourceNotFoundException",
                    "SSH public key " + sshPublicKeyId + " does not exist.", 404);
        }
        user.setSshPublicKeys(keys);
        putUser(user);
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    public Map<String, String> listTagsForResource(String arn) {
        String key = arnToTagKey(arn);
        return storedTags(key);
    }

    public void tagResource(String arn, Map<String, String> tags) {
        String key = arnToTagKey(arn);
        Map<String, String> existing = new HashMap<>(storedTags(key));
        resourceTags(arn).ifPresent(resource -> existing.putAll(resource));
        existing.putAll(tags);
        putTags(key, existing);

        // Also sync tags into the resource object
        syncTagsToResource(arn, existing);
    }

    public void untagResource(String arn, List<String> tagKeys) {
        String key = arnToTagKey(arn);
        Map<String, String> existing = new HashMap<>(storedTags(key));
        tagKeys.forEach(existing::remove);
        putTags(key, existing);
        syncTagsToResource(arn, existing);
    }

    /**
     * The tags of the server or user the ARN names, in the account and Region it names, as that server or user holds
     * them ({@code TagResource} keeps them in step with the ones {@code ListTagsForResource} reads); empty for an ARN
     * of another account or kind, or naming no server or user this service holds. Read in place under the keys the
     * handlers find it under (its Region's, or one from before keys named the Region or the account) and matched on
     * the whole ARN: the handlers' lookups move such a resource to its Region's key, and the tag read writes the tags
     * it merged, neither of which a read made for IAM may do. A tag change stores a new map, so the copy is of one
     * whole set.
     */
    public Map<String, String> heldTags(String arn) {
        return readHeldTags(arn).<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    /**
     * Whether this service holds the server or user the ARN names, tagged or not, found as {@link #heldTags} finds it;
     * empty for an ARN of another account, of any other kind (a connector) or in another form, which it does not read.
     */
    public Optional<Boolean> holds(String arn) {
        if (readHeldTags(arn).isPresent()) {
            return Optional.of(true);
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.isArnFor(arn, "transfer") ? AwsArnUtils.parse(arn) : null;
        if (parsed == null || !parsed.accountId().equals(currentAccount())) {
            return Optional.empty();
        }
        String[] parts = parsed.resource().split("/");
        boolean read = parsed.resource().startsWith(TransferResourceType.SERVER.prefix()) && parts.length == 2
                || parsed.resource().startsWith(TransferResourceType.USER.prefix()) && parts.length == 3;
        return read ? Optional.of(false) : Optional.empty();
    }

    private Optional<Map<String, String>> readHeldTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no server or user.
            return Optional.empty();
        }
        String account = parsed.accountId();
        if (!"transfer".equals(parsed.service()) || !account.equals(currentAccount())) {
            return Optional.empty();
        }
        String resource = parsed.resource();
        if (resource.startsWith(TransferResourceType.SERVER.prefix())) {
            String key = resource.substring(TransferResourceType.SERVER.prefix().length());
            return serverStore.getForAccountWithLegacyKeys(account, scopedKey(parsed.region(), key), List.of(key),
                            server -> arn.equals(server.getArn()))
                    .map(server -> server.getTags() == null ? Map.of() : server.getTags());
        }
        if (resource.startsWith(TransferResourceType.USER.prefix())) {
            String key = resource.substring(TransferResourceType.USER.prefix().length());
            return userStore.getForAccountWithLegacyKeys(account, scopedKey(parsed.region(), key), List.of(key),
                            user -> arn.equals(user.getArn()))
                    .map(user -> user.getTags() == null ? Map.of() : user.getTags());
        }
        return Optional.empty();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String generateServerId() {
        StringBuilder sb = new StringBuilder("s-");
        String uuid = UUID.randomUUID().toString().replace("-", "");
        sb.append(uuid, 0, 17);
        return sb.toString();
    }

    private String arnToTagKey(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ResourceNotFoundException", "Resource " + arn + " does not exist.", 404);
        }
        if (!"transfer".equals(parsed.service())
                || !currentAccount().equals(parsed.accountId())
                || !currentRegion().equals(parsed.region())) {
            throw new AwsException("ResourceNotFoundException", "Resource " + arn + " does not exist.", 404);
        }
        String resource = parsed.resource();
        if (resource.startsWith(TransferResourceType.SERVER.prefix())) {
            getServer(resource.substring(TransferResourceType.SERVER.prefix().length()));
        } else if (resource.startsWith(TransferResourceType.USER.prefix())) {
            String[] parts = resource.substring(TransferResourceType.USER.prefix().length()).split("/", 2);
            if (parts.length != 2) {
                throw new AwsException("ResourceNotFoundException", "Resource " + arn + " does not exist.", 404);
            }
            getUser(parts[0], parts[1]);
        } else {
            throw new AwsException("ResourceNotFoundException", "Resource " + arn + " does not exist.", 404);
        }
        return resource;
    }

    private void syncTagsToResource(String arn, Map<String, String> tags) {
        String key = arnToTagKey(arn);
        if (key.startsWith(TransferResourceType.SERVER.prefix())) {
            String serverId = key.substring(TransferResourceType.SERVER.prefix().length());
            serverStore.getForAccount(currentAccount(), scopedKey(currentRegion(), serverId)).ifPresent(s -> {
                s.setTags(tags);
                putServer(s);
            });
        } else if (key.startsWith(TransferResourceType.USER.prefix())) {
            String userKey = key.substring(TransferResourceType.USER.prefix().length());
            userStore.getForAccount(currentAccount(), scopedKey(currentRegion(), userKey)).ifPresent(u -> {
                u.setTags(tags);
                putUser(u);
            });
        }
    }

    public int countUsers(String serverId) {
        migrateLegacyUsers(currentAccount(), currentRegion(), serverId);
        return (int) userStore.scanForAccount(currentAccount(),
                k -> k.startsWith(scopedKey(currentRegion(), serverId) + "/")).stream().count();
    }

    private Optional<Server> findServer(String serverId) {
        String accountId = currentAccount();
        String region = currentRegion();
        return OldNameKeys.find(serverStore, accountId, scopedKey(region, serverId), serverId,
                Server::getServerId, server -> owns(server, accountId, region), true);
    }

    private Optional<User> findUser(String serverId, String userName) {
        String accountId = currentAccount();
        String region = currentRegion();
        String key = userKey(serverId, userName);
        return userStore.getForAccountMigratingLegacyKeys(accountId, scopedKey(region, key),
                List.of(key), user -> owns(user, accountId, region));
    }

    private void migrateLegacyServers(String account, String region) {
        for (Server server : serverStore.scanUnscopedLegacy(value -> owns(value, account, region))) {
            migrateServer(server, account, region);
        }
        for (String key : serverStore.keysForAccount(account)) {
            if (key.contains("/")) {
                continue;
            }
            serverStore.getForAccount(account, key)
                    .filter(value -> owns(value, account, region))
                    .ifPresent(value -> migrateServer(value, account, region));
        }
    }

    private void migrateServer(Server server, String account, String region) {
        String key = server.getServerId();
        serverStore.getForAccountMigratingLegacyKeys(account, scopedKey(region, key), List.of(key),
                value -> owns(value, account, region)).ifPresent(value ->
                serverStore.putForAccount(account, scopedKey(region, key), value));
    }

    private void migrateLegacyUsers(String account, String region, String serverId) {
        for (User user : userStore.scanUnscopedLegacy(value -> owns(value, account, region)
                && userMatchesServer(value, serverId))) {
            migrateUser(user, account, region, serverId);
        }
        for (String key : userStore.keysForAccount(account)) {
            if (key.contains("/") && key.startsWith(region + "/")) {
                continue;
            }
            userStore.getForAccount(account, key)
                    .filter(value -> owns(value, account, region) && userMatchesServer(value, serverId))
                    .ifPresent(value -> migrateUser(value, account, region, serverId));
        }
    }

    private void migrateUser(User user, String account, String region, String serverId) {
        String key = userKey(serverId, user.getUserName());
        userStore.getForAccountMigratingLegacyKeys(account, scopedKey(region, key), List.of(key),
                value -> owns(value, account, region)).ifPresent(value ->
                userStore.putForAccount(account, scopedKey(region, key), value));
    }

    private static boolean userMatchesServer(User user, String serverId) {
        try {
            return AwsArnUtils.parse(user.getArn()).resource().equals(TransferResourceType.USER.prefix() + serverId + "/" + user.getUserName());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Map<String, String> storedTags(String key) {
        String account = currentAccount();
        String scoped = scopedKey(currentRegion(), key);
        Map<String, String> merged = new HashMap<>(tagStore.getForAccount(account, scoped)
                .orElseGet(HashMap::new));
        tagStore.getForAccount(account, key).ifPresent(merged::putAll);
        if (!merged.isEmpty()) {
            tagStore.putForAccount(account, scoped, merged);
        }
        return tagStore.getForAccountMigratingLegacyKeys(account, scoped, List.of(key), ignored -> true)
                .orElseGet(HashMap::new);
    }

    private Optional<Map<String, String>> resourceTags(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        if (resource.startsWith(TransferResourceType.SERVER.prefix())) {
            return Optional.ofNullable(getServer(resource.substring(TransferResourceType.SERVER.prefix().length())).getTags());
        }
        String[] parts = resource.substring(TransferResourceType.USER.prefix().length()).split("/", 2);
        return Optional.ofNullable(getUser(parts[0], parts[1]).getTags());
    }

    private void putServer(Server server) {
        serverStore.putForAccount(currentAccount(), scopedKey(regionOf(server), server.getServerId()), server);
    }

    private void deleteServerRecord(Server server) {
        String serverId = server.getServerId();
        serverStore.deleteForAccount(currentAccount(), scopedKey(regionOf(server), serverId));
        tagStore.deleteForAccount(currentAccount(), scopedKey(regionOf(server), TransferResourceType.SERVER.prefix() + serverId));
        tagStore.deleteForAccount(currentAccount(), TransferResourceType.SERVER.prefix() + serverId);
    }

    private void putUser(User user) {
        String[] resource = userResourceParts(user);
        userStore.putForAccount(currentAccount(), scopedKey(regionOf(user), userKey(resource[0], resource[1])), user);
    }

    private void deleteUserRecord(User user) {
        String[] resource = userResourceParts(user);
        String key = userKey(resource[0], resource[1]);
        userStore.deleteForAccount(currentAccount(), scopedKey(regionOf(user), key));
        tagStore.deleteForAccount(currentAccount(), scopedKey(regionOf(user), TransferResourceType.USER.prefix() + key));
        userStore.deleteForAccount(currentAccount(), key);
        tagStore.deleteForAccount(currentAccount(), TransferResourceType.USER.prefix() + key);
    }

    private void putTags(String key, Map<String, String> tags) {
        tagStore.putForAccount(currentAccount(), scopedKey(currentRegion(), key), new HashMap<>(tags));
    }

    private String currentAccount() {
        return regionResolver.getAccountId();
    }

    private String currentRegion() {
        return regionResolver.getRegion();
    }

    private static String scopedKey(String region, String key) {
        return region + "/" + key;
    }

    private static String userKey(String serverId, String userName) {
        return serverId + "/" + userName;
    }

    private static boolean owns(Server server, String accountId, String region) {
        return ownsArn(server.getArn(), accountId, region);
    }

    private static boolean owns(User user, String accountId, String region) {
        return ownsArn(user.getArn(), accountId, region);
    }

    private static boolean ownsArn(String arn, String accountId, String region) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return "transfer".equals(parsed.service())
                    && accountId.equals(parsed.accountId())
                    && region.equals(parsed.region());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String regionOf(Server server) {
        return parseRegion(server.getArn());
    }

    private static String regionOf(User user) {
        return parseRegion(user.getArn());
    }

    private static String parseRegion(String arn) {
        try {
            return AwsArnUtils.parse(arn).region();
        } catch (IllegalArgumentException e) {
            throw new AwsException("ResourceNotFoundException", "Persisted Transfer resource has an invalid ARN.", 404);
        }
    }

    private static String[] userResourceParts(User user) {
        try {
            String resource = AwsArnUtils.parse(user.getArn()).resource();
            String[] parts = resource.startsWith(TransferResourceType.USER.prefix())
                    ? resource.substring(TransferResourceType.USER.prefix().length()).split("/", 2)
                    : new String[0];
            if (parts.length == 2) {
                return parts;
            }
        } catch (IllegalArgumentException ignored) {
            // Convert corrupt persisted records into the AWS resource error below.
        }
        throw new AwsException("ResourceNotFoundException", "Persisted Transfer user has an invalid ARN.", 404);
    }
}
