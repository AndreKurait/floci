package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stack operation acts for the IAM user or role whose request started it, as CloudFormation does ("By default,
 * CloudFormation uses a temporary session that it generates from your user credentials for stack operations"), or as
 * its execution role, so an EKS cluster it creates, in the stack or in a nested one, has that principal for its
 * creator.
 */
class CloudFormationStackCallerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String DEPLOYER = "arn:aws:iam::000000000000:role/deployer";
    private static final String EXECUTION_ROLE = "arn:aws:iam::000000000000:role/execution";
    private static final String CLUSTER = """
            Resources:
              Cluster:
                Type: AWS::EKS::Cluster
                Properties: {Name: %s, RoleArn: 'arn:aws:iam::000000000000:role/eks'}
            """;

    private final EksService eks = mock(EksService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final GetStackOutputRoleAuthorizer identities = mock(GetStackOutputRoleAuthorizer.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(
            CfnProvisionerFixture.builder()
                    .eks(eks, new CfnOperationCaller(identities, mock(IamEnforcementFilter.class), regions))
                    .s3(s3).waitConditionSignals(new WaitConditionSignals()).build(),
            s3, Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT), null, identities);

    @BeforeEach
    void createdClusters() {
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(identities.executionIdentity(any(), any(), any(), any(), any())).thenAnswer(call ->
                call.getArgument(0) == null ? call.getArgument(4) : identity(call.getArgument(0)));
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenAnswer(call -> {
            CreateClusterRequest request = call.getArgument(0);
            Cluster cluster = new Cluster();
            cluster.setStatus(ClusterStatus.ACTIVE);
            cluster.setName(request.getName());
            cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/" + request.getName());
            return cluster;
        });
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    // Catches: a cluster a stack creates recorded with no creator, as the stack's work runs after its request, which
    // leaves the caller without the access entry EKS gives a cluster's creator.
    @Test
    void aClusterTheStackCreatesHasTheOperationsCallerForItsCreator() throws Exception {
        startedBy(identity(DEPLOYER));

        create("caller", CLUSTER.formatted("prod"));

        verify(eks).createClusterFor(argThat(request -> "prod".equals(request.getName())), isNull(), eq(DEPLOYER));
    }

    // Catches: the caller of the request given the entry of a cluster the stack's execution role creates.
    @Test
    void aStackWithAnExecutionRoleCreatesTheClusterAsThatRole() throws Exception {
        startedBy(identity(DEPLOYER));
        service.createChangeSetForCreateStack("role", "create", CLUSTER.formatted("prod"), null, Map.of(), List.of(),
                Map.of(), REGION, EXECUTION_ROLE, false, null);

        execute("role");

        verify(eks).createClusterFor(argThat(request -> "prod".equals(request.getName())), isNull(),
                eq(EXECUTION_ROLE));
    }

    // Catches: a nested stack's cluster created with no creator, the child having no request of its own.
    @Test
    void aNestedStackActsForItsParentsCaller() throws Exception {
        startedBy(identity(DEPLOYER));
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                CLUSTER.formatted("nested").getBytes(StandardCharsets.UTF_8), "application/yaml"));

        create("parent", """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}
                """);

        verify(eks).createClusterFor(argThat(request -> "nested".equals(request.getName())), isNull(), eq(DEPLOYER));
    }

    @Test
    void anOperationNoUserOrRoleStartedActsForNoCaller() throws Exception {
        startedBy(new ExecutionIdentity(CallerArns.accountRoot("arn:aws:iam::000000000000:root", ACCOUNT),
                CallerContext.of(List.of())));

        create("internal", CLUSTER.formatted("internal"));

        verify(eks).createClusterFor(argThat(request -> "internal".equals(request.getName())), isNull(), isNull());
    }

    // Catches: a stack left in progress with nothing at work on it, which then takes no other operation.
    @ParameterizedTest
    @ValueSource(strings = {"UPDATE_ROLLBACK_FAILED", "UPDATE_FAILED"})
    void aRollbackWhoseCallersSessionHasEndedLeavesTheStackAsItWas(String status) throws Exception {
        startedBy(identity(DEPLOYER));
        create("ended", CLUSTER.formatted("ended"));
        Stack stack = service.describeStacks("ended", REGION).getFirst();
        stack.setStatus(status);
        int events = stack.getEvents().size();
        int operations = stack.getOperations().size();
        when(identities.captureCaller(any(), any()))
                .thenThrow(new AwsException("ExpiredTokenException", "expired", 403));

        AwsException refused = assertThrows(AwsException.class, () -> {
            if ("UPDATE_FAILED".equals(status)) {
                service.rollbackStack("ended", false, REGION, EXECUTION_ROLE, "token");
            } else {
                service.continueUpdateRollback("ended", List.of(), false, REGION, EXECUTION_ROLE, "token");
            }
        });

        assertEquals("ExpiredTokenException", refused.getErrorCode());
        assertEquals(status, stack.getStatus());
        assertNull(stack.getRoleArn());
        assertEquals(events, stack.getEvents().size());
        assertEquals(operations, stack.getOperations().size());
    }

    // Catches: a role of a stack made without the boundary of the delegation that made or runs its change set.
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"maker, none, maker", "none, executor, executor",
            "maker, executor, executor", "none, none, none"})
    void aStackCarriesTheRoleBoundaryOfWhoRunsItsChangeSetElseOfWhoMadeIt(String maker, String executor,
                                                                         String expected) throws Exception {
        startedBy(identity(DEPLOYER).withRoleBoundary(maker));
        service.createChangeSet("capped", "create", "CREATE", CLUSTER.formatted("one"), null, Map.of(),
                List.of(), Map.of(), REGION);
        startedBy(identity(DEPLOYER).withRoleBoundary(executor));
        execute("capped");
        Stack stack = service.describeStacks("capped", REGION).getFirst();
        assertEquals(expected, stack.getDelegatedRoleBoundaryArn());

        startedBy(identity(DEPLOYER));
        service.createChangeSet("capped", "update", "UPDATE", CLUSTER.formatted("one")
                + "  Second: {Type: 'AWS::EKS::Cluster', Properties: {Name: two, RoleArn: '" + EXECUTION_ROLE + "'}}\n",
                null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet("capped", "update", REGION).get(10, TimeUnit.SECONDS);
        assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertEquals(expected, stack.getDelegatedRoleBoundaryArn(), "another caller's update leaves it");
    }

    @Test
    void anExecutionThatIsRefusedLeavesTheRoleBoundaryAsItWas() throws Exception {
        startedBy(identity(DEPLOYER).withRoleBoundary("first"));
        create("refused", CLUSTER.formatted("refused"));
        startedBy(identity(DEPLOYER).withRoleBoundary("second"));

        Stack stack = service.describeStacks("refused", REGION).getFirst();
        AwsRefusals.assertRefused("InvalidChangeSetStatus", "ChangeSet ["
                + stack.getChangeSets().get("create").getChangeSetId()
                + "] cannot be executed in its current execution status of [EXECUTE_COMPLETE]", () ->
                service.executeChangeSetForRequest("refused", "create", REGION));

        assertEquals("first", stack.getDelegatedRoleBoundaryArn());
    }

    @Test
    void aChangeSetWhoseMakersSessionHasEndedMakesNoStack() {
        when(identities.captureCaller(any(), any()))
                .thenThrow(new AwsException("ExpiredTokenException", "expired", 403));

        AwsRefusals.assertRefused("ExpiredTokenException", 403, "expired", () -> service.createChangeSet("unmade",
                "create", "CREATE", CLUSTER.formatted("unmade"), null, Map.of(), List.of(), Map.of(), REGION));

        assertNull(service.stackStatus("unmade", REGION, ACCOUNT));
    }

    private void startedBy(ExecutionIdentity caller) {
        when(identities.captureCaller(any(), any())).thenReturn(caller);
    }

    private static ExecutionIdentity identity(String roleArn) {
        return new ExecutionIdentity(new CallerArns(roleArn, roleArn, CallerArns.TYPE_ASSUMED_ROLE, null, null, false),
                CallerContext.of(List.of()));
    }

    private void create(String stack, String template) throws Exception {
        service.createChangeSet(stack, "create", "CREATE", template, null, Map.of(), List.of(), Map.of(), REGION);
        execute(stack);
    }

    private void execute(String stack) throws Exception {
        service.executeChangeSet(stack, "create", REGION).get(10, TimeUnit.SECONDS);

        assertEquals("CREATE_COMPLETE", service.describeStacks(stack, REGION).getFirst().getStatus());
    }
}
