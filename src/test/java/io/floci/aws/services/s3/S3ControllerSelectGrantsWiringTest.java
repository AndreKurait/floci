package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.floci.ui.UiPages;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sns.SnsQueryHandler;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Clock;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * S3 Select's read grants are held in one place. S3Controller records the version a grant reads when it mints the
 * grant, and S3KmsEncryption looks that version up when the grant reads an object under a KMS key, so the two must
 * be given the same {@link S3SelectReadGrants}: with one each, the lookup finds nothing, the grant's {@code
 * kms:Decrypt} is checked like any other session's and refused, and S3 Select of an SSE-KMS object fails with 403
 * under IAM enforcement.
 */
class S3ControllerSelectGrantsWiringTest {

    @Test
    void theControllerCdiInjectsTheGrantsBeanAndKeepsIt() throws ReflectiveOperationException {
        Constructor<?>[] injected = Arrays.stream(S3Controller.class.getConstructors())
                .filter(constructor -> constructor.isAnnotationPresent(Inject.class))
                .toArray(Constructor<?>[]::new);
        assertEquals(1, injected.length, "one constructor for CDI to call");
        assertTrue(Arrays.asList(injected[0].getParameterTypes()).contains(S3SelectReadGrants.class),
                "CDI gives the controller the S3SelectReadGrants bean S3KmsEncryption reads from");

        S3SelectReadGrants grants = mock(S3SelectReadGrants.class);
        S3Controller controller = new S3Controller(
                mock(S3Service.class),
                mock(S3SelectService.class),
                mock(RegionResolver.class),
                mock(SnsQueryHandler.class),
                mock(CurrentVertxRequest.class),
                mock(UiPages.class),
                mock(CloudTrailService.class),
                mock(AccountResolver.class),
                mock(RequestContext.class),
                mock(IamService.class),
                mock(IamEnforcementFilter.class),
                mock(IamConditionContextResolver.class),
                null,
                mock(EmulatorConfig.class),
                new S3VirtualHostFilter(),
                Clock.systemUTC(),
                grants);

        Field held = S3Controller.class.getDeclaredField("selectReadGrants");
        held.setAccessible(true);
        assertSame(grants, held.get(controller), "the controller mints grants into the bean it was given");
    }
}
