package io.floci.aws.services.emrcontainers;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.EksServiceAccountRoles;
import io.floci.aws.services.eks.model.Cluster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EmrContainersExecutionRolesTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/data/JobExecutionRoleIRSAv2";
    // "JobExecutionRoleIRSAv2" in base 36. The guide's example, 2eum5fah1jc1kwyjc19ikdhdkdegh1n26vbe, is the same name
    // with a line break after it.
    private static final String ENCODED = "c7ohmynrs14q04uudoef8n97xdufwajzua";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final EksService eks = mock(EksService.class);
    private final EksServiceAccountRoles serviceAccounts = mock(EksServiceAccountRoles.class);
    private final Cluster cluster = new Cluster();
    private final EmrContainersExecutionRoles roles = new EmrContainersExecutionRoles(config, eks, serviceAccounts);

    @BeforeEach
    void setUp() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(eks.findAuthenticationCluster(ACCOUNT, REGION, "analytics")).thenReturn(Optional.of(cluster));
        when(serviceAccounts.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void theRoleHasToBeOneTheSubmitterTheDriverAndTheExecutorsGet() {
        assertEquals(Optional.empty(), roles.refusal(ROLE, ACCOUNT, REGION, "analytics", "spark"));

        for (String component : new String[] {"client", "driver", "executor"}) {
            verify(serviceAccounts).refusal(cluster, ACCOUNT, "spark",
                    "emr-containers-sa-spark-" + component + "-" + ACCOUNT + "-" + ENCODED, ROLE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"client", "driver", "executor"})
    void aRoleOneOfThemDoesNotGetIsRefused(String component) {
        when(serviceAccounts.refusal(any(), any(), any(), startsWith("emr-containers-sa-spark-" + component + "-"),
                eq(ROLE))).thenReturn(Optional.of("not for the " + component));

        assertEquals(Optional.of("not for the " + component),
                roles.refusal(ROLE, ACCOUNT, REGION, "analytics", "spark"));
    }

    @Test
    void nothingRunsOnAClusterOrInANamespaceThatIsNotThere() {
        assertEquals(Optional.of("Cluster gone does not exist."),
                roles.refusal(ROLE, ACCOUNT, REGION, "gone", "spark"));
        assertEquals(Optional.of("The virtual cluster names no namespace whose service accounts could assume " + ROLE
                + "."), roles.refusal(ROLE, ACCOUNT, REGION, "analytics", null));
    }

    @Test
    void nothingIsAskedWithEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Optional.empty(), roles.refusal(ROLE, ACCOUNT, REGION, "gone", null));
        verifyNoInteractions(eks, serviceAccounts);
    }
}
