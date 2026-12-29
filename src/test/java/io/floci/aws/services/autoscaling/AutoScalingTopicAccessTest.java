package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** As which role a group publishes to its topics, and what that role needs. */
class AutoScalingTopicAccessTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PRINCIPAL = ServicePrincipals.of("autoscaling");
    private static final String GROUP_ARN = "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
            + "042cba90-ad2f-431c-9b4d-6d9055bcc9fb:autoScalingGroupName/my-asg";
    private static final String DEFAULT_ROLE = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling";
    private static final String OWN_ROLE = DEFAULT_ROLE + "_mine";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:scaling";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final IamService iam = mock(IamService.class);
    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final SnsKeyAuthorizer topicKeys = mock(SnsKeyAuthorizer.class);
    private final AutoScalingTopicAccess access = new AutoScalingTopicAccess(config, iam, serviceRoles, topicKeys);
    private final AutoScalingGroup group = new AutoScalingGroup();

    /** Every role is refused but the one a case lets in. */
    @BeforeEach
    void refuseEveryRole() {
        group.setRegion("us-east-1");
        group.setAutoScalingGroupArn(GROUP_ARN);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamRole role = new IamRole();
        role.setArn(DEFAULT_ROLE);
        when(iam.ensureServiceLinkedRole(PRINCIPAL, null, null)).thenReturn(role);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("The role is not allowed to publish."));
        when(topicKeys.roleProducerRefusal(anyString(), anyString()))
                .thenReturn(Optional.of("The key does not allow the role."));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = DEFAULT_ROLE)
    void aGroupWithoutARoleOfItsOwnPublishesAsTheAccountsWhichIsMadeWhenItIsMissing(String named) {
        group.setServiceLinkedRoleArn(named);
        assertFalse(access.mayPublish(group, TOPIC));
        assertFalse(access.mayUseKey(group, TOPIC));

        letIn(DEFAULT_ROLE);

        assertTrue(access.mayPublish(group, TOPIC));
        assertTrue(access.mayUseKey(group, TOPIC));
    }

    @Test
    void aGroupWithARoleOfItsOwnPublishesAsThatRole() {
        group.setServiceLinkedRoleArn(OWN_ROLE);
        letIn(DEFAULT_ROLE);
        assertFalse(access.mayPublish(group, TOPIC));
        assertFalse(access.mayUseKey(group, TOPIC));

        letIn(OWN_ROLE);

        assertTrue(access.mayPublish(group, TOPIC));
        assertTrue(access.mayUseKey(group, TOPIC));
        verifyNoInteractions(iam);
    }

    @Test
    void withoutEnforcementNeitherARoleNorAKeyIsAsked() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertTrue(access.mayPublish(group, TOPIC));
        assertTrue(access.mayUseKey(group, TOPIC));
        verifyNoInteractions(iam, serviceRoles, topicKeys);
    }

    private void letIn(String role) {
        when(serviceRoles.refusal(role, ACCOUNT, PRINCIPAL, GROUP_ARN, List.of(new Permission("sns:Publish", TOPIC))))
                .thenReturn(Optional.empty());
        when(topicKeys.roleProducerRefusal(role, TOPIC)).thenReturn(Optional.empty());
    }
}
