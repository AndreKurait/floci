package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.lakeformation.CatalogGrants;
import io.floci.aws.services.lakeformation.LakeFormationStorage;
import io.floci.aws.services.lakeformation.model.ResourceInfo;
import io.floci.aws.services.s3tables.S3TablesService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Whom a request under Lake Formation's access control is decided for when IAM holds no caller for its key: the
 * account's root, which needs no grant, or a key that has ended since its permissions were read, which gets none.
 */
class S3TablesCatalogAccessTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String BUCKET = "arn:aws:s3tables:us-east-1:111122223333:bucket/lake";
    private static final GlueCatalogService.FederatedBucket CATALOG = new GlueCatalogService.FederatedBucket(BUCKET,
            "lake", ACCOUNT + ":s3tablescatalog/lake", true);

    private final RequestContext requestContext = new RequestContext();
    private final IamService iam = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private S3TablesCatalogAccess access;

    @BeforeEach
    void setUp() {
        when(enforcement.enforces()).thenReturn(true);
        ResourceInfo registered = new ResourceInfo();
        registered.setRoleArn("arn:aws:iam::111122223333:role/vends");
        registered.setWithFederation(true);
        LakeFormationStorage lakeFormation = mock(LakeFormationStorage.class);
        when(lakeFormation.describeResource(REGION, BUCKET)).thenReturn(Optional.of(registered));
        access = new S3TablesCatalogAccess(enforcement, requestContext, new RegionResolver(REGION, ACCOUNT),
                mock(S3TablesService.class), lakeFormation, mock(ServiceRoleAuthorizer.class),
                new CatalogGrants(lakeFormation), iam);
    }

    @ParameterizedTest
    @ValueSource(strings = {ACCOUNT, "test"})
    void theRootNeedsNoGrant(String key) {
        requestContext.setAccessKeyId(key);

        assertSame(S3TablesCatalogAccess.Allowed.EVERYTHING, access.require(CATALOG, "DeleteTable", "sales", "orders"));
    }

    @Test
    void aKeyThatEndedSinceItsPermissionsWereReadIsNotTheRoots() {
        requestContext.setAccessKeyId("ASIAENDEDSESSION0001");

        AwsException refused = assertThrows(AwsException.class,
                () -> access.require(CATALOG, "DeleteTable", "sales", "orders"));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertThat(refused.getMessage(), containsString("no permission on " + CATALOG.catalogId()));
        verify(enforcement).authorizeDelegatedResource(eq("lakeformation:GetDataAccess"), anyString(), any());
    }
}
