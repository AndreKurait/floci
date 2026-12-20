package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import io.floci.aws.services.iam.ServicePrincipalMemberships;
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
}
