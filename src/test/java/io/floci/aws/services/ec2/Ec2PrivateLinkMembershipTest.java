package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServicePrincipalMemberships;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2PrivateLinkMembershipTest {
    private static final String PRINCIPAL = "example.aws.internal";
    private static final String OWNER = "123456789000";
    private static final String MEMBER = "123456789001";
    private static final String REGION = "eu-west-1";
    private static final String KEY = "AKIAEXAMPLEEXAMPLE12";

    @Test
    void discoveryUsesIamMembershipsUnlessEc2SelectsItsOwnFile(@TempDir Path directory) throws Exception {
        String principal = "example.aws.internal";
        String owner = "123456789000";
        String member = "123456789001";
        String other = "123456789002";
        String region = "eu-west-1";
        String format = "{\"arn:aws:iam::%s:root\":[\"example.aws.internal\"]}";
        ServicePrincipalMemberships shared = new ServicePrincipalMemberships(Files.writeString(directory.resolve("iam.json"), format.formatted(member)));
        Path override = Files.writeString(directory.resolve("ec2.json"), format.formatted(other));
        VpcEndpointServiceConfiguration config = new VpcEndpointServiceConfiguration();
        config.setServiceId("vpce-svc-0123456789abcdef0");
        config.setOwnerId(owner);
        config.setRegion(region);
        config.setServiceName("example-service");
        config.setAllowedPrincipals(List.of(new VpcEndpointServicePermission(principal, Ec2PrivateLinkService.principalType(principal))));
        AccountAwareStorageBackend<VpcEndpointServiceConfiguration> store = mock(AccountAwareStorageBackend.class);
        doReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>(owner, region + "::" + config.getServiceId(), config))).when(store).scanAllAccountEntries(any());
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(store).when(factory).create(eq("ec2"), eq("ec2-vpc-endpoint-services.json"), any());
        RegionResolver resolver = mock(RegionResolver.class);
        for (Optional<Path> file : List.of(Optional.<Path>empty(), Optional.of(override))) {
            Ec2PrivateLinkService service = new Ec2PrivateLinkService(factory, null, resolver, null, null, null, shared, file);
            when(resolver.getAccountId()).thenReturn(member);
            assertEquals(file.isEmpty() ? List.of(config) : List.of(), service.visibleServices(region));
            when(resolver.getAccountId()).thenReturn(other);
            assertEquals(file.isPresent() ? List.of(config) : List.of(), service.visibleServices(region));
        }
    }

    /**
     * A membership narrowed to the account's root is for the account's own credentials: a user of the account is not
     * admitted by it, a user it names is, and a caller of another account or of another partition is not.
     */
    @Test
    void aMembershipNamingTheRootDoesNotAdmitAUserOfTheAccount(@TempDir Path directory) throws Exception {
        String root = "arn:aws:iam::" + MEMBER + ":root";
        String user = "arn:aws:iam::" + MEMBER + ":user/team/caller";
        String named = "arn:aws:iam::" + MEMBER + ":user/team/named";
        String format = "{\"" + root + "\":[{\"name\":\"" + PRINCIPAL + "\",\"callers\":[\"%s\"]}]}";
        assertEquals(List.of(), visibleTo(directory, format.formatted(root), user));
        assertEquals(1, visibleTo(directory, format.formatted(named), named).size());
        assertEquals(List.of(), visibleTo(directory, format.formatted(named), "arn:aws:iam::123456789002:user/team/named"));
        assertEquals(List.of(), visibleTo(directory, format.formatted(root), "arn:aws-cn:iam::" + MEMBER + ":user/team/caller"));
        assertEquals(1, visibleTo(directory, format.formatted(root), null).size());
    }

    private static List<VpcEndpointServiceConfiguration> visibleTo(Path directory, String memberships, String callerArn)
            throws Exception {
        ServicePrincipalMemberships shared = new ServicePrincipalMemberships(
                Files.writeString(directory.resolve("iam.json"), memberships));
        VpcEndpointServiceConfiguration config = new VpcEndpointServiceConfiguration();
        config.setServiceId("vpce-svc-0123456789abcdef0");
        config.setOwnerId(OWNER);
        config.setRegion(REGION);
        config.setServiceName("example-service");
        config.setAllowedPrincipals(List.of(new VpcEndpointServicePermission(PRINCIPAL, Ec2PrivateLinkService.principalType(PRINCIPAL))));
        AccountAwareStorageBackend<VpcEndpointServiceConfiguration> store = mock(AccountAwareStorageBackend.class);
        doReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>(OWNER, REGION + "::" + config.getServiceId(), config)))
                .when(store).scanAllAccountEntries(any());
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(store).when(factory).create(eq("ec2"), eq("ec2-vpc-endpoint-services.json"), any());
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(MEMBER);
        RequestContext context = mock(RequestContext.class);
        when(context.getAccessKeyId()).thenReturn(callerArn == null ? null : KEY);
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.isUnsatisfied()).thenReturn(false);
        when(contexts.get()).thenReturn(context);
        IamService iam = mock(IamService.class);
        if (callerArn != null) {
            when(iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(callerArn, callerArn)));
        }
        return new Ec2PrivateLinkService(factory, null, resolver, iam, null, contexts, shared, Optional.empty())
                .visibleServices(REGION);
    }
}
