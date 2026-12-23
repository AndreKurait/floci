package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaTaskAuthorizerIssuedSessionTest {
    private static final String ACCOUNT = "111122223333";
    private static final Instant NOW = Instant.parse("2026-11-20T00:00:00Z");
    private static final String MACHINE = "arn:aws:states:us-east-1:111122223333:stateMachine:orders";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"allow", "conditional-deny", "wrong-service", "wrong-role", "identity-deny", "throwing-callback"})
    void taskTrustUsesAnIssuedSessionAndRetiresIt(String scenario) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        StorageFactory factory = StorageFactories.open(config, "memory");
        try {
            Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
            IamService iam = spy(new IamService(factory, config, new RegionResolver("us-east-1", ACCOUNT), clock));
            String service = scenario.equals("wrong-service") ? "lambda" : "states";
            String serviceTrust = """
                    {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                    "Principal":{"Service":"%s.amazonaws.com"}}}
                    """.formatted(service);
            IamRole execution = iam.createRole("execution", "/", serviceTrust, null, 3600, null);
            String targetTrust = """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                    "Principal":{"AWS":"%s"},"Condition":{"StringLike":{"aws:userid":"%s:floci-service-*"},
                    "DateEquals":{"aws:TokenIssueTime":"2026-11-20T00:00:00Z"}}}%s]}
                    """.formatted(execution.getRoleId(), scenario.equals("wrong-role") ? "AROAOTHERROLE" : execution.getRoleId(),
                    scenario.equals("conditional-deny")
                    ? ",{\"Effect\":\"Deny\",\"Action\":\"sts:AssumeRole\",\"Principal\":\"*\","
                            + "\"Condition\":{\"StringLike\":{\"aws:userid\":\"*\"}}}" : "");
            IamRole target = iam.createRole("target", "/", targetTrust, null, 3600, null);
            iam.putRolePolicy("execution", "assume", """
                    {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                    "Resource":"%s"}}
                    """.formatted(target.getArn()));
            if (scenario.equals("identity-deny")) {
                iam.putRolePolicy("execution", "conditional-deny", """
                        {"Version":"2012-10-17","Statement":{"Effect":"Deny","Action":"sts:AssumeRole",
                        "Resource":"*","Condition":{"StringLike":{"aws:userid":"%s:*"}}}}
                        """.formatted(execution.getRoleId()));
            }
            Instance<ResourcePolicyProvider> providers = emptyInstance();
            Instance<ScpProvider> scps = emptyInstance();
            IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
            AssumeRolePolicyEvaluator trust = new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator);
            ServiceRoleCallAuthorizer issuer = new ServiceRoleCallAuthorizer(config, iam, trust, evaluator,
                    providers, scps, mock(IamConditionContextResolver.class), clock);
            RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator, providers, scps,
                    new ResourceArnBuilder(), mock(IamConditionContextResolver.class),
                    new PassedRoleLookups(iam, List.of()));
            LambdaTaskAuthorizer authorizer = new LambdaTaskAuthorizer(iam, evaluator, trust, providers, access, issuer);
            if (scenario.equals("throwing-callback")) {
                AtomicReference<IamService.CallerArns> principal = new AtomicReference<>();
                assertThrows(IllegalStateException.class, () -> issuer.withServiceRoleSession("states",
                        execution.getArn(), MACHINE, ACCOUNT, session -> {
                            principal.set(session.principal());
                            assertTrue(session.principal().userId().startsWith(execution.getRoleId() + ":floci-service-"));
                            assertNotNull(session.principal().tokenIssueTime());
                            throw new IllegalStateException("owned callback failure");
                        }, false));
                assertNotNull(principal.get());
            } else {
                assertEquals(List.of("conditional-deny", "wrong-role", "identity-deny").contains(scenario),
                        authorizer.assumeRefusal(execution.getArn(),
                        target.getArn(), MACHINE).isPresent());
            }
            if (scenario.equals("wrong-service")) {
                assertFalse(issuer.withServiceRoleSession("states", execution.getArn(), MACHINE, ACCOUNT,
                        session -> true, false));
            }
            ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
            verify(iam).resolveCallerContext(key.capture(), any(Instant.class));
            assertTrue(key.getValue().startsWith("ASIA"));
            assertTrue(iam.resolveCallerArns(key.getValue()).isEmpty());
            verify(iam).unregisterSession(ACCOUNT, key.getValue());
        } finally {
            factory.shutdownAll();
        }
    }

    private static <T> Instance<T> emptyInstance() {
        Instance<T> instance = mock();
        when(instance.iterator()).thenAnswer(ignored -> List.<T>of().iterator());
        when(instance.isResolvable()).thenReturn(false);
        return instance;
    }
}
