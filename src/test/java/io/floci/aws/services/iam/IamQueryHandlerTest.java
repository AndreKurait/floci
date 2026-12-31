package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.ServerCertificate;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Direct Query handler tests with a mocked service, without a Quarkus application or HTTP server. */
class IamQueryHandlerTest {

    private static final String ROLE_NAME = "TimestampRole";
    private static final String CERTIFICATE_NAME = "TimestampCertificate";

    /**
     * Smithy's date-time format carries at most millisecond precision and asks serializers to truncate
     * anything finer; ISO_INSTANT then prints the fraction in groups of three, or not at all.
     */
    static Stream<Arguments> timestampCases() {
        return Stream.of(
                Arguments.of("2026-10-05T05:47:29.777826302Z", "2026-10-05T05:47:29.777Z"),
                Arguments.of("2026-10-05T05:47:29.785090420Z", "2026-10-05T05:47:29.785Z"),
                Arguments.of("2026-10-05T05:47:29Z", "2026-10-05T05:47:29Z"),
                Arguments.of("2026-10-05T05:47:29.000000001Z", "2026-10-05T05:47:29Z"),
                Arguments.of("2026-10-05T05:47:29.000999999Z", "2026-10-05T05:47:29Z"),
                Arguments.of("2026-10-05T05:47:29.001000000Z", "2026-10-05T05:47:29.001Z"),
                Arguments.of("2026-10-05T05:47:29.010000000Z", "2026-10-05T05:47:29.010Z"),
                Arguments.of("2026-12-31T23:59:59.999999999Z", "2026-12-31T23:59:59.999Z"),
                Arguments.of("1969-12-31T23:59:59.999999999Z", "1969-12-31T23:59:59.999Z"));
    }

