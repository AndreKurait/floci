package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.autoscaling.AutoScalingOmittedMembers;
import io.floci.aws.services.cloudformation.provisioners.CfnIam;
import io.floci.aws.services.cloudformation.provisioners.CfnLambdaFunctions;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.inject.Instance;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link CfnResourceAccess} for tests that build a provisioner by hand, with IAM enforcement off. */
public final class CfnResourceAccesses {

    static final String ACCOUNT = "000000000000";
    private static final String DEPLOYER = "arn:aws:iam::" + ACCOUNT + ":user/deployer";

    private CfnResourceAccesses() {
    }

    /** Checks nothing, as the emulator does with enforcement off. */
    public static CfnResourceAccess unchecked() {
        return new CfnResourceAccess(mock(IamEnforcementFilter.class), mock(GetStackOutputRoleAuthorizer.class),
                mock(RoleResourceAccessAuthorizer.class), mock(RegionResolver.class));
    }

    /**
     * Decides over the generated tables what the caller of the operation, who has {@code policy} alone, may do, with no
     * resource policy, role or instance profile stored.
     */
    public static CfnResourceAccess enforcing(String policy) {
        return enforcing(policy, mock(IamService.class), List.of());
    }

    /** As {@link #enforcing(String)}, with a policy that may change between two checks. */
    public static CfnResourceAccess enforcing(Supplier<String> policy) {
        return enforcing(policy, mock(IamService.class), List.of(), new ResourceArnBuilder());
    }

    /** As {@link #enforcing(String)}, with the ARNs of one service completed by its {@code reader}. */
    @SuppressWarnings("unchecked")
    public static CfnResourceAccess enforcing(String policy, StoredResourceArns reader) {
        Instance<StoredResourceArns> readers = mock(Instance.class);
        when(readers.iterator()).thenAnswer(call -> List.of(reader).iterator());
        return enforcing(policy, mock(IamService.class), List.of(),
                new ResourceArnBuilder(JacksonConfig.jsonMapper(), readers));
    }

    /** As {@link #enforcing(String)}, with the roles and profiles {@code iam} holds and what {@code lookups} answer. */
    public static CfnResourceAccess enforcing(String policy, IamService iam, List<PassedRoleLookup> lookups) {
        return enforcing(policy, iam, lookups, new ResourceArnBuilder());
    }

    private static CfnResourceAccess enforcing(String policy, IamService iam, List<PassedRoleLookup> lookups,
                                               ResourceArnBuilder arns) {
        return enforcing(() -> policy, iam, lookups, arns);
    }

    @SuppressWarnings("unchecked")
    private static CfnResourceAccess enforcing(Supplier<String> policy, IamService iam,
                                               List<PassedRoleLookup> lookups, ResourceArnBuilder arns) {
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        GetStackOutputRoleAuthorizer callers = mock(GetStackOutputRoleAuthorizer.class);
        when(callers.reader(any(), any())).thenAnswer(call -> Optional.of(new Caller.Session(
                CallerContext.of(List.of(policy.get())), new CallerArns(DEPLOYER, DEPLOYER))));
        when(callers.forwardsCaller()).thenCallRealMethod();
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.getPartition()).thenReturn("aws");
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        when(conditions.requestConditionSpellingFor(startsWith("autoscaling:")))
                .thenReturn(new AutoScalingOmittedMembers());
        when(conditions.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> call.getArgument(4));
        when(conditions.withMadeResources(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(),
                any())).thenAnswer(call -> call.getArgument(6));
        when(conditions.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), anyMap(), any()))
                .thenAnswer(call -> call.getArgument(5));
        when(conditions.withInheritedKeys(anyString(), anyString(), anyMap(), anyString(), anyString(), any()))
                .thenAnswer(call -> call.getArgument(5));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> Collections.emptyIterator());
        return new CfnResourceAccess(enforcement, callers, new RoleResourceAccessAuthorizer(iam,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers, arns, conditions,
                new PassedRoleLookups(iam, lookups)), regions);
    }

    /** What {@code s3} holds as the provisioners read it, with nothing checked. */
    public static CfnS3Documents uncheckedDocuments(S3Service s3) {
        return new CfnS3Documents(unchecked(), mock(IamConditionContextResolver.class), s3);
    }

    /** {@code lambda}'s functions as the provisioners of {@link #ACCOUNT} call them, with nothing checked. */
    public static CfnLambdaFunctions uncheckedFunctions(LambdaService lambda) {
        return new CfnLambdaFunctions(lambda, unchecked(), new RegionResolver("us-east-1", ACCOUNT));
    }

    /** {@code iam} as the provisioners use it, with nothing checked. */
    public static CfnIam uncheckedIam(IamService iam) {
        return new CfnIam(iam, unchecked());
    }
}
