package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.floci.ui.UiPages;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sns.SnsQueryHandler;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What S3Controller offers a policy of a request that sets an object's ACL. */
class S3ControllerAclConditionsTest {

    /**
     * A PutObjectAcl is checked as the action the IAM table names for it, with the canned ACL its request names as
     * {@code s3:x-amz-acl}, so a policy that conditions the action on the ACL decides the request.
     */
    @Test
    void aPutObjectAclIsCheckedWithTheCannedAclItsRequestNames() {
        String bucket = "acl-bucket";
        String key = "acl-key";
        S3Service s3Service = mock(S3Service.class);
        CurrentVertxRequest currentVertxRequest = mock(CurrentVertxRequest.class, RETURNS_DEEP_STUBS);
        when(currentVertxRequest.getCurrent().request().path()).thenReturn("/" + bucket + "/" + key);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("acl", "");
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/" + bucket + "/" + key + "?acl"));
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString(anyString())).thenReturn(null);
        when(headers.getHeaderString("x-amz-acl")).thenReturn("bucket-owner-full-control");
        S3Controller controller = new S3Controller(
                s3Service,
                mock(S3SelectService.class),
                mock(RegionResolver.class),
                mock(SnsQueryHandler.class),
                currentVertxRequest,
                mock(UiPages.class),
                mock(CloudTrailService.class),
                mock(AccountResolver.class),
                mock(RequestContext.class),
                mock(IamService.class),
                mock(IamEnforcementFilter.class),
                null,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                new S3VirtualHostFilter(),
                Clock.systemUTC());

        Response response = controller.putObject(bucket, key, null, null, null, null, null, null, null, null, null,
                uriInfo, headers, new ByteArrayInputStream(new byte[0]));

        assertEquals(200, response.getStatus());
        verify(s3Service).authorizeObjectWrite(eq(bucket), eq(key), isNull(), eq("s3:PutObjectAcl"), any(),
                eq(Map.of("s3:x-amz-acl", List.of("bucket-owner-full-control"))));
    }
}