    @ParameterizedTest
    @MethodSource("timestampCases")
    void serverCertificateResponsesWriteMillisecondTimestamps(String stored, String expected) throws Exception {
        Instant timestamp = Instant.parse(stored);
        ServerCertificate certificate = new ServerCertificate();
        certificate.setServerCertificateName(CERTIFICATE_NAME);
        certificate.setServerCertificateId("certificate-id");
        certificate.setArn("arn:aws:iam::000000000000:server-certificate/TimestampCertificate");
        certificate.setCertificateBody("fabricated-certificate");
        certificate.setUploadDate(timestamp);
        certificate.setExpiration(timestamp);

        IamService service = mock(IamService.class);
        when(service.uploadServerCertificate(CERTIFICATE_NAME, "/", "fabricated-certificate",
                "fabricated-key", null, Map.of())).thenReturn(certificate);
        when(service.getServerCertificate(CERTIFICATE_NAME)).thenReturn(certificate);
        when(service.listServerCertificates(null)).thenReturn(List.of(certificate));
        IamQueryHandler handler = new IamQueryHandler(service, null, null, null, null, null, null, null, null,
                new RequestContext(), null, mock(IamCloudTrailEvents.class), mock(SsoAdminService.class));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("ServerCertificateName", CERTIFICATE_NAME);
        params.putSingle("Path", "/");
        params.putSingle("CertificateBody", "fabricated-certificate");
        params.putSingle("PrivateKey", "fabricated-key");

        for (String action : List.of("UploadServerCertificate", "GetServerCertificate", "ListServerCertificates")) {
            try (Response response = handler.handle(action, params, null)) {
                assertXmlMember(response, "UploadDate", expected);
                assertXmlMember(response, "Expiration", expected);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("timestampCases")
    void roleResponsesWriteMillisecondTimestamps(String stored, String expected) throws Exception {
        IamRole role = new IamRole();
        role.setRoleName(ROLE_NAME);
        role.setRoleId("role-id");
        role.setPath("/");
        role.setArn("arn:aws:iam::000000000000:role/TimestampRole");
        role.setAssumeRolePolicyDocument("{}");
        role.setCreateDate(Instant.parse(stored));
        IamService service = mock(IamService.class);
        when(service.createRole(ROLE_NAME, "/", EMPTY_POLICY_DOCUMENT, null, 3600, null, Map.of(), null))
                .thenReturn(role);
        when(service.getValidatedRole(ROLE_NAME)).thenReturn(role);
        IamQueryHandler handler = new IamQueryHandler(service, null, null, null, null, null, null, null, null,
                new RequestContext(), null, mock(IamCloudTrailEvents.class), mock(SsoAdminService.class));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleName", ROLE_NAME);
        params.putSingle("Path", "/");
        params.putSingle("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT);

        for (String action : List.of("CreateRole", "GetRole")) {
            try (Response response = handler.handle(action, params, null)) {
                assertXmlMember(response, "CreateDate", expected);
            }
        }
    }

    /**
     * The credentials a delegation issued cannot replace or remove the boundary that delegation put on a role, and any
     * other caller's can.
     */
    @Test
    void aDelegatedSessionCannotLiftTheBoundaryItsDelegationRegistered() throws Exception {
        String boundary = "arn:aws:iam::partner:policy/permission_boundary/example.com/ReadOnlyAccess_20261101";
        String other = "arn:aws:iam::000000000000:policy/other";
        IamRole role = new IamRole();
        role.setRoleName(ROLE_NAME);
        role.setPermissionsBoundaryArn(boundary);
        IamService service = mock(IamService.class);
        when(service.getValidatedRole(ROLE_NAME)).thenReturn(role);
        when(service.delegatedRoleBoundaryArn("ASIADELEGATED")).thenReturn(Optional.of(boundary));
        when(service.delegatedRoleBoundaryArn("AKIAOWNER")).thenReturn(Optional.empty());
        RequestContext context = new RequestContext();
        IamQueryHandler handler = new IamQueryHandler(service, null, null, null, null, null, null, null, null,
                context, null, mock(IamCloudTrailEvents.class), mock(SsoAdminService.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleName", ROLE_NAME);
        params.putSingle("PermissionsBoundary", other);

        context.setAccessKeyId("ASIADELEGATED");
        for (String action : List.of("PutRolePermissionsBoundary", "DeleteRolePermissionsBoundary")) {
            try (Response refused = handler.handle(action, params, null)) {
                assertEquals(403, refused.getStatus(), action);
                Document error = XmlParser.parseDocument((String) refused.getEntity());
                NodeList codes = error.getElementsByTagNameNS("*", "Code");
                assertEquals(1, codes.getLength(), action);
                assertEquals("AccessDenied", codes.item(0).getTextContent(), action);
            }
        }
        verify(service, never()).putRolePermissionsBoundary(any(), any());
        verify(service, never()).deleteRolePermissionsBoundary(any());

        context.setAccessKeyId("AKIAOWNER");
        try (Response allowed = handler.handle("PutRolePermissionsBoundary", params, null)) {
            assertEquals(200, allowed.getStatus());
        }
        verify(service).putRolePermissionsBoundary(ROLE_NAME, other);
    }

    private static void assertXmlMember(Response response, String member, String expected) throws Exception {
        assertEquals(200, response.getStatus());
        Document document = XmlParser.parseDocument((String) response.getEntity());
        NodeList matches = document.getElementsByTagNameNS("*", member);
        assertEquals(1, matches.getLength(), member);
        assertEquals(expected, matches.item(0).getTextContent(), member);
    }

    /** A report is read by the one it was generated for, so an ended session must not become the root user for it. */
    @Test
    void aCallerWhoseSessionHasEndedReadsNoAccessReport() {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("ASIAENDED");
        IamService service = iamAfterTheSessionEnded();
        ServiceLastAccessedService reports = mock(ServiceLastAccessedService.class);
        IamQueryHandler handler = new IamQueryHandler(service, null, null, null, reports, null, null, null,
                new RegionResolver("us-east-1", "000000000000"), context, null, mock(IamCloudTrailEvents.class),
                mock(SsoAdminService.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("JobId", "00000000-0000-0000-0000-000000000000");

        assertRefusedAsExpired(handler, "GetServiceLastAccessedDetails", params);
        verifyNoInteractions(reports);
    }

    /** What the account's root approves gives the delegation the root's own permissions. */
    @ParameterizedTest
    @ValueSource(strings = {"AssociateDelegationRequest", "AcceptDelegationRequest", "SendDelegationToken"})
    void aCallerWhoseSessionHasEndedActsOnNoDelegationRequest(String action) {
        String authorization = "signed with ASIAENDED";
        AccountResolver accounts = mock(AccountResolver.class);
        when(accounts.extractAccessKeyId(authorization)).thenReturn("ASIAENDED");
        DelegationRequestService requests = mock(DelegationRequestService.class);
        IamQueryHandler handler = new IamQueryHandler(iamAfterTheSessionEnded(), null, accounts, null, null, null,
                requests, null, new RegionResolver("us-east-1", "000000000000"), new RequestContext(), null,
                mock(IamCloudTrailEvents.class), mock(SsoAdminService.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("DelegationRequestId", "dr-0123456789abcdef");

        assertRefusedAsExpired(handler, action, authorization, params);
        verifyNoInteractions(requests);
    }

    /** The cap a delegation puts on roles is kept with its session, so nothing tells of it once IAM removed that. */
    @ParameterizedTest
    @ValueSource(strings = {"CreateRole", "PutRolePermissionsBoundary", "DeleteRolePermissionsBoundary"})
    void aCallerWhoseSessionHasEndedIsNotTakenForOneNoDelegationCaps(String action) {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("ASIAENDED");
        IamService service = iamAfterTheSessionEnded();
        IamQueryHandler handler = new IamQueryHandler(service, null, null, null, null, null, null, null, null,
                context, null, mock(IamCloudTrailEvents.class), mock(SsoAdminService.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleName", ROLE_NAME);
        params.putSingle("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT);
        params.putSingle("PermissionsBoundary", "arn:aws:iam::000000000000:policy/other");

        assertRefusedAsExpired(handler, action, params);
        verify(service, never()).createRole(any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(service, never()).putRolePermissionsBoundary(any(), any());
        verify(service, never()).deleteRolePermissionsBoundary(any());
    }

    /** IAM once the session {@code ASIAENDED} has ended and is removed, which leaves nothing to read of it. */
    private static IamService iamAfterTheSessionEnded() {
        IamService service = mock(IamService.class);
        AwsException ended = new AwsException("ExpiredTokenException", IamEnforcementFilter.EXPIRED_TOKEN, 403);
        doThrow(ended).when(service).refuseEndedSession("ASIAENDED");
        when(service.delegatedRoleBoundaryArn("ASIAENDED")).thenThrow(ended);
        return service;
    }

    private static void assertRefusedAsExpired(IamQueryHandler handler, String action,
                                               MultivaluedMap<String, String> params) {
        assertRefusedAsExpired(handler, action, null, params);
    }

    private static void assertRefusedAsExpired(IamQueryHandler handler, String action, String authorization,
                                               MultivaluedMap<String, String> params) {
        try (Response response = handler.handle(action, params, authorization)) {
            assertEquals(403, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("<Code>ExpiredTokenException</Code>"),
                    String.valueOf(response.getEntity()));
        }
    }
}
