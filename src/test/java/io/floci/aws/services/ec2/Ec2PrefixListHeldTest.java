package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * What IAM is told about a prefix list of the caller's own account: that EC2 holds it, tagged or not, so that a
 * policy's condition on a tag the list does not have is decided as absent and not left open, and nothing about a list
 * the caller does not hold.
 */
class Ec2PrefixListHeldTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String OTHER = "444444444444";

    private RequestContext context;
    private Ec2Service service;
    private Ec2StoredResourceArns arns;

    @BeforeEach
    void setUp() {
        context = new RequestContext();
        context.setAccountId(OWNER);
        Instance<RequestContext> contexts = Ec2ServiceFixtures.requestContexts(context);
        service = new Ec2Service(Ec2ServiceFixtures.mockModeConfig(), mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(OWNER, contexts), contexts,
                mock(RamService.class));
        arns = new Ec2StoredResourceArns(service, new RegionResolver(REGION, OWNER));
    }

    @Test
    void aPrefixListOfTheCallerIsHeldWhetherOrNotItHasTags() {
        String untagged = list("untagged", List.of());
        String tagged = list("tagged", List.of(new Tag("env", "prod")));

        assertEquals(Optional.of(true), arns.holds(arn(OWNER, untagged)));
        assertEquals(Optional.of(true), arns.holds(arn(OWNER, tagged)));
        assertEquals(Optional.empty(), arns.holds(arn(OWNER, "pl-0123456789abcdef0")));
    }

    @Test
    void aPrefixListOfAnotherAccountIsNotHeldByTheCaller() {
        String untagged = list("untagged", List.of());

        context.setAccountId(OTHER);
        assertEquals(Optional.empty(), arns.holds(arn(OTHER, untagged)));
    }

    private String list(String name, List<Tag> tags) {
        return service.createManagedPrefixList(REGION, name, "IPv4", 5,
                List.of(new PrefixListEntry("10.0.0.0/8", "corporate")), tags).getPrefixListId();
    }

    private static String arn(String account, String list) {
        return "arn:aws:ec2:" + REGION + ":" + account + ":prefix-list/" + list;
    }
}
