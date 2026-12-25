package io.floci.aws.services.rds;

import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.testing.OlderBuildRecords;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * RDS, DocumentDB, Neptune and ElastiCache store the names of these resources "as a lowercase string": a request
 * naming one in other letters makes, finds and deletes the one in lower case. A resource an older build stored under a
 * name with capitals keeps it, is found and deleted by exactly that name, and stays apart from the one in lower case.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class NamesStoredInLowerCaseIntegrationTest {

    private static final String ACCOUNT = "135792468014";
    private static final String REGION = "us-east-1";

    private final List<Runnable> cleanup = new ArrayList<>();

    @InjectMock
    ElastiCacheContainerManager containers;

    private enum Kind {
        DB_INSTANCE("rds", "DBInstance", "DBInstanceIdentifier", "Engine", "postgres", "DBInstanceClass",
                "db.t3.micro", "AllocatedStorage", "20", "MasterUsername", "dbadmin", "MasterUserPassword",
                "Password12345"),
        DB_CLUSTER("rds", "DBCluster", "DBClusterIdentifier", "Engine", "aurora-postgresql", "MasterUsername",
                "dbadmin", "MasterUserPassword", "Password12345"),
        DB_PARAMETER_GROUP("rds", "DBParameterGroup", "DBParameterGroupName", "DBParameterGroupFamily", "postgres16",
                "Description", "named"),
        DB_CLUSTER_PARAMETER_GROUP("rds", "DBClusterParameterGroup", "DBClusterParameterGroupName",
                "DBParameterGroupFamily", "aurora-postgresql16", "Description", "named"),
        DOCUMENTDB_CLUSTER("docdb", "DBCluster", "DBClusterIdentifier", "Engine", "docdb", "MasterUsername",
                "dbadmin", "MasterUserPassword", "Password12345"),
        NEPTUNE_CLUSTER("neptune", "DBCluster", "DBClusterIdentifier", "Engine", "neptune"),
        REPLICATION_GROUP("elasticache", "ReplicationGroup", "ReplicationGroupId", "ReplicationGroupDescription",
                "named", "Engine", "redis"),
        CACHE_CLUSTER("elasticache", "CacheCluster", "CacheClusterId", "Engine", "redis", "NumCacheNodes", "1",
                "CacheNodeType", "cache.t3.micro"),
        CACHE_PARAMETER_GROUP("elasticache", "CacheParameterGroup", "CacheParameterGroupName",
                "CacheParameterGroupFamily", "redis7", "Description", "named"),
        CACHE_USER("elasticache", "User", "UserId", "UserName", "named", "Engine", "redis", "AccessString",
                "on ~* +@all", "AuthenticationMode.Type", "no-password-required");

        private final String service;
        private final String noun;
        private final String member;
        private final String[] settings;

        Kind(String service, String noun, String member, String... settings) {
            this.service = service;
            this.noun = noun;
            this.member = member;
            this.settings = settings;
        }

        private String[] named(String name) {
            return Stream.concat(Stream.of(member, name), Stream.of(settings)).toArray(String[]::new);
        }
    }

    @BeforeEach
    void startContainers() {
        containers = StubbedMocks.install(ElastiCacheContainerManager.class,
                mock -> when(mock.tryStart(anyString(), anyString(), any())).thenAnswer(invocation ->
                        new ElastiCacheContainerHandle("container-" + invocation.getArgument(0),
                                invocation.getArgument(0), "localhost", 6379)));
    }

    @AfterEach
    void deleteLeftovers() {
        cleanup.reversed().forEach(Runnable::run);
    }

    @ParameterizedTest
    @EnumSource
    void aNameWithCapitalsIsStoredAndFoundInLowerCase(Kind kind) {
        String name = name();
        String lowerCase = name.toLowerCase(Locale.ROOT);

        Response created = create(kind, name);

        assertEquals(200, created.statusCode(), created.asString());
        assertTrue(created.asString().contains(">" + lowerCase + "<"), created.asString());
        assertTrue(!created.asString().contains(name), created.asString());
        for (String given : List.of(name, lowerCase, name.toUpperCase(Locale.ROOT))) {
            assertEquals(List.of(lowerCase), found(kind, given), given);
            assertTrue(create(kind, given).statusCode() >= 400, given);
        }
        assertEquals(200, delete(kind, name.toUpperCase(Locale.ROOT)).statusCode());
        assertEquals(List.of(), found(kind, lowerCase));
    }

    @ParameterizedTest
    @EnumSource
    void aResourceOfAnOlderBuildKeepsItsNameAndStaysApart(Kind kind) {
        String name = name();
        String lowerCase = name.toLowerCase(Locale.ROOT);
        OlderBuildRecords.create(kind.service, ACCOUNT, REGION, "Create" + kind.noun, kind.named(name));
        cleanup.add(() -> delete(kind, name));

        assertEquals(List.of(name), found(kind, name));
        assertTrue(create(kind, name).statusCode() >= 400, "the name is taken");
        assertTrue(delete(kind, name.toUpperCase(Locale.ROOT)).statusCode() >= 400, "no resource has this name");
        assertEquals(200, create(kind, lowerCase).statusCode());
        assertEquals(List.of(name), found(kind, name));
        assertEquals(List.of(lowerCase), found(kind, lowerCase));

        assertEquals(200, delete(kind, name.toUpperCase(Locale.ROOT)).statusCode());
        assertEquals(List.of(name), found(kind, name));
        assertEquals(200, delete(kind, name).statusCode());
        assertEquals(List.of(), found(kind, name));
        assertEquals(200, create(kind, name).statusCode());
        assertEquals(List.of(lowerCase), found(kind, name));
    }

    /**
     * AWS answers {@code CacheCluster not found:} with the id in the letters of the request (wire/elasticache/
     * tgwc-traj-cache-cluster-id-form-mistakes.json of its evaluation suite).
     */
    @Test
    void aMissingCacheClusterIsNamedAsTheRequestNamesIt() {
        String name = name();

        for (String verb : List.of("Describe", "Delete")) {
            Response missing = send(Kind.CACHE_CLUSTER, verb, Kind.CACHE_CLUSTER.member, name);

            assertEquals(404, missing.statusCode(), missing.asString());
            assertEquals("CacheClusterNotFound", missing.xmlPath().getString("ErrorResponse.Error.Code"));
            assertEquals("CacheCluster not found: " + name,
                    missing.xmlPath().getString("ErrorResponse.Error.Message"));
        }
    }

    private Response create(Kind kind, String name) {
        cleanup.add(() -> delete(kind, name));
        return send(kind, "Create", kind.named(name));
    }

    private static Response delete(Kind kind, String name) {
        return send(kind, "Delete", kind.member, name, "SkipFinalSnapshot", "true");
    }

    /** The names of the resources a describe by {@code name} answers with, none when it finds no such resource. */
    private static List<String> found(Kind kind, String name) {
        Response response = send(kind, "Describe", kind.member, name);
        if (response.statusCode() >= 400) {
            assertTrue(response.asString().contains("NotFound"), response.asString());
            return List.of();
        }
        return response.xmlPath().getList("**.findAll { it.name() == '" + kind.member + "' }", String.class).stream()
                .distinct().toList();
    }

    private static Response send(Kind kind, String verb, String... parameters) {
        String action = verb + kind.noun + ("Describe".equals(verb) ? "s" : "");
        return QueryRequests.request(ACCOUNT, REGION, "elasticache".equals(kind.service) ? "elasticache" : "rds",
                action, parameters).post("/");
    }

    private static String name() {
        return "Named-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
