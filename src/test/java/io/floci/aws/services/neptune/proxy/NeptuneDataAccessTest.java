package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class NeptuneDataAccessTest {

    static final NeptuneAccess CLUSTER = new NeptuneAccess(true, "000000000000", "us-east-1",
            "cluster-ABCDEFGHIJKLMNOPQRSTUVWXYZ", "1.3.2.1", Set.of("localhost"), 8182);

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final NeptuneDataAccess dataAccess = new NeptuneDataAccess(iamService, enforcement);

    @Test
    void anUpgradeSignedForTheClusterIsLetInAsItsCaller() {
        Map<String, String> headers = new NeptuneTestSigner().sign("GET", "localhost:8182", "/gremlin", null);

        NeptuneDataAccess.Caller caller = assertInstanceOf(NeptuneDataAccess.Caller.class,
                dataAccess.verify(request("GET", "/gremlin", null, headers, null), CLUSTER));

        assertEquals(headers.get("Authorization"), caller.authorization());
    }

    @Test
    void aSignedPostIsCheckedOverItsBody() {
        byte[] body = "{\"gremlin\":\"g.V().count()\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new NeptuneTestSigner().sign("POST", "localhost:8182", "/gremlin", body);

        assertInstanceOf(NeptuneDataAccess.Caller.class,
                dataAccess.verify(request("POST", "/gremlin", null, headers, body), CLUSTER));
        assertInstanceOf(NeptuneDataAccess.Refused.class, dataAccess.verify(request("POST", "/gremlin", null,
                headers, "{\"gremlin\":\"g.V().drop()\"}".getBytes(StandardCharsets.UTF_8)), CLUSTER),
                "a body other than the one signed");
    }

    @Test
    void whatIsNotSignedForThisClusterByAKeyOfItsAccountIsRefusedWithoutRepeatingTheCredentials() {
        NeptuneTestSigner signer = new NeptuneTestSigner();
        Map<String, Map<String, String>> refused = Map.of(
                "unsigned", Map.of("Host", "localhost:8182"),
                "for another service", new NeptuneTestSigner().service("lambda")
                        .sign("GET", "localhost:8182", "/gremlin", null),
                "for another Region", new NeptuneTestSigner().region("eu-west-1")
                        .sign("GET", "localhost:8182", "/gremlin", null),
                "too long ago", new NeptuneTestSigner().signedAt(Instant.now().minus(Duration.ofMinutes(20)))
                        .sign("GET", "localhost:8182", "/gremlin", null),
                "for another host", signer.sign("GET", "elsewhere:8182", "/gremlin", null),
                "for another port", signer.sign("GET", "localhost:8183", "/gremlin", null),
                "with another secret", new NeptuneTestSigner().credentials("test", "wrong", null)
                        .sign("GET", "localhost:8182", "/gremlin", null));

        for (Map.Entry<String, Map<String, String>> request : refused.entrySet()) {
            NeptuneDataAccess.Refused refusal = assertInstanceOf(NeptuneDataAccess.Refused.class,
                    dataAccess.verify(request("GET", "/gremlin", null, request.getValue(), null), CLUSTER),
                    request.getKey());
            String authorization = request.getValue().get("Authorization");
            if (authorization != null) {
                assertFalse(refusal.reason().contains(authorization.substring(authorization.indexOf("Signature="))),
                        "a refusal names no signature");
                assertFalse(refusal.reason().contains("Credential="), "a refusal names no credential");
            }
        }
    }

    @Test
    void theLocalTestKeyIsTakenAsTheClustersAccountsWithoutALookup() {
        // Every account's root to Floci, it is stored in no account, so no lookup would find it.
        assertInstanceOf(NeptuneDataAccess.Caller.class, dataAccess.verify(request("GET", "/gremlin", null,
                new NeptuneTestSigner().sign("GET", "localhost:8182", "/gremlin", null), null), CLUSTER));

        verify(iamService, never()).resolveAccountId(anyString());
    }

    @Test
    void aStoredKeyIsLetInForItsOwnAccountAndRefusedForAnotherHoweverItsPoliciesRead() {
        String keyId = "AKIAEXAMPLESTORED001";
        when(iamService.findSecretKeyInAnyAccount(keyId, null))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("stored-secret", "000000000000")));
        when(iamService.resolveAccountId(keyId)).thenReturn(Optional.of("000000000000"));
        NeptuneTestSigner stored = new NeptuneTestSigner().credentials(keyId, "stored-secret", null);

        assertInstanceOf(NeptuneDataAccess.Caller.class, dataAccess.verify(request("GET", "/gremlin", null,
                stored.sign("GET", "localhost:8182", "/gremlin", null), null), CLUSTER));

        when(iamService.resolveAccountId(keyId)).thenReturn(Optional.of("111111111111"));
        NeptuneDataAccess.Refused refused = assertInstanceOf(NeptuneDataAccess.Refused.class, dataAccess.verify(
                request("GET", "/gremlin", null, stored.sign("GET", "localhost:8182", "/gremlin", null), null),
                CLUSTER));

        assertTrue(refused.reason().contains("another account"), refused.reason());
        assertFalse(refused.reason().contains(keyId), refused.reason());
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void eachQueryActionIsAuthorizedOnTheResourceIdArnWithTheQueryLanguageAndSecureTransport() {
        when(enforcement.signedCallerRefusal(anyString(), eq(NeptuneDataAccess.WRITE), anyString(), anyMap()))
                .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn:aws:iam::000000000000:user/u",
                        null, "User: u is not authorized to perform: neptune-db:WriteDataViaQuery")));
        ArgumentCaptor<Map<String, List<String>>> conditions = ArgumentCaptor.captor();

        Optional<String> refusal = dataAccess.refusal("AWS4-HMAC-SHA256 Credential=test/x", Set.of(
                NeptuneDataAccess.READ, NeptuneDataAccess.WRITE), "Gremlin", "172.17.0.5", CLUSTER);

        assertEquals(Optional.of("User: u is not authorized to perform: neptune-db:WriteDataViaQuery"), refusal);
        verify(enforcement).signedCallerRefusal(eq("AWS4-HMAC-SHA256 Credential=test/x"), eq(NeptuneDataAccess.READ),
                eq("arn:aws:neptune-db:us-east-1:000000000000:cluster-ABCDEFGHIJKLMNOPQRSTUVWXYZ/*"),
                conditions.capture());
        assertEquals(List.of("Gremlin"), conditions.getValue().get("neptune-db:QueryLanguage"));
        assertEquals(List.of("false"), conditions.getValue().get("aws:SecureTransport"));
        assertEquals(List.of("172.17.0.5"), conditions.getValue().get("aws:SourceIp"));
    }

    @Test
    void connectCarriesNoQueryLanguage() {
        ArgumentCaptor<Map<String, List<String>>> conditions = ArgumentCaptor.captor();
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), conditions.capture()))
                .thenReturn(Optional.empty());

        assertEquals(Optional.empty(), dataAccess.refusal("AWS4-HMAC-SHA256 Credential=test/x",
                Set.of(NeptuneDataAccess.CONNECT), "Gremlin", null, CLUSTER));

        assertNull(conditions.getValue().get("neptune-db:QueryLanguage"));
    }

    @Test
    void anEngineBefore120AuthorizesConnectionsAndLaterOnesQueries() {
        NeptuneAccess old = new NeptuneAccess(true, "000000000000", "us-east-1", "cluster-X", "1.1.1.0", Set.of(),
                8182);
        Set<String> query = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE);

        assertEquals(Set.of(NeptuneDataAccess.CONNECT), NeptuneDataAccess.connectionActions(old));
        assertEquals(Set.of(), NeptuneDataAccess.queryActions(query, old));
        for (String version : new String[] {"1.2.0.0", "1.2.1.0", "1.3.2.1", "2.0", null, "latest"}) {
            NeptuneAccess current = new NeptuneAccess(true, "000000000000", "us-east-1", "cluster-X", version,
                    Set.of(), 8182);
            assertEquals(Set.of(), NeptuneDataAccess.connectionActions(current), version);
            assertEquals(query, NeptuneDataAccess.queryActions(query, current), version);
        }
        assertFalse(new NeptuneAccess(true, null, null, null, "1.1.9.9", Set.of(), 0).authorizesQueries());
        assertFalse(new NeptuneAccess(true, null, null, null, "1.0", Set.of(), 0).authorizesQueries());
    }

    @Test
    void aHostNamesTheClusterOnlyWithItsPort() {
        assertTrue(NeptuneDataAccess.namesCluster("localhost:8182", CLUSTER));
        assertTrue(NeptuneDataAccess.namesCluster("LOCALHOST:8182", CLUSTER));
        assertFalse(NeptuneDataAccess.namesCluster("localhost", CLUSTER));
        assertFalse(NeptuneDataAccess.namesCluster("localhost:80", CLUSTER));
        assertFalse(NeptuneDataAccess.namesCluster("127.0.0.1:8182", CLUSTER));
        assertFalse(NeptuneDataAccess.namesCluster("[::1]", CLUSTER));
    }

    private static NeptuneDataAccess.SignedRequest request(String method, String path, String rawQuery,
                                                           Map<String, String> headers, byte[] body) {
        MultiMap map = MultiMap.caseInsensitiveMultiMap();
        headers.forEach(map::add);
        return new NeptuneDataAccess.SignedRequest(method, path, rawQuery, map,
                NeptuneDataAccess.payloadHash(body == null ? new byte[0] : body));
    }
}
