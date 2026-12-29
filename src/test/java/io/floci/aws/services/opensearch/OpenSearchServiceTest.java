package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.OpenSearchServiceConfig.EndpointStrategy;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.DomainEndpointOptions;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.EncryptionAtRestOptions;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.services.opensearch.model.OpenSearchPackage;
import io.floci.aws.services.opensearch.model.VolumeOwnership;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testing.StateResets;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A domain stays {@code Processing=true} until the readiness poller flips it. Mock mode and a
 * Floci with no reachable Docker daemon report {@code Processing=false} from the first read.
 *
 * <p>Domains are scoped to an account and a region: the same name can exist in two regions,
 * and describe, update, delete and list only ever see the caller's region.
 */
class OpenSearchServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String US_EAST_1 = "us-east-1";
    private static final String EU_WEST_1 = "eu-west-1";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/LambdaRole";

    private OpenSearchService service;
    private EmulatorConfig config;
    private AccountAwareStorageBackend<Domain> domainStore;
    private OpenSearchDomainManager domainManager;
    private OpenSearchSettingAccess settingAccess;
    private OpenSearchDomainKeys keys;
    private OpenSearchConnectionStore connections;
    private OpenSearchPackageStore packages;
    private RegionResolver regionResolver;
    private EmulatorConfig.OpenSearchServiceConfig osConfig;
    private EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig fineGrainedAccessControl;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        domainManager = mock(OpenSearchDomainManager.class);
        settingAccess = mock(OpenSearchSettingAccess.class);
        keys = mock(OpenSearchDomainKeys.class);
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        osConfig = mock(EmulatorConfig.OpenSearchServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.opensearch()).thenReturn(osConfig);
        when(osConfig.mock()).thenReturn(false);
        fineGrainedAccessControl = mock(EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig.class);
        when(osConfig.fineGrainedAccessControl()).thenReturn(fineGrainedAccessControl);

        regionResolver = new RegionResolver(US_EAST_1, ACCOUNT);
        domainStore = Mockito.spy(AccountAwareStorageBackend.<Domain>inMemory(ACCOUNT));
        connections = new OpenSearchConnectionStore(new InMemoryStorageFactory(ACCOUNT));
        packages = new OpenSearchPackageStore(new InMemoryStorageFactory(ACCOUNT));
        service = new OpenSearchService(domainStore, config, regionResolver, domainManager, settingAccess, keys,
                connections, packages);
    }

    // Catches: a domain stored under a key its caller may not use, or an update that gives a domain one.
    @Test
    void aDomainIsGivenOnlyAKeyItsCallerMayUse() {
        Caller caller = Caller.role("arn:aws:iam::" + ACCOUNT + ":role/search");
        AwsException refusal = new AwsException("AccessDeniedException", "not authorized", 403);
        String arn = "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/keyed";
        Mockito.doThrow(refusal).when(keys).requireUsable("CreateDomain", caller, "alias/refused", arn);
        Mockito.doThrow(refusal).when(keys).requireUsable("UpdateDomainConfig", caller, "alias/refused", arn);

        assertSame(refusal, assertThrows(AwsException.class, () -> createKeyed("alias/refused", caller)));
        assertThrows(AwsException.class, () -> service.describeDomain("keyed", US_EAST_1));
        createKeyed("alias/search", caller);
        Mockito.verify(keys).requireUsable("CreateDomain", caller, "alias/search", arn);

        for (boolean dryRun : List.of(true, false)) {
            assertSame(refusal, assertThrows(AwsException.class,
                    () -> updateKeyed(encrypted(true, "alias/refused"), dryRun, caller)));
        }
        assertEquals("alias/search",
                service.describeDomain("keyed", US_EAST_1).getEncryptionAtRestOptions().getKmsKeyId());
    }

    // Catches: a key asked for again where the domain has it, or one asked for that the domain isn't encrypted with;
    // a key that comes back into use without being asked for.
    @Test
    void anUpdateAsksOnlyForAKeyTheDomainIsNotEncryptedWithYet() {
        Caller caller = Caller.role("arn:aws:iam::" + ACCOUNT + ":role/search");
        createKeyed("alias/search", caller);
        Mockito.clearInvocations(keys);
        updateKeyed(encrypted(true, "alias/search"), false, caller);
        updateKeyed(null, false, caller);
        updateKeyed(encrypted(true, null), false, caller);
        updateKeyed(encrypted(false, "alias/search"), false, caller);
        Mockito.verifyNoInteractions(keys);

        updateKeyed(encrypted(true, "alias/search"), false, caller);
        Mockito.verify(keys).requireUsable("UpdateDomainConfig", caller, "alias/search",
                "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/keyed");
    }

    private void createKeyed(String key, Caller caller) {
        service.createDomain("keyed", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, null, encrypted(true, key), null, null), US_EAST_1, caller);
    }

    private void updateKeyed(EncryptionAtRestOptions encryption, boolean dryRun, Caller caller) {
        service.updateDomainConfig("keyed", null, null, null, null,
                new OpenSearchService.DomainOptions(null, null, encryption, null, null), US_EAST_1, dryRun, caller);
    }

    private static EncryptionAtRestOptions encrypted(boolean enabled, String key) {
        EncryptionAtRestOptions options = new EncryptionAtRestOptions();
        options.setEnabled(enabled);
        options.setKmsKeyId(key);
        return options;
    }

    @Test
    void anOptedInFineGrainedDomainKeepsOnlyItsMasterUserAndItsPasswordsHash() {
        when(fineGrainedAccessControl.enabled()).thenReturn(true);

        Domain domain = service.createDomain("secured", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, fineGrained("Master-Pass1!"), null, null, null), US_EAST_1);

        assertEquals("master", domain.getSecurityPluginMasterUser());
        assertTrue(OpenBSDBCrypt.checkPassword(domain.getMasterUserPasswordHash(), "Master-Pass1!".toCharArray()));
        assertNull(domain.getAdvancedSecurityOptions().getMasterUserOptions().getMasterUserPassword());
        assertEquals(32, Base64.getDecoder().decode(domain.getSecurityPluginSigningKey()).length,
                "the key its SigV4 front signs with");
        assertNull(domain.getSecurityPluginMasterArn());

        String hash = domain.getMasterUserPasswordHash();
        String signingKey = domain.getSecurityPluginSigningKey();
        service.updateDomainConfig("secured", null, null, null, null,
                new OpenSearchService.DomainOptions(null, fineGrained("Other-Pass2!"), null, null, null), US_EAST_1);
        Domain updated = service.describeDomain("secured", US_EAST_1);
        assertEquals(hash, updated.getMasterUserPasswordHash(), "the plugin's user database is written once");
        assertEquals(signingKey, updated.getSecurityPluginSigningKey());
        assertEquals("master", updated.getSecurityPluginMasterUser());
        assertNull(updated.getAdvancedSecurityOptions().getMasterUserOptions().getMasterUserPassword());

        AdvancedSecurityOptions withoutMaster = new AdvancedSecurityOptions();
        withoutMaster.setEnabled(true);
        service.updateDomainConfig("secured", null, null, null, null,
                new OpenSearchService.DomainOptions(null, withoutMaster, null, null, null), US_EAST_1);
        assertEquals("master", service.describeDomain("secured", US_EAST_1).getSecurityPluginMasterUser(),
                "an update that leaves MasterUserOptions out keeps the plugin's master user");
    }

    /** A setting the domain did not have goes, which an UpdateDomainConfig that leaves it out does not do. */
    @Test
    void aRestoredDomainHasNoSettingThatItDidNotHave() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        OpenSearchService.DomainOptions none = new OpenSearchService.DomainOptions(null, null, null, null, null);
        service.createDomain("undone", "OpenSearch_2.19", null, null, null, null, none, US_EAST_1);
        AdvancedSecurityOptions fineGrained = new AdvancedSecurityOptions();
        fineGrained.setEnabled(true);
        ClusterConfig three = new ClusterConfig();
        three.setInstanceCount(3);
        service.updateDomainConfig("undone", null, three, null, policy, new OpenSearchService.DomainOptions(null,
                fineGrained, null, null, null, Map.of("override_main_response_version", "true"), null, null, null,
                Map.of()), US_EAST_1);
        service.updateDomainConfig("undone", null, null, null, null, none, US_EAST_1);
        assertEquals(policy, service.describeDomain("undone", US_EAST_1).getAccessPolicies());

        service.restoreDomainConfig("undone", "OpenSearch_2.17", new ClusterConfig(), new EbsOptions(), null, none,
                US_EAST_1);

        Domain restored = service.describeDomain("undone", US_EAST_1);
        assertEquals("OpenSearch_2.17", restored.getEngineVersion());
        assertNull(restored.getAccessPolicies());
        assertNull(restored.getAdvancedSecurityOptions());
        assertEquals(Map.of(), restored.getAdvancedOptions());
        assertEquals(new ClusterConfig().getInstanceCount(), restored.getClusterConfig().getInstanceCount());
    }

    // Catches: a stack's rollback that turns off the encryption a cross-cluster connection made since needs.
    @Test
    void aRestoredDomainKeepsWhatItsConnectionNeeds() {
        OpenSearchService.DomainOptions none = new OpenSearchService.DomainOptions(null, null, null, null, null);
        AdvancedSecurityOptions fineGrained = new AdvancedSecurityOptions();
        fineGrained.setEnabled(true);
        NodeToNodeEncryptionOptions encryption = new NodeToNodeEncryptionOptions();
        encryption.setEnabled(true);
        OpenSearchService.DomainOptions secured =
                new OpenSearchService.DomainOptions(null, fineGrained, null, encryption, null);
        service.createDomain("connected", "OpenSearch_2.19", null, null, null, null, secured, US_EAST_1);
        service.createDomain("peer", "OpenSearch_2.17", null, null, null, null, secured, US_EAST_1);
        CrossClusterConnection.Side active = new CrossClusterConnection.Side(CrossClusterConnection.ACTIVE, null);
        CrossClusterConnection connection = new CrossClusterConnection("cs-1", "peer", "DIRECT", "ENABLED", null,
                new CrossClusterConnection.Peer(ACCOUNT, "connected", US_EAST_1),
                new CrossClusterConnection.Peer(ACCOUNT, "peer", US_EAST_1), active, active);
        connections.put(connection);

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> restore("OpenSearch_2.19", none)).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> restore("OpenSearch_2.15", secured)).getErrorCode());
        Domain kept = service.describeDomain("connected", US_EAST_1);
        assertEquals("OpenSearch_2.19", kept.getEngineVersion());
        assertTrue(kept.getNodeToNodeEncryptionOptions().isEnabled());

        restore("OpenSearch_2.17", secured);
        connections.delete(connection);
        restore("OpenSearch_2.15", none);
        assertNull(service.describeDomain("connected", US_EAST_1).getNodeToNodeEncryptionOptions());
    }

    // Catches: a stack's rollback that turns off what a custom plugin associated since needs, or that leaves the domain
    // with the plugin's package for another engine version.
    @Test
    void aRestoredDomainKeepsWhatItsPluginNeeds() {
        OpenSearchService.DomainOptions none = new OpenSearchService.DomainOptions(null, null, null, null, null);
        NodeToNodeEncryptionOptions encryption = new NodeToNodeEncryptionOptions();
        encryption.setEnabled(true);
        DomainEndpointOptions https = new DomainEndpointOptions();
        https.setEnforceHttps(true);
        OpenSearchService.DomainOptions secured =
                new OpenSearchService.DomainOptions(null, null, encrypted(true, null), encryption, https);
        service.createDomain("connected", "OpenSearch_2.19", null, null, null, null, secured, US_EAST_1);
        packages.put(plugin("F1", "OpenSearch_2.19",
                Map.of("connected", new OpenSearchPackage.Association(1, 0, null, null, null))));

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> restore("OpenSearch_2.19", none)).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> restore("OpenSearch_2.17", secured)).getErrorCode());
        Domain kept = service.describeDomain("connected", US_EAST_1);
        assertEquals("OpenSearch_2.19", kept.getEngineVersion());
        assertTrue(kept.getDomainEndpointOptions().isEnforceHttps());

        packages.put(plugin("F2", "OpenSearch_2.17", Map.of()));
        restore("OpenSearch_2.17", secured);
        assertEquals(List.of("F2"), packages.plugins(ACCOUNT, US_EAST_1, "connected").stream()
                .map(OpenSearchPackage::id).toList());
    }

    private static OpenSearchPackage plugin(String id, String engineVersion,
                                            Map<String, OpenSearchPackage.Association> associations) {
        return new OpenSearchPackage(id, "example", OpenSearchPackage.PLUGIN, null, engineVersion, ACCOUNT, US_EAST_1,
                0, 0, null, null, List.of(new OpenSearchPackage.Version(1, null, 0, null, null)), associations, null);
    }

    private void restore(String version, OpenSearchService.DomainOptions options) {
        service.restoreDomainConfig("connected", version, new ClusterConfig(), new EbsOptions(), null, options,
                US_EAST_1);
    }

    @Test
    void aDomainReportsTheEndpointTheStrategyAsksForOnceItHasOne() {
        Domain domain = service.createDomain("logs", "OpenSearch_2.19", null, null, null, null, null, US_EAST_1);
        when(domainManager.clientEndpoint(domain)).thenReturn("http://floci:9400");

        assertEquals("floci:9400", service.endpointHost(domain));
        when(osConfig.endpointStrategy()).thenReturn(EndpointStrategy.AWS);
        OpenSearchService inAwssForm = new OpenSearchService(domainStore, config, new RegionResolver(US_EAST_1, ACCOUNT),
                domainManager, settingAccess, keys, connections, packages);
        assertEquals(OpenSearchDomainHost.of(domain), inAwssForm.endpointHost(domain));

        for (OpenSearchService either : List.of(service, inAwssForm)) {
            when(domainManager.clientEndpoint(domain)).thenReturn("");
            assertEquals("", either.endpointHost(domain), "a domain that still starts has no endpoint");
            when(domainManager.clientEndpoint(domain)).thenReturn(null);
            assertEquals("", either.endpointHost(domain));
        }
    }

    @Test
    void aRequestsHostFindsItsDomainByNameAndByIdWhereTwoAccountsHaveOne() {
        Domain own = service.createDomain("logs", "OpenSearch_2.19", null, null, null, null, null, US_EAST_1);
        OpenSearchDomainHost ownHost = OpenSearchDomainHost.parse(OpenSearchDomainHost.of(own)).orElseThrow();
        OpenSearchDomainHost copiedFromAws = OpenSearchDomainHost
                .parse("search-logs-abcdefghijklmnopqrstuvwxyz.us-east-1.es.amazonaws.com").orElseThrow();

        assertEquals(own.getArn(), service.findDomainByHost(ownHost).orElseThrow().getArn());
        assertEquals(own.getArn(), service.findDomainByHost(copiedFromAws).orElseThrow().getArn());
        assertTrue(service.findDomainByHost(new OpenSearchDomainHost("logs", ownHost.id(), EU_WEST_1)).isEmpty());

        Domain foreign = new Domain();
        foreign.setDomainName("logs");
        foreign.setArn("arn:aws:es:us-east-1:" + OTHER_ACCOUNT + ":domain/logs");
        domainStore.putForAccount(OTHER_ACCOUNT, "us-east-1::logs", foreign);
        OpenSearchDomainHost foreignHost = OpenSearchDomainHost.parse(OpenSearchDomainHost.of(foreign)).orElseThrow();
        assertEquals(own.getArn(), service.findDomainByHost(ownHost).orElseThrow().getArn());
        assertEquals(foreign.getArn(), service.findDomainByHost(foreignHost).orElseThrow().getArn());
        assertTrue(service.findDomainByHost(copiedFromAws).isEmpty(), "nothing tells whose it is");

        foreign.setDeleted(true);
        domainStore.putForAccount(OTHER_ACCOUNT, "us-east-1::logs", foreign);
        assertEquals(own.getArn(), service.findDomainByHost(copiedFromAws).orElseThrow().getArn());
        assertTrue(service.findDomainByHost(foreignHost).isEmpty(), "the only domain of that name is another account's");
    }

    @Test
    void aDomainWithAChosenIdAnswersAtTheAddressThatAClientKnows() {
        OpenSearchService chosen = withDomainIds(ACCOUNT + "/us-east-1/logs=abcdefghijklmnopqrstuvwxyz",
                OTHER_ACCOUNT + "/us-east-1/logs=zyxwvutsrqponmlkjihgfedcba");
        Domain own = chosen.createDomain("logs", "OpenSearch_2.19", null, null, null, null, null, US_EAST_1);
        String address = "search-logs-abcdefghijklmnopqrstuvwxyz.us-east-1.es.amazonaws.com";
        OpenSearchDomainHost host = OpenSearchDomainHost.parse(address).orElseThrow();
        OpenSearchDomainHost another = OpenSearchDomainHost
                .parse("search-logs-zyxwvutsrqponmlkjihgfedcba.us-east-1.es.amazonaws.com").orElseThrow();

        assertEquals(address, OpenSearchDomainHost.of(own));
        assertEquals(own.getArn(), chosen.findDomainByHost(host).orElseThrow().getArn());
        assertTrue(chosen.findDomainByHost(another).isEmpty(), "the address of a domain that is not there yet");

        Domain foreign = new Domain();
        foreign.setDomainName("logs");
        foreign.setArn("arn:aws:es:us-east-1:" + OTHER_ACCOUNT + ":domain/logs");
        foreign.setHostId(another.id());
        domainStore.putForAccount(OTHER_ACCOUNT, "us-east-1::logs", foreign);
        assertEquals(own.getArn(), chosen.findDomainByHost(host).orElseThrow().getArn());
        assertEquals(foreign.getArn(), chosen.findDomainByHost(another).orElseThrow().getArn());
    }

    // Catches: a client of one account's domain that reaches the domain another account has under the same name.
    @Test
    void anIdChosenForAnotherAccountsDomainNeverLeadsToTheOnlyOneOfItsName() {
        OpenSearchService chosen = withDomainIds(OTHER_ACCOUNT + "/us-east-1/logs=zyxwvutsrqponmlkjihgfedcba");
        Domain own = chosen.createDomain("logs", "OpenSearch_2.19", null, null, null, null, null, US_EAST_1);

        assertTrue(chosen.findDomainByHost(OpenSearchDomainHost
                .parse("search-logs-zyxwvutsrqponmlkjihgfedcba.us-east-1.es.amazonaws.com").orElseThrow()).isEmpty());
        assertEquals(own.getArn(), chosen.findDomainByHost(OpenSearchDomainHost
                .parse("search-logs-abcdefghijklmnopqrstuvwxyz.us-east-1.es.amazonaws.com").orElseThrow())
                .orElseThrow().getArn());
    }

    @Test
    void anIdThatAwsWouldNotGiveOrThatTwoDomainsWouldHaveIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> withDomainIds(ACCOUNT + "/us-east-1/logs=00short"));
        assertThrows(IllegalArgumentException.class, () -> withDomainIds(
                ACCOUNT + "/us-east-1/logs=abcdefghijklmnopqrstuvwxyz",
                OTHER_ACCOUNT + "/us-east-1/logs=abcdefghijklmnopqrstuvwxyz"));
    }

    private OpenSearchService withDomainIds(String... entries) {
        when(osConfig.domainIds()).thenReturn(Optional.of(List.of(entries)));
        return new OpenSearchService(domainStore, config, new RegionResolver(US_EAST_1, ACCOUNT), domainManager,
                settingAccess, keys, connections, packages);
    }

    @Test
    void withoutTheOptInADomainKeepsNoTraceOfItsMasterPassword() {
        Domain domain = service.createDomain("open", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, fineGrained("Master-Pass1!"), null, null, null), US_EAST_1);

        assertNull(domain.getSecurityPluginMasterUser());
        assertNull(domain.getMasterUserPasswordHash());
        assertNull(domain.getSecurityPluginSigningKey());
        assertNull(domain.getAdvancedSecurityOptions().getMasterUserOptions().getMasterUserPassword());

        Domain iamMaster = service.createDomain("open-iam", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, iamMaster(ROLE_ARN), null, null, null), US_EAST_1);
        assertNull(iamMaster.getSecurityPluginMasterArn());
        assertNull(iamMaster.getSecurityPluginSigningKey());
    }

    @Test
    void anOptedInDomainWithAnIamMasterKeepsItsArnAndTheKeyItsFrontSignsWith() {
        when(fineGrainedAccessControl.enabled()).thenReturn(true);

        Domain domain = service.createDomain("iam-secured", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, iamMaster(ROLE_ARN), null, null, null), US_EAST_1);

        assertEquals(ROLE_ARN, domain.getSecurityPluginMasterArn());
        assertEquals(32, Base64.getDecoder().decode(domain.getSecurityPluginSigningKey()).length);
        assertNull(domain.getSecurityPluginMasterUser());
        assertNull(domain.getMasterUserPasswordHash());
        assertTrue(OpenSearchSecurityPlugin.hasFront(domain));

        service.updateDomainConfig("iam-secured", null, null, null, null, new OpenSearchService.DomainOptions(null,
                iamMaster("arn:aws:iam::000000000000:role/Other"), null, null, null), US_EAST_1);
        assertEquals(ROLE_ARN, service.describeDomain("iam-secured", US_EAST_1).getSecurityPluginMasterArn(),
                "the plugin's role mappings are written once");
    }

    @Test
    void anOptedInDomainWithoutAMasterPasswordIsCreatedWithNothingForThePluginToStartFrom() {
        when(fineGrainedAccessControl.enabled()).thenReturn(true);

        Domain domain = service.createDomain("nopassword", "OpenSearch_2.19", null, null, null, null,
                new OpenSearchService.DomainOptions(null, fineGrained(null), null, null, null), US_EAST_1);

        assertTrue(domain.getAdvancedSecurityOptions().isEnabled());
        assertNull(domain.getSecurityPluginMasterUser());
        assertNull(domain.getMasterUserPasswordHash());
        assertNull(domain.getSecurityPluginSigningKey());
    }

    @Test
    void createDomainKeepsProcessingTrueWhileContainerStarts() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);

        Domain domain = service.createDomain("docker-domain", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        assertTrue(domain.isProcessing(),
                "the readiness poller flips Processing once the container answers");
        assertTrue(service.describeDomain("docker-domain", US_EAST_1).isProcessing());
        verify(domainManager).tryStartDomain(any());
    }

    /**
     * Two concurrent creates of one name start one container: the second is refused as the name
     * already exists, rather than starting a second container whose domain overwrites the first
     * and leaves the first container running with nothing to stop it.
     */
    @Test
    void concurrentCreatesOfOneNameStartOneContainerAndRefuseTheSecond() throws Exception {
        CountDownLatch firstStarting = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarting = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            if (starts.incrementAndGet() == 1) {
                firstStarting.countDown();
                assertTrue(releaseFirst.await(10, TimeUnit.SECONDS), "the test never released the first start");
            } else {
                secondStarting.countDown();
            }
            return true;
        });

        CompletableFuture<Domain> first = CompletableFuture.supplyAsync(() -> service.createDomain(
                "raced-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
        try {
            assertTrue(firstStarting.await(10, TimeUnit.SECONDS), "the first create never started its container");
            CompletableFuture<Domain> second = CompletableFuture.supplyAsync(() -> service.createDomain(
                    "raced-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
            await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(1))
                    .until(() -> secondStarting.getCount() == 0 || second.isDone());
            releaseFirst.countDown();

            first.get(10, TimeUnit.SECONDS);
            ExecutionException refused = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
            AwsException cause = assertInstanceOf(AwsException.class, refused.getCause());
            assertEquals("ResourceAlreadyExistsException", cause.getErrorCode());
            assertEquals(1, starts.get());
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    void duplicateCreateIsRefusedBeforeTheFirstContainerStartReturns() throws Exception {
        CountDownLatch firstStarting = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            firstStarting.countDown();
            assertTrue(releaseFirst.await(10, TimeUnit.SECONDS), "the test never released the first start");
            return true;
        }).thenReturn(true);

        CompletableFuture<Domain> first = CompletableFuture.supplyAsync(() -> service.createDomain(
                "raced-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
        try {
            assertTrue(firstStarting.await(10, TimeUnit.SECONDS), "the first create never started its container");
            AwsException refused = assertThrows(AwsException.class, () -> service.createDomain(
                    "raced-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
            assertEquals("ResourceAlreadyExistsException", refused.getErrorCode());
        } finally {
            releaseFirst.countDown();
        }
        first.get(10, TimeUnit.SECONDS);
        verify(domainManager).tryStartDomain(any());
    }

    private void holdStartOpen(CountDownLatch starting, CountDownLatch release) throws Exception {
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            starting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS), "the test never released the start");
            return true;
        });
    }

    @Test
    void createDomainIsDescribableAndListedWhileItsContainerStarts() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdStartOpen(starting, release);

        CompletableFuture<Domain> create = CompletableFuture.supplyAsync(() -> service.createDomain(
                "starting-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
        try {
            assertTrue(starting.await(10, TimeUnit.SECONDS), "the create never started its container");
            assertTrue(service.describeDomain("starting-domain", US_EAST_1).isProcessing());
            assertTrue(service.findDomain("starting-domain", US_EAST_1).isPresent());
            assertEquals(List.of("starting-domain"), service.listDomainNames(null, US_EAST_1).stream()
                    .map(Domain::getDomainName).toList());
        } finally {
            release.countDown();
        }
        create.get(10, TimeUnit.SECONDS);
        assertTrue(service.describeDomain("starting-domain", US_EAST_1).isProcessing());
    }

    @Test
    void deleteDuringTheStartOfACreateRemovesTheDomainOnceItIsUp() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdStartOpen(starting, release);

        CompletableFuture<Domain> create = CompletableFuture.supplyAsync(() -> service.createDomain(
                "deleted-while-starting", "OpenSearch_2.11", null, null, null, US_EAST_1));
        try {
            assertTrue(starting.await(10, TimeUnit.SECONDS), "the create never started its container");
            service.deleteDomain("deleted-while-starting", US_EAST_1);
        } finally {
            release.countDown();
        }
        create.get(10, TimeUnit.SECONDS);
        assertTrue(service.findDomain("deleted-while-starting", US_EAST_1).isEmpty());
        verify(domainManager).removeDomainContainers(any());
    }

    /**
     * A create whose start shutdown overtook, and whose container Docker then gives up, leaves no domain behind. The
     * caller is refused the create, so a record kept under that name would read as a domain coming up for a client
     * that has none, and come back as one when Floci starts again.
     */
    @Test
    void createWhoseStartShutdownOvertakesLeavesNoDomainBehind() {
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            throw new OpenSearchDomainManager.ShuttingDownException("interrupted-domain");
        });

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class, () -> service.createDomain(
                "interrupted-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));

        assertTrue(service.findDomain("interrupted-domain", US_EAST_1).isEmpty(),
                "a create the caller was refused from still names a domain");
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> service.describeDomain(
                "interrupted-domain", US_EAST_1)).getErrorCode());
        verify(domainManager).removeDomainContainers(any());
        verify(domainManager).removeDomainStorage(any());
    }

    /**
     * A create whose container Docker would not give up keeps its record, marked deleted. The record is the only thing
     * naming that container and its volume, and a domain read as deleted is finished off by the next start rather than
     * coming back up as though its caller had not been refused.
     */
    @Test
    void createWhoseContainerWillNotGoKeepsItsRecordMarkedDeleted() {
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            throw new OpenSearchDomainManager.ShuttingDownException("stuck-domain");
        });
        Mockito.doThrow(new IllegalStateException("Docker kept the container"))
                .when(domainManager).removeDomainContainers(any());

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class, () -> service.createDomain(
                "stuck-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));

        assertTrue(domainStore.getForAccount(ACCOUNT, US_EAST_1 + "::stuck-domain").orElseThrow().isDeleted(),
                "the record naming the container Docker kept");
        assertTrue(service.listDomainNames(null, US_EAST_1).isEmpty(),
                "a create the caller was refused from is listed as a domain");
        verify(domainManager, Mockito.never()).removeDomainStorage(any());
    }

    /**
     * A create whose record went while shutdown refused it leaves that name alone. A container is named for its
     * domain, not for the create that started it, so any domain created under the name since keeps its own: only a
     * container this create holds the ID of can go.
     */
    @Test
    void createWhoseRecordWentLeavesTheContainerNameToWhoeverHoldsIt() {
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            domainStore.deleteForAccount(ACCOUNT, US_EAST_1 + "::reclaimed-domain");
            throw new OpenSearchDomainManager.ShuttingDownException("reclaimed-domain");
        });

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class, () -> service.createDomain(
                "reclaimed-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));

        verify(domainManager, Mockito.never()).removeDomainContainers(any());
        verify(domainManager).stopDomain(any());
    }

    /**
     * The cleanup of a create shutdown interrupted is written while its store still takes writes.
     * {@link OpenSearchShutdownHook} runs the shutdown as a step ahead of the lifecycle's storage shutdown, and the
     * step waits on the create itself rather than on a poll: the create leaves the count it is waited for only once its
     * record is gone, so the write is through before the WAL writer closes. Bean destruction, which is where this
     * cleanup used to run, comes after that step: there the write is refused, the caller reads a storage failure
     * instead of the shutdown refusal it was refused for, and the domain it was refused comes back as one at the next
     * start.
     */
    @Test
    void shutdownWritesTheCleanupOfAnInterruptedCreateBeforeTheStoreCloses() throws Exception {
        when(osConfig.enabled()).thenReturn(true);
        TypeReference<Map<String, Domain>> domains = new TypeReference<>() {};
        StorageBackend<String, Domain> wal = StorageTestBackends.create("wal",
                tempDir.resolve("opensearch-domains.json"), tempDir.resolve("opensearch-domains.wal"),
                domains, 600_000);
        wal.load();
        AccountAwareStorageBackend<Domain> walStore = new AccountAwareStorageBackend<>(wal, null, ACCOUNT);
        OpenSearchService walService = new OpenSearchService(walStore, config, regionResolver, domainManager,
                settingAccess, keys, connections, packages);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch refusing = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            refusing.countDown();
            return null;
        }).when(domainManager).markShuttingDown();
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> {
            // As in startDomain, which takes the lock markShuttingDown holds once its container is up: the create is
            // inside its start, with its record stored, while shutdown runs its steps.
            starting.countDown();
            assertTrue(refusing.await(10, TimeUnit.SECONDS), "shutdown never reached the domain manager");
            throw new OpenSearchDomainManager.ShuttingDownException("wal-domain");
        });
        AtomicReference<Throwable> refusedWith = new AtomicReference<>();
        Thread create = Thread.ofVirtual().start(() -> {
            try {
                walService.createDomain("wal-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);
            } catch (Throwable failure) {
                refusedWith.set(failure);
            }
        });
        assertTrue(starting.await(10, TimeUnit.SECONDS), "the create never started its container");
        OpenSearchShutdownHook hook = new OpenSearchShutdownHook(config, walService);
        assertTrue(hook.shutdownOrder() < ShutdownOrder.STORAGE_SHUTDOWN, "the step runs once storage is closed");

        hook.onShutdown();
        assertTrue(walStore.getForAccount(ACCOUNT, US_EAST_1 + "::wal-domain").isEmpty(),
                "the step ended with the cleanup of the create it refused still to write");
        StorageTestBackends.close(wal);
        create.join(TimeUnit.SECONDS.toMillis(10));
        assertTrue(refusedWith.get() instanceof OpenSearchDomainManager.ShuttingDownException,
                "the caller read " + refusedWith.get() + " instead of the shutdown refusal");

        StorageBackend<String, Domain> reopened = StorageTestBackends.create("wal",
                tempDir.resolve("opensearch-domains.json"), tempDir.resolve("opensearch-domains.wal"),
                domains, 600_000);
        reopened.load();
        try {
            assertTrue(new AccountAwareStorageBackend<Domain>(reopened, null, ACCOUNT)
                    .getForAccount(ACCOUNT, US_EAST_1 + "::wal-domain").isEmpty(),
                    "the create the caller was refused from came back as a domain");
        } finally {
            StorageTestBackends.close(reopened);
        }
    }

    /**
     * The wait is for the creates whose caller waits for its container, not for every start in flight. A domain whose
     * container comes up after its caller was answered owes that caller no cleanup, so shutdown is not held by it:
     * waiting for it would cost every shutdown up to the bound, which is longer than a container stop takes.
     */
    @Test
    void shutdownDoesNotWaitForAStartWhoseCallerWasAlreadyAnswered() throws Exception {
        CountDownLatch downloading = new CountDownLatch(1);
        when(domainManager.needsImagePull(any())).thenReturn(true);
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> downloading.await(30, TimeUnit.SECONDS));
        service.createDomain("pulling-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);

        long startedAt = System.nanoTime();
        service.shutdown();

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) < 2_000,
                "shutdown waited for a start its caller had no part in");
        downloading.countDown();
    }

    @Test
    void readinessPollDoesNotBringBackADomainDeletedWhileItIsChecked() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        service.createDomain("polled-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);
        when(domainManager.isReady(any())).thenAnswer(invocation -> {
            service.deleteDomain("polled-domain", US_EAST_1);
            return true;
        });

        service.pollReadiness();

        assertTrue(service.findDomain("polled-domain", US_EAST_1).isEmpty());
    }

    @Test
    void createDomainAnswersWhileItsImageIsDownloadedAndADeleteMeanwhileRemovesIt() throws Exception {
        CountDownLatch downloaded = new CountDownLatch(1);
        when(domainManager.needsImagePull(any())).thenReturn(true);
        when(domainManager.tryStartDomain(any())).thenAnswer(invocation -> downloaded.await(10, TimeUnit.SECONDS));
        when(domainManager.isReady(any())).thenReturn(true);

        Domain domain = service.createDomain("pulled-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);

        assertTrue(domain.isProcessing());
        service.pollReadiness();
        assertTrue(service.describeDomain("pulled-domain", US_EAST_1).isProcessing(), "nothing runs for it yet");
        service.deleteDomain("pulled-domain", US_EAST_1);
        downloaded.countDown();
        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> service.findDomain("pulled-domain", US_EAST_1).isEmpty());
        verify(domainManager, Mockito.never()).tryRestartDomain(any());
    }

    @Test
    void createDomainWhoseImageCannotBeDownloadedLeavesNoDomain() {
        when(domainManager.needsImagePull(any())).thenReturn(true);
        when(domainManager.tryStartDomain(any())).thenThrow(new IllegalStateException("no such image"));

        service.createDomain("unpulled-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);

        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> service.findDomain("unpulled-domain", US_EAST_1).isEmpty());
        verify(domainManager).removeDomainStorage(any());
    }

    @Test
    void createDomainIsReadyOnceItsImageIsDownloaded() {
        when(domainManager.needsImagePull(any())).thenReturn(true);
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        when(domainManager.isReady(any())).thenReturn(true);

        service.createDomain("pulled-ready", "OpenSearch_2.11", null, null, null, US_EAST_1);

        await().atMost(10, TimeUnit.SECONDS).until(() -> {
            service.pollReadiness();
            return !service.describeDomain("pulled-ready", US_EAST_1).isProcessing();
        });
    }

    @Test
    void createDomainWhoseContainerFailedToStartCanBeRetried() {
        when(domainManager.tryStartDomain(any()))
                .thenThrow(new IllegalStateException("container failed to start"))
                .thenReturn(true);

        assertThrows(IllegalStateException.class, () -> service.createDomain(
                "retried-domain", "OpenSearch_2.11", null, null, null, US_EAST_1));
        Domain domain = service.createDomain("retried-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);

        assertEquals("retried-domain", domain.getDomainName());
    }

    /**
     * The volume name and the ownership marker are persisted at creation, so deletion
     * acts on what was stamped instead of recomputing ownership from whatever
     * configuration holds at delete time.
     */
    @Test
    void createDomainStampsManagedVolumeNameAndOwnership() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);

        Domain domain = service.createDomain("stamped-domain", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        assertEquals(VolumeOwnership.FLOCI_MANAGED, domain.getVolumeOwnership());
        assertTrue(domain.getDockerVolumeName().startsWith("floci-aws-opensearch-"),
                "the stamped name carries the current managed prefix");
    }

    @Test
    void createDomainWithoutDockerDaemonStillSucceedsAndReportsProcessingFalse() {
        // tryStartDomain() returns false when no Docker daemon is reachable. The domain record is
        // metadata, so the create still succeeds and the first describe already reports the
        // terminal state.
        when(domainManager.tryStartDomain(any())).thenReturn(false);

        Domain domain = service.createDomain("no-docker-domain", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        assertFalse(domain.isProcessing());
        assertEquals("no-docker-domain", service.describeDomain("no-docker-domain", US_EAST_1).getDomainName());
        assertFalse(service.describeDomain("no-docker-domain", US_EAST_1).isProcessing());
    }

    @Test
    void mockModeKeepsProcessingFalse() {
        when(osConfig.mock()).thenReturn(true);

        Domain domain = service.createDomain("mock-domain", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        assertFalse(domain.isProcessing());
        verify(domainManager, Mockito.never()).tryStartDomain(any());
    }

    @Test
    void readinessPollerContinuesAfterOneReadinessFailure() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        when(domainManager.isReady(any()))
                .thenThrow(new RuntimeException("temporary readiness failure"))
                .thenReturn(true);

        service.createDomain("ready-recovery", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        service.pollReadiness();
        assertTrue(service.describeDomain("ready-recovery", US_EAST_1).isProcessing());

        service.pollReadiness();
        assertFalse(service.describeDomain("ready-recovery", US_EAST_1).isProcessing());
        verify(domainManager, atLeast(2)).isReady(any());
    }

    @Test
    void shutdownLeavesDomainContainersRunningWhenRetentionIsEnabled() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        when(osConfig.keepRunningOnShutdown()).thenReturn(true);
        service.createDomain("kept-domain", "OpenSearch_2.11", null, null, null, US_EAST_1);

        service.shutdown();

        verify(domainManager, Mockito.never()).stopDomain(any());
    }

    @Test
    void sameNameInTwoRegionsCoexistsAndEachArnCarriesItsRegion() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);

        Domain east = service.createDomain("dual-region", "OpenSearch_2.11", null, null, null, US_EAST_1);
        Domain west = service.createDomain("dual-region", "OpenSearch_2.11", null, null, null, EU_WEST_1);

        assertEquals(AwsArnUtils.Arn.of("es", US_EAST_1, ACCOUNT, "domain/dual-region").toString(),
                east.getArn());
        assertEquals(AwsArnUtils.Arn.of("es", EU_WEST_1, ACCOUNT, "domain/dual-region").toString(),
                west.getArn());
        assertEquals(US_EAST_1, service.describeDomain("dual-region", US_EAST_1).getRegion());
        assertEquals(EU_WEST_1, service.describeDomain("dual-region", EU_WEST_1).getRegion());
    }

    /**
     * IAM's tag lookup reads the tags of the domain whose ARN it is given, as tag calls leave them, a tag call giving
     * the domain a new map rather than changing the one a reader holds, and those of one stored under its name from
     * before keys named the Region, in place, without migrating it; nothing for an ARN of another account or Region, or
     * of no domain.
     */
    /** Tags are an authorization input: a store that refuses the write leaves the tags the next reader sees. */
    /**
     * A tag write that found the domain before it was deleted must not store it again: the write takes the domain's
     * lock, reads the stored domain there, and finds none.
     */
    @Test
    void aTagWriteAfterADeleteDoesNotResurrectTheDomain() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        String arn = service.createDomain("doomed", "OpenSearch_2.11", null, null, Map.of("env", "prod"), US_EAST_1)
                .getArn();
        AtomicBoolean deleted = new AtomicBoolean();
        Mockito.doAnswer(call -> {
            Object found = call.callRealMethod();
            if (deleted.compareAndSet(false, true)) {
                service.deleteDomain("doomed", US_EAST_1);
            }
            return found;
        }).when(domainStore).getForAccountMigratingLegacyKeys(any(), any(), any(), any());

        AwsException gone = assertThrows(AwsException.class, () -> service.addTags(arn, Map.of("extra", "x")));

        assertEquals("ResourceNotFoundException", gone.getErrorCode());
        assertTrue(service.findDomain("doomed", US_EAST_1).isEmpty());
        assertTrue(domainStore.scanAllAccounts().isEmpty());
    }

    /**
     * Every writer of a stored domain takes the lock the tag writers take, so a tag write parked in the store holds
     * each of them back and neither write is lost.
     */
    @Test
    void everyDomainWriterWaitsForATagWriteInFlight() throws Exception {
        waitsForATagWrite(guarded -> guarded.updateDomainConfig("guarded", null, null, null, null,
                OpenSearchService.DomainOptions.EMPTY, US_EAST_1));
        waitsForATagWrite(guarded -> guarded.upgradeDomain("guarded", "OpenSearch_2.13", US_EAST_1));
        waitsForATagWrite(OpenSearchService::pollReadiness);
        assertNull(waitsForATagWrite(guarded -> guarded.deleteDomain("guarded", US_EAST_1)));
    }

    /**
     * Parks a tag write of a domain in the store, asserts {@code writer} waits for it, and returns the stored domain
     * once both are done, null when {@code writer} deleted it.
     */
    private Domain waitsForATagWrite(Consumer<OpenSearchService> writer) throws Exception {
        ParkingStore<Domain> parking = new ParkingStore<>();
        OpenSearchService guarded = new OpenSearchService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT),
                config, new RegionResolver(US_EAST_1, ACCOUNT), domainManager, settingAccess, keys, connections,
                packages);
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        when(domainManager.isReady(any())).thenReturn(true);
        String arn = guarded.createDomain("guarded", "OpenSearch_2.11", null, null, Map.of("owner", "platform"),
                US_EAST_1).getArn();
        parking.parkNextWrite();
        assertOperationWaitsForParkedStore(parking, () -> guarded.addTags(arn, Map.of("env", "dev")),
                () -> writer.accept(guarded));
        return guarded.findDomain("guarded", US_EAST_1).orElse(null);
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsOfADomain() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        Map<String, String> tags = Map.of("owner", "platform", "env", "prod");
        String arn = service.createDomain("tagged", "OpenSearch_2.11", null, null, tags, US_EAST_1).getArn();
        assertEquals(tags, service.storedTags(arn));
        Mockito.doThrow(new IllegalStateException("the store refused the write")).when(domainStore)
                .putForAccount(Mockito.anyString(), Mockito.anyString(), any());

        assertThrows(IllegalStateException.class, () -> service.addTags(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.storedTags(arn));
        assertEquals(tags, service.listTags(arn));
        assertThrows(IllegalStateException.class, () -> service.removeTags(arn, List.of("owner", "env")));
        assertEquals(tags, service.storedTags(arn));
        assertEquals(tags, service.listTags(arn));
    }

    @Test
    void storedTagsAreTheTagsOfTheDomainTheArnNamesAndTaggingPutsANewMap() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        String arn = service.createDomain("tagged", "OpenSearch_2.11", null, null, Map.of("env", "dev"), US_EAST_1)
                .getArn();
        Map<String, String> held = service.listTags(arn);
        service.addTags(arn, Map.of("team", "data"));
        service.removeTags(arn, List.of("env"));
        String legacyArn = AwsArnUtils.Arn.of("es", US_EAST_1, ACCOUNT, "domain/legacy").toString();
        Domain legacy = new Domain();
        legacy.setDomainName("legacy");
        legacy.setArn(legacyArn);
        legacy.setTags(Map.of("tier", "web"));
        domainStore.putForAccount(ACCOUNT, "legacy", legacy);

        assertEquals(Map.of("env", "dev"), held);
        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("tier", "web"), service.storedTags(legacyArn));
        assertTrue(domainStore.getForAccount(ACCOUNT, "legacy").isPresent());
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + ACCOUNT + ":", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + US_EAST_1 + ":", ":" + EU_WEST_1 + ":")));
        assertEquals(Map.of(), service.storedTags(arn + "0"));
        assertEquals(Map.of(), service.storedTags("arn:aws:s3:::tagged"));
    }

    @Test
    void sameNameInTheSameRegionStillConflicts() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        service.createDomain("occupied-name", "OpenSearch_2.11", null, null, null, US_EAST_1);

        AwsException duplicate = assertThrows(AwsException.class, () -> service.createDomain(
                "occupied-name", "OpenSearch_2.11", null, null, null, US_EAST_1));

        assertEquals("ResourceAlreadyExistsException", duplicate.getErrorCode());
    }

    @Test
    void describeFromAnotherRegionDoesNotSeeTheDomain() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        service.createDomain("east-only", "OpenSearch_2.11", null, null, null, US_EAST_1);

        AwsException absent = assertThrows(AwsException.class,
                () -> service.describeDomain("east-only", EU_WEST_1));

        assertEquals("ResourceNotFoundException", absent.getErrorCode());
    }

    @Test
    void updateInOneRegionLeavesTheOtherRegionUntouched() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        service.createDomain("split-update", "OpenSearch_2.11", null, null, null, US_EAST_1);
        service.createDomain("split-update", "OpenSearch_2.11", null, null, null, EU_WEST_1);

        ClusterConfig eastConfig = new ClusterConfig();
        eastConfig.setInstanceCount(5);
        service.updateDomainConfig("split-update", null, eastConfig, null, US_EAST_1);

        assertEquals(5, service.describeDomain("split-update", US_EAST_1).getClusterConfig().getInstanceCount());
        assertEquals(1, service.describeDomain("split-update", EU_WEST_1).getClusterConfig().getInstanceCount());
    }

    @Test
    void deleteInOneRegionLeavesTheOtherRegionIntact() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        service.createDomain("split-delete", "OpenSearch_2.11", null, null, null, US_EAST_1);
        service.createDomain("split-delete", "OpenSearch_2.11", null, null, null, EU_WEST_1);

        Domain deleted = service.deleteDomain("split-delete", US_EAST_1);

        assertTrue(deleted.isDeleted());
        assertThrows(AwsException.class, () -> service.describeDomain("split-delete", US_EAST_1));
        assertEquals(EU_WEST_1, service.describeDomain("split-delete", EU_WEST_1).getRegion());
    }

    @Test
    void listDomainNamesReturnsOnlyTheRequestRegionsDomains() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        service.createDomain("east-listed", "OpenSearch_2.11", null, null, null, US_EAST_1);
        service.createDomain("west-listed", "OpenSearch_2.11", null, null, null, EU_WEST_1);

        List<Domain> east = service.listDomainNames(null, US_EAST_1);
        List<Domain> west = service.listDomainNames(null, EU_WEST_1);

        assertTrue(east.stream().anyMatch(d -> d.getDomainName().equals("east-listed")));
        assertFalse(east.stream().anyMatch(d -> d.getDomainName().equals("west-listed")));
        assertTrue(west.stream().anyMatch(d -> d.getDomainName().equals("west-listed")));
        assertFalse(west.stream().anyMatch(d -> d.getDomainName().equals("east-listed")));
    }

    /**
     * A record persisted before domains were keyed by region sits under the bare name; its ARN,
     * which has always carried the region, decides which region may still see it, and the
     * lookup moves it onto the region-scoped key.
     */
    @Test
    void preRegionScopingRecordResolvesByItsArnRegionAndMigrates() {
        Domain legacy = new Domain();
        legacy.setDomainName("legacy-record");
        legacy.setAccountId(ACCOUNT);
        legacy.setArn(AwsArnUtils.Arn.of("es", US_EAST_1, ACCOUNT, "domain/legacy-record").toString());
        domainStore.putForAccount(ACCOUNT, "legacy-record", legacy);

        Domain resolved = service.describeDomain("legacy-record", US_EAST_1);

        assertEquals(US_EAST_1, AwsArnUtils.parse(resolved.getArn()).region());
        assertFalse(domainStore.keysForAccount(ACCOUNT).contains("legacy-record"),
                "the lookup migrates the bare-name key onto the region-scoped key");
        assertTrue(domainStore.keysForAccount(ACCOUNT).contains(US_EAST_1 + "::legacy-record"));
        assertThrows(AwsException.class, () -> service.describeDomain("legacy-record", EU_WEST_1));
    }

    // Catches: a name taken as the key of another domain, which is then moved from under its own name.
    @Test
    void aNameThatReadsAsTheKeyOfAnotherDomainNamesNone() {
        for (String name : List.of("orders", "a::b")) {
            Domain domain = new Domain();
            domain.setDomainName(name);
            domain.setAccountId(ACCOUNT);
            domain.setArn(AwsArnUtils.Arn.of("es", US_EAST_1, ACCOUNT, "domain/" + name).toString());
            domainStore.putForAccount(ACCOUNT, "orders".equals(name) ? US_EAST_1 + "::orders" : name, domain);
        }

        assertThrows(AwsException.class, () -> service.describeDomain(US_EAST_1 + "::orders", US_EAST_1));
        assertThrows(AwsException.class,
                () -> service.describeDomain(ACCOUNT + "/" + US_EAST_1 + "::orders", US_EAST_1));

        assertEquals("orders", service.describeDomain("orders", US_EAST_1).getDomainName());
        assertEquals("a::b", service.describeDomain("a::b", US_EAST_1).getDomainName());
    }

    /**
     * A pre-scoping record whose ARN names another region is invisible from, and does not
     * collide with, a same-named create in this region.
     */
    @Test
    void preRegionScopingRecordOfAnotherRegionDoesNotConflictWithACreateHere() {
        when(domainManager.tryStartDomain(any())).thenReturn(false);
        Domain legacy = new Domain();
        legacy.setDomainName("legacy-elsewhere");
        legacy.setAccountId(ACCOUNT);
        legacy.setArn(AwsArnUtils.Arn.of("es", EU_WEST_1, ACCOUNT, "domain/legacy-elsewhere").toString());
        domainStore.putForAccount(ACCOUNT, "legacy-elsewhere", legacy);

        Domain created = service.createDomain("legacy-elsewhere", "OpenSearch_2.11",
                null, null, null, US_EAST_1);

        assertEquals(US_EAST_1, AwsArnUtils.parse(created.getArn()).region());
        assertEquals(EU_WEST_1,
                AwsArnUtils.parse(service.describeDomain("legacy-elsewhere", EU_WEST_1).getArn()).region());
    }

    @Test
    void pollerFlipsReadinessUnderTheScopedKey() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        when(domainManager.isReady(any())).thenReturn(true);
        service.createDomain("poller-scoped", "OpenSearch_2.11", null, null, null, EU_WEST_1);

        service.pollReadiness();

        assertFalse(service.describeDomain("poller-scoped", EU_WEST_1).isProcessing());
        assertTrue(domainStore.keysForAccount(ACCOUNT).contains(EU_WEST_1 + "::poller-scoped"));
    }

    /**
     * Each persisted domain, in any account, is processing again at once, and its container starts in the background,
     * in its own account and Region; the poller leaves it alone while its restore runs, and reports it ready after.
     */
    @Test
    void restoringStartsEachDomainsContainerAgain() {
        storedDomain("home", ACCOUNT, US_EAST_1);
        Domain away = storedDomain("away", OTHER_ACCOUNT, EU_WEST_1);
        away.setAccountId(null);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            Domain domain = start.getArgument(0);
            assertTrue(domain.isProcessing());
            // Its record still names the endpoint it had before the restart.
            service.pollReadiness();
            verify(domainManager, Mockito.never()).isReady(
                    Mockito.argThat(polled -> polled != null && polled.getDomainName().equals(domain.getDomainName())));
            domain.setEndpoint("http://new-" + domain.getDomainName() + ":9200");
            return true;
        });

        service.restorePersistedRuntime().join();

        Domain home = domainStore.getForAccount(ACCOUNT, US_EAST_1 + "::home").orElseThrow();
        assertTrue(home.isProcessing());
        assertEquals("http://new-home:9200", home.getEndpoint());
        assertEquals("http://new-away:9200",
                domainStore.getForAccount(OTHER_ACCOUNT, EU_WEST_1 + "::away").orElseThrow().getEndpoint());
        assertTrue(domainStore.getForAccount(ACCOUNT, EU_WEST_1 + "::away").isEmpty(),
                "the record stays in its own account");
        when(domainManager.isReady(any())).thenReturn(true);
        service.pollReadiness();
        assertFalse(domainStore.getForAccount(ACCOUNT, US_EAST_1 + "::home").orElseThrow().isProcessing());
    }

    /**
     * The restore stores the domain as it is stored when it ends, with what the restart set on it: a tag write made
     * while the container started is kept, on a store that hands out copies, as a persistent one does.
     */
    @Test
    void theRestoreKeepsATagWriteMadeWhileTheContainerStarted() {
        InMemoryStorage<String, Domain> copying = new InMemoryStorage<>() {
            @Override
            public synchronized Optional<Domain> get(String key) {
                return super.get(key).map(domain -> JacksonConfig.jsonMapper().convertValue(domain, Domain.class));
            }

            @Override
            public synchronized List<Domain> scan(Predicate<String> keyFilter) {
                return super.scan(keyFilter).stream()
                        .map(domain -> JacksonConfig.jsonMapper().convertValue(domain, Domain.class)).toList();
            }
        };
        AccountAwareStorageBackend<Domain> store = new AccountAwareStorageBackend<>(copying, null, ACCOUNT);
        OpenSearchService restarted = new OpenSearchService(store, config, new RegionResolver(US_EAST_1, ACCOUNT),
                domainManager, settingAccess, keys, connections, packages);
        Domain stored = storedDomain("tagged", ACCOUNT, US_EAST_1);
        stored.setTags(Map.of("owner", "platform"));
        store.putForAccount(ACCOUNT, US_EAST_1 + "::tagged", stored);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            Domain domain = start.getArgument(0);
            domain.setContainerId("new-container");
            restarted.addTags(domain.getArn(), Map.of("env", "dev"));
            return true;
        });

        restarted.restorePersistedRuntime().join();

        Domain restored = store.getForAccount(ACCOUNT, US_EAST_1 + "::tagged").orElseThrow();
        assertEquals(Map.of("owner", "platform", "env", "dev"), restored.getTags());
        assertEquals("new-container", restored.getContainerId());
    }

    /** A domain whose container outlived Floci keeps it, and starts none. */
    @Test
    void aDomainKeepsItsSurvivingContainer() {
        storedDomain("kept", ACCOUNT, US_EAST_1);
        when(domainManager.adoptRunningDomain(any())).thenReturn(true);

        service.restorePersistedRuntime().join();

        verify(domainManager, Mockito.never()).tryRestartDomain(any());
        assertTrue(service.describeDomain("kept", US_EAST_1).isProcessing(), "until the poller sees it answer");
    }

    /** With no Docker daemon reachable, a domain has no container behind it, as one created then has. */
    @Test
    void withNoDockerDaemonADomainReportsNoContainer() {
        storedDomain("no-docker", ACCOUNT, US_EAST_1);
        when(domainManager.tryRestartDomain(any())).thenReturn(false);

        service.restorePersistedRuntime().join();

        Domain domain = service.describeDomain("no-docker", US_EAST_1);
        assertFalse(domain.isProcessing());
        assertTrue(domain.getEndpoint().startsWith("search-no-docker-"), domain.getEndpoint());
    }

    /**
     * A domain whose container cannot start has none behind it, and the failure is thrown once every other domain
     * has been restored.
     */
    @Test
    void aDomainWhoseContainerCannotStartFailsTheRestore() {
        storedDomain("broken", ACCOUNT, US_EAST_1);
        storedDomain("fine", ACCOUNT, US_EAST_1);
        IllegalStateException cause = new IllegalStateException("image not found");
        Mockito.doReturn(true).when(domainManager).tryRestartDomain(any());
        Mockito.doThrow(cause).when(domainManager).tryRestartDomain(
                Mockito.argThat(domain -> domain != null && "broken".equals(domain.getDomainName())));

        CompletionException thrown = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertEquals("Could not restore OpenSearch domain broken of account " + ACCOUNT,
                thrown.getCause().getMessage());
        assertSame(cause, thrown.getCause().getCause());
        Domain broken = service.describeDomain("broken", US_EAST_1);
        assertFalse(broken.isProcessing());
        assertTrue(broken.getEndpoint().startsWith("search-broken-"), broken.getEndpoint());
        assertTrue(service.describeDomain("fine", US_EAST_1).isProcessing());
    }

    /**
     * A domain deleted while its container starts reads Deleted, as AWS reports a domain being deleted, and its name
     * stays taken; once the start is through its container and data go, and so does the domain.
     */
    @Test
    void aDomainDeletedWhileItsContainerStartsIsDeletedOnceTheStartIsThrough() {
        storedDomain("deleted", ACCOUNT, US_EAST_1);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            assertTrue(service.deleteDomain("deleted", US_EAST_1).isDeleted());
            assertTrue(service.describeDomain("deleted", US_EAST_1).isDeleted());
            AwsException again = assertThrows(AwsException.class,
                    () -> service.createDomain("deleted", "OpenSearch_2.11", null, null, null, US_EAST_1));
            assertEquals("ResourceAlreadyExistsException", again.getErrorCode());
            return true;
        });

        service.restorePersistedRuntime().join();

        verify(domainManager).removeDomainContainers(
                Mockito.argThat(domain -> "deleted".equals(domain.getDomainName())));
        verify(domainManager).removeDomainStorage(Mockito.argThat(domain -> "deleted".equals(domain.getDomainName())));
        verify(domainManager, Mockito.never()).stopDomain(any());
        assertTrue(service.findDomain("deleted", US_EAST_1).isEmpty());
        verify(domainManager, Mockito.times(1)).tryRestartDomain(any());
    }

    /** A domain deleted while its container fails to start is still deleted: its data and record go. */
    @Test
    void aDomainDeletedWhileItsContainerFailsToStartIsStillDeleted() {
        storedDomain("doomed", ACCOUNT, US_EAST_1);
        IllegalStateException cause = new IllegalStateException("image not found");
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            service.deleteDomain("doomed", US_EAST_1);
            throw cause;
        });

        CompletionException thrown = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertSame(cause, thrown.getCause().getCause());
        verify(domainManager).removeDomainContainers(any());
        verify(domainManager).removeDomainStorage(any());
        assertTrue(service.findDomain("doomed", US_EAST_1).isEmpty());
    }

    /** A domain deleted while the restore starts another one is not started: its container and data go instead. */
    @Test
    void aDomainDeletedWhileItWaitsIsNotStarted() {
        storedDomain("first", ACCOUNT, US_EAST_1);
        storedDomain("second", ACCOUNT, US_EAST_1);
        List<String> deleted = new ArrayList<>();
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            Domain domain = start.getArgument(0);
            String waiting = "first".equals(domain.getDomainName()) ? "second" : "first";
            service.deleteDomain(waiting, US_EAST_1);
            deleted.add(waiting);
            return true;
        });

        service.restorePersistedRuntime().join();

        verify(domainManager, Mockito.times(1)).tryRestartDomain(any());
        String waiting = deleted.getFirst();
        verify(domainManager).removeDomainContainers(Mockito.argThat(domain -> waiting.equals(domain.getDomainName())));
        assertTrue(service.findDomain(waiting, US_EAST_1).isEmpty());
    }

    /**
     * A domain whose record goes during its restore without a delete of its own is left alone: only the container the
     * restore started goes, and the record is not written back.
     */
    @Test
    void aDomainWhoseRecordGoesDuringItsRestoreIsLeftAlone() {
        storedDomain("vanished", ACCOUNT, US_EAST_1);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            domainStore.deleteForAccount(ACCOUNT, US_EAST_1 + "::vanished");
            return true;
        });

        service.restorePersistedRuntime().join();

        verify(domainManager).stopDomain(Mockito.argThat(domain -> "vanished".equals(domain.getDomainName())));
        verify(domainManager, Mockito.never()).removeDomainContainers(any());
        verify(domainManager, Mockito.never()).removeDomainStorage(any());
        assertTrue(service.findDomain("vanished", US_EAST_1).isEmpty());
    }

    /**
     * A domain created again under the name of one being restored keeps its record: the restore removes only the
     * container it started, not the name, the record or the data.
     */
    @Test
    void aDomainCreatedAgainUnderTheNameKeepsItsRecord() {
        Domain old = storedDomain("again", ACCOUNT, US_EAST_1);
        Domain again = storedDomain("again", ACCOUNT, US_EAST_1);
        domainStore.putForAccount(ACCOUNT, US_EAST_1 + "::again", old);
        again.setCreatedAt(old.getCreatedAt().plusSeconds(60));
        again.setEndpoint("http://new-again:9200");
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            domainStore.putForAccount(ACCOUNT, US_EAST_1 + "::again", again);
            return true;
        });

        service.restorePersistedRuntime().join();

        assertSame(again, domainStore.getForAccount(ACCOUNT, US_EAST_1 + "::again").orElseThrow());
        assertEquals("http://new-again:9200", again.getEndpoint());
        verify(domainManager).stopDomain(old);
        verify(domainManager, Mockito.never()).removeDomainContainers(any());
    }

    /** A domain whose record goes while the restore starts another one is not started. */
    @Test
    void aDomainWhoseRecordGoesWhileItWaitsIsNotStarted() {
        storedDomain("first", ACCOUNT, US_EAST_1);
        storedDomain("second", ACCOUNT, US_EAST_1);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            Domain domain = start.getArgument(0);
            String waiting = "first".equals(domain.getDomainName()) ? "second" : "first";
            domainStore.deleteForAccount(ACCOUNT, US_EAST_1 + "::" + waiting);
            return true;
        });

        service.restorePersistedRuntime().join();

        verify(domainManager, Mockito.times(1)).tryRestartDomain(any());
        verify(domainManager, Mockito.never()).stopDomain(any());
    }

    /** A delete a restore did not live to finish is finished at the next start, which starts nothing for it. */
    @Test
    void aDeleteFlociDidNotLiveToFinishIsFinishedAtTheNextStart() {
        storedDomain("half-deleted", ACCOUNT, US_EAST_1).setDeleted(true);

        service.restorePersistedRuntime().join();

        verify(domainManager).removeDomainContainers(any());
        verify(domainManager).removeDomainStorage(any());
        verify(domainManager, Mockito.never()).tryRestartDomain(any());
        assertTrue(service.findDomain("half-deleted", US_EAST_1).isEmpty());
    }

    /** A deleted domain whose container Docker keeps stays Deleted, naming it, for the next start to remove. */
    @Test
    void aDeletedDomainWhoseContainerDockerKeepsStaysDeleted() {
        storedDomain("kept-deleted", ACCOUNT, US_EAST_1).setDeleted(true);
        IllegalStateException refused = new IllegalStateException("Failed to remove stale container old-id");
        Mockito.doThrow(refused).when(domainManager).removeDomainContainers(any());

        CompletionException thrown = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertSame(refused, thrown.getCause().getCause());
        assertTrue(service.describeDomain("kept-deleted", US_EAST_1).isDeleted());
        verify(domainManager, Mockito.never()).removeDomainStorage(any());
    }

    /**
     * Deleting again a domain whose delete Docker kept the container of removes it the same confirmed way: while
     * Docker still keeps it the domain stays Deleted, and once Docker removes it the domain and its data go.
     */
    @Test
    void aDeleteRetriedAfterDockerKeptTheContainerConfirmsTheRemoval() {
        storedDomain("retried", ACCOUNT, US_EAST_1).setDeleted(true);
        IllegalStateException refused = new IllegalStateException("Failed to remove stale container old-retried");
        Mockito.doThrow(refused).doThrow(refused).doNothing().when(domainManager).removeDomainContainers(any());
        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        assertTrue(service.deleteDomain("retried", US_EAST_1).isDeleted());
        assertTrue(service.describeDomain("retried", US_EAST_1).isDeleted(), "Docker still keeps the container");
        verify(domainManager, Mockito.never()).removeDomainStorage(any());

        service.deleteDomain("retried", US_EAST_1);

        assertTrue(service.findDomain("retried", US_EAST_1).isEmpty());
        verify(domainManager).removeDomainStorage(any());
        verify(domainManager, Mockito.never()).stopDomain(any());
    }

    /**
     * Two retried deletes of one domain run one at a time: the one that waits finds the domain gone, and removes
     * nothing, so it could never remove the container of a domain created again under the name meanwhile.
     */
    @Test
    void retriedDeletesOfOneDomainRunOneAtATime() throws Exception {
        storedDomain("contested", ACCOUNT, US_EAST_1).setDeleted(true);
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch carryOn = new CountDownLatch(1);
        AtomicInteger removals = new AtomicInteger();
        Mockito.doAnswer(remove -> {
            if (removals.getAndIncrement() == 0) {
                removing.countDown();
                assertTrue(carryOn.await(30, TimeUnit.SECONDS));
            }
            return null;
        }).when(domainManager).removeDomainContainers(any());
        Thread first = new Thread(() -> service.deleteDomain("contested", US_EAST_1));
        first.start();
        assertTrue(removing.await(30, TimeUnit.SECONDS));

        Thread second = new Thread(() -> service.deleteDomain("contested", US_EAST_1));
        second.start();
        await().atMost(Duration.ofSeconds(30)).until(() -> second.getState() == Thread.State.BLOCKED
                || second.getState() == Thread.State.TERMINATED);
        carryOn.countDown();
        first.join(30_000);
        second.join(30_000);

        assertEquals(1, removals.get());
        assertTrue(service.findDomain("contested", US_EAST_1).isEmpty());
    }

    /** Once its restore is through, a domain is deleted as any other: its container stopped and its data removed. */
    @Test
    void aDomainIsDeletedAsUsualOnceItsRestoreIsThrough() {
        storedDomain("restored", ACCOUNT, US_EAST_1);
        when(domainManager.tryRestartDomain(any())).thenReturn(true);
        service.restorePersistedRuntime().join();

        service.deleteDomain("restored", US_EAST_1);

        verify(domainManager).stopDomain(Mockito.argThat(domain -> "restored".equals(domain.getDomainName())));
        verify(domainManager, Mockito.never()).removeDomainContainers(any());
        assertTrue(service.findDomain("restored", US_EAST_1).isEmpty());
    }

    /**
     * A shutdown during the restore stops it: domains it has not reached, and one whose start shutdown overtook, are
     * left processing for the next start, and the poller treats them as any other.
     */
    @Test
    void aShutdownDuringTheRestoreLeavesItsDomainsForTheNextStart() {
        storedDomain("waiting", ACCOUNT, US_EAST_1);
        when(domainManager.isShuttingDown()).thenReturn(true);

        service.restorePersistedRuntime().join();

        verify(domainManager, Mockito.never()).tryRestartDomain(any());

        when(domainManager.isShuttingDown()).thenReturn(false);
        when(domainManager.tryRestartDomain(any()))
                .thenThrow(new OpenSearchDomainManager.ShuttingDownException("waiting"));
        service.restorePersistedRuntime().join();

        assertTrue(service.describeDomain("waiting", US_EAST_1).isProcessing());
        service.pollReadiness();
        verify(domainManager).isReady(Mockito.argThat(domain -> "waiting".equals(domain.getDomainName())));
    }

    @Test
    void restoringLeavesMockDomainsAsTheyAre() {
        when(osConfig.mock()).thenReturn(true);
        storedDomain("mocked", ACCOUNT, US_EAST_1);

        service.restorePersistedRuntime().join();

        assertFalse(service.describeDomain("mocked", US_EAST_1).isProcessing());
        Mockito.verifyNoInteractions(domainManager);
    }

    /** Shutdown stops restores and starts before it stops the domains' containers. */
    @Test
    void shutdownStopsStartsBeforeItStopsTheContainers() {
        storedDomain("running", ACCOUNT, US_EAST_1);
        storedDomain("other", ACCOUNT, US_EAST_1);
        // One deleted before, whose container Docker kept.
        Domain deleted = new Domain();
        when(domainManager.unrecordedDomains(Mockito.argThat(recorded -> recorded.size() == 2)))
                .thenReturn(List.of(deleted));
        SideBySideStops stops = new SideBySideStops(3);
        Mockito.doAnswer(stops).when(domainManager).stopDomain(any());

        service.shutdown();

        stops.assertBegunTogether();
        InOrder order = Mockito.inOrder(domainManager);
        order.verify(domainManager).markShuttingDown();
        order.verify(domainManager, Mockito.times(3)).stopDomain(any());
        verify(domainManager).stopDomain(deleted);
    }

    // Catches: a reset that forgets the domains and leaves their containers, fronts and ports behind.
    @Test
    void aResetRemovesEveryAccountsDomainsBeforeTheWipe() {
        when(domainManager.tryStartDomain(any())).thenReturn(true);
        service.createDomain("own", null, null, null, null, US_EAST_1);
        storedDomain("other", OTHER_ACCOUNT, EU_WEST_1);

        reset(() -> {
            verify(domainManager).removeDomainForReset(named("own"));
            verify(domainManager).removeDomainForReset(named("other"));
            verify(domainManager).removeContainersForReset();
            for (Executable change : List.<Executable>of(
                    () -> service.createDomain("late", null, null, null, null, US_EAST_1),
                    () -> service.deleteDomain("own", US_EAST_1))) {
                assertEquals("ServiceUnavailable", assertThrows(AwsException.class, change).getErrorCode());
            }
        });

        assertTrue(domainStore.scanAllAccounts().isEmpty());
        assertTrue(service.createDomain("own", null, null, null, null, US_EAST_1).isProcessing());
    }

    // Catches: a domain forgotten although its container or its volume is still there.
    @Test
    void aDomainThatCannotBeRemovedFailsTheResetAndStaysForTheNextOne() {
        storedDomain("stuck", ACCOUNT, US_EAST_1);
        storedDomain("gone", ACCOUNT, US_EAST_1);
        Mockito.doThrow(new IllegalStateException("volume in use")).doNothing()
                .when(domainManager).removeDomainForReset(named("stuck"));

        assertThrows(IllegalStateException.class, () -> reset(() -> fail("the storage is kept")));

        assertEquals(List.of("stuck"), domainStore.scanAllAccounts().stream().map(Domain::getDomainName).toList());
        reset(() -> { });
        verify(domainManager, Mockito.times(1)).removeDomainForReset(named("gone"));
        verify(domainManager, Mockito.times(2)).removeDomainForReset(named("stuck"));
        assertTrue(domainStore.scanAllAccounts().isEmpty());
    }

    // Catches: a container the restore or a first start brings up after the reset has looked for what to remove.
    @Test
    void aResetIsRefusedWhileDomainsAreStillStarting() throws Exception {
        service.gate = new ResetGate("OpenSearch", Duration.ofMillis(50));
        storedDomain("first", ACCOUNT, US_EAST_1);
        storedDomain("second", OTHER_ACCOUNT, EU_WEST_1);
        CountDownLatch restoring = new CountDownLatch(1);
        CountDownLatch restored = new CountDownLatch(1);
        when(domainManager.tryRestartDomain(any())).thenAnswer(start -> {
            restoring.countDown();
            return restored.await(10, TimeUnit.SECONDS);
        });
        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(restoring.await(10, TimeUnit.SECONDS));
        assertResetIsRefused();
        restored.countDown();
        restore.get(10, TimeUnit.SECONDS);

        CountDownLatch downloaded = new CountDownLatch(1);
        when(domainManager.needsImagePull(any())).thenReturn(true);
        when(domainManager.tryStartDomain(any())).thenAnswer(start -> downloaded.await(10, TimeUnit.SECONDS));
        service.createDomain("pulled", null, null, null, null, US_EAST_1);
        assertResetIsRefused();
        verify(domainManager, Mockito.never()).removeDomainForReset(any());
        downloaded.countDown();
        await().atMost(10, TimeUnit.SECONDS).until(() -> !service.gate.isWorking(ACCOUNT));
        reset(() -> { });

        verify(domainManager, Mockito.times(3)).removeDomainForReset(any());
        assertTrue(domainStore.scanAllAccounts().isEmpty());
    }

    @Test
    void aResetLooksForNoContainersOfMockDomains() {
        when(osConfig.mock()).thenReturn(true);
        service.createDomain("own", null, null, null, null, US_EAST_1);

        reset(() -> { });

        Mockito.verifyNoInteractions(domainManager);
        assertTrue(domainStore.scanAllAccounts().isEmpty());
    }

    // Catches: a purge that takes another account's domains, or a create of the closed account that comes after it.
    @Test
    void aPurgeRemovesTheAccountsDomainsAndRefusesNewOnesUntilAReset() {
        storedDomain("first", ACCOUNT, US_EAST_1);
        storedDomain("second", ACCOUNT, EU_WEST_1);
        storedDomain("other", OTHER_ACCOUNT, EU_WEST_1);
        Mockito.doThrow(new IllegalStateException("daemon busy")).doNothing()
                .when(domainManager).removeDomain(named("first"));

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));
        assertEquals("first", service.describeDomain("first", US_EAST_1).getDomainName());
        service.purgeAccount(ACCOUNT);

        verify(domainManager, Mockito.times(2)).removeDomain(named("first"));
        verify(domainManager, Mockito.times(2)).removeDomain(named("second"));
        verify(domainManager, Mockito.never()).removeDomain(named("other"));
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> service.createDomain("late", null, null, null, null, US_EAST_1)).getErrorCode());
        reset(() -> { });
        assertEquals("late", service.createDomain("late", null, null, null, null, US_EAST_1).getDomainName());
    }

    private void assertResetIsRefused() {
        assertEquals("ServiceUnavailable", assertThrows(AwsException.class,
                () -> reset(() -> fail("the storage is kept"))).getErrorCode());
    }

    private static Domain named(String name) {
        return Mockito.argThat(domain -> domain != null && name.equals(domain.getDomainName()));
    }

    /** Resets the state, with {@code atTheWipe} run before the storage goes. */
    private void reset(Runnable atTheWipe) {
        StorageFactory factory = mock(StorageFactory.class);
        Mockito.doAnswer(wipe -> {
            atTheWipe.run();
            domainStore.clear();
            return null;
        }).when(factory).clearAll(anySet());
        StateResets.reset(factory, service);
    }

    /** A domain stored in {@code account} and {@code region} whose record names the container it ran on. */
    // Catches: a lookup outside a request that reads the request's account instead of the one it is given, so an AMP
    // scraper of one account would collect from another's domain, or miss its own.
    @Test
    void aDomainIsFoundByItsArnInTheAccountGivenRatherThanTheRequests() {
        Domain home = storedDomain("logs", ACCOUNT, US_EAST_1);
        Domain away = storedDomain("logs", OTHER_ACCOUNT, US_EAST_1);

        assertEquals(OTHER_ACCOUNT, service.findDomainForAccount(OTHER_ACCOUNT, away.getArn()).orElseThrow()
                .getAccountId());
        assertEquals(ACCOUNT, service.findDomainForAccount(ACCOUNT, home.getArn()).orElseThrow().getAccountId());
        assertTrue(service.findDomainForAccount(ACCOUNT, away.getArn()).isEmpty(), "another account's ARN");
        assertTrue(service.findDomainForAccount(OTHER_ACCOUNT, home.getArn()).isEmpty(), "another account's ARN");
        assertTrue(service.findDomainByArn(away.getArn()).isEmpty(), "the request's account is " + ACCOUNT);
    }

    private Domain storedDomain(String name, String account, String region) {
        Domain domain = new Domain();
        domain.setDomainName(name);
        domain.setAccountId(account);
        domain.setRegion(region);
        domain.setArn(AwsArnUtils.Arn.of("es", region, account, "domain/" + name).toString());
        domain.setEngineVersion("OpenSearch_2.11");
        domain.setCreatedAt(Instant.parse("2026-11-01T00:00:00Z"));
        domain.setEndpoint("http://172.17.0.2:9200");
        domain.setContainerId("old-" + name);
        domainStore.putForAccount(account, region + "::" + name, domain);
        return domain;
    }

    private static AdvancedSecurityOptions iamMaster(String masterArn) {
        AdvancedSecurityOptions.MasterUserOptions master = new AdvancedSecurityOptions.MasterUserOptions();
        master.setMasterUserArn(masterArn);
        AdvancedSecurityOptions options = new AdvancedSecurityOptions();
        options.setEnabled(true);
        options.setInternalUserDatabaseEnabled(false);
        options.setMasterUserOptions(master);
        return options;
    }

    private static AdvancedSecurityOptions fineGrained(String masterPassword) {
        AdvancedSecurityOptions.MasterUserOptions master = new AdvancedSecurityOptions.MasterUserOptions();
        master.setMasterUserName("master");
        master.setMasterUserPassword(masterPassword);
        AdvancedSecurityOptions options = new AdvancedSecurityOptions();
        options.setEnabled(true);
        options.setInternalUserDatabaseEnabled(true);
        options.setMasterUserOptions(master);
        return options;
    }
}
