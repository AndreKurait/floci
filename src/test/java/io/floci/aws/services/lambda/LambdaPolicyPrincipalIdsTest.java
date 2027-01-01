package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Each statement of a function's policy keeps the unique ID its user had when the statement was written. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String FUNCTION = "kept";
    private static final String ARN = "arn:aws:lambda:us-east-1:000000000000:function:kept";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final InMemoryStorage<String, LambdaFunction> functions = new InMemoryStorage<>() {
        @Override
        public void put(String key, LambdaFunction value) {
            if (refuse.get()) {
                throw new IllegalStateException("the function store refused the write");
            }
            super.put(key, value);
        }
    };
    private IamService iam;
    private IamUser dev;
    private LambdaService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regions, Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new LambdaService(new LambdaFunctionStore(functions), new WarmPool(), new CodeStore(tempDir),
                new ZipExtractor(), null, regions, storageFactory);
        service.policyPrincipals(iam);
        service.createFunction(REGION, new HashMap<>(Map.of("FunctionName", FUNCTION, "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role", "Handler", "index.handler")));
        add("first");
    }

    @Test
    void aStatementAddedLaterNamesTheUserOfItsOwnTime() {
        assertEquals(List.of(DEV), principals());
        makeDevAgain();
        assertEquals(List.of(dev.getUserId()), principals());

        add("second");
        assertEquals(List.of(dev.getUserId(), DEV), principals());

        service.removePermission(REGION, FUNCTION, null, "second");
        assertEquals(List.of(dev.getUserId()), principals());
        service.removePermission(REGION, FUNCTION, null, "first");
        assertNull(stored().getPolicyPrincipalIds());
        add("first");
        assertEquals(List.of(DEV), principals());
    }

    @Test
    void aRefusedWriteLeavesTheUserTheStatementWasWrittenFor() {
        makeDevAgain();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> add("second"));
        assertThrows(IllegalStateException.class, () -> service.removePermission(REGION, FUNCTION, null, "first"));

        assertEquals(List.of(dev.getUserId()), principals());
    }

    /** What the undo of a stack's update took off goes back as it was shown. */
    @Test
    void aStatementPutBackNamesTheUserOfBefore() {
        makeDevAgain();
        Map<String, Object> captured = service.policyStatements(ACCOUNT, REGION, FUNCTION).getFirst();
        service.removePermission(REGION, FUNCTION, null, "first");

        service.restorePermissionStatement(REGION, FUNCTION, captured);

        assertEquals(List.of(dev.getUserId()), principals());
    }

    @Test
    void aWholePolicyNamesTheUsersOfItsTime() {
        service.putResourcePolicy(REGION, ARN, """
                {"Statement":[
                  {"Effect":"Allow","Principal":{"AWS":["%1$s","111122223333"]},"Action":"lambda:GetFunction",
                   "Resource":"%2$s"},
                  {"Effect":"Deny","Principal":{"AWS":"%1$s"},"Action":"lambda:DeleteFunction","Resource":"%2$s"}]}"""
                .formatted(DEV, ARN));
        makeDevAgain();

        assertEquals(List.of(List.of(dev.getUserId(), "arn:aws:iam::111122223333:root"), dev.getUserId()),
                principals());
    }

    /** A statement written again under its ID names the user the account holds then, not the one before. */
    @Test
    void aStatementReplacedByAWholePolicyNamesTheUserOfItsOwnTime() {
        makeDevAgain();
        assertEquals(List.of(dev.getUserId()), principals());

        service.putResourcePolicy(REGION, ARN, """
                {"Statement":{"Sid":"first","Effect":"Allow","Principal":{"AWS":"%s"},"Action":"lambda:GetFunction",
                  "Resource":"%s"}}""".formatted(DEV, ARN));

        assertEquals(List.of(DEV), principals());
    }

    /** Nobody wrote the policy, so a RevisionId read before the user went still is the latest. */
    @Test
    void aDeletedUserLeavesThePolicysRevision() {
        Object revision = service.getPolicy(REGION, FUNCTION, null).get("revisionId");

        iam.deleteUser("dev");

        assertEquals(List.of(dev.getUserId()), principals());
        assertEquals(revision, service.getPolicy(REGION, FUNCTION, null).get("revisionId"));
    }

    /** The IDs are stored with the function, and a function stored before they were kept is read as it is. */
    @Test
    void theIdsAreStoredWithTheFunction() {
        makeDevAgain();
        LambdaFunction read = JSON.readValue(JSON.writeValueAsString(stored()), LambdaFunction.class);

        assertEquals(Map.of(ARN + " first", Map.of(DEV, dev.getUserId())), read.getPolicyPrincipalIds());

        stored().setPolicyPrincipalIds(null);
        assertEquals(List.of(DEV), principals());
    }

    private void add(String statementId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", statementId);
        request.put("Principal", DEV);
        request.put("Action", "lambda:GetFunction");
        service.addPermission(REGION, FUNCTION, null, request);
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private LambdaFunction stored() {
        return functions.scan(key -> true).getFirst();
    }

    /** The {@code AWS} principal of each statement, the same for every reader of the policy. */
    private List<Object> principals() {
        List<Map<String, Object>> statements = service.policyStatements(ACCOUNT, REGION, FUNCTION);
        assertEquals(statements, service.runtimeManagementPolicyStatements(ACCOUNT, REGION, FUNCTION));
        Map<?, ?> policy = (Map<?, ?>) service.getPolicy(REGION, FUNCTION, null).get("policy");
        assertEquals(statements, policy.get("Statement"));
        return statements.stream().<Object>map(statement -> ((Map<?, ?>) statement.get("Principal")).get("AWS"))
                .toList();
    }
}
