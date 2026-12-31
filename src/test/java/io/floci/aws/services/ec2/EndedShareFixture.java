package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * A security group that names another account's prefix list whose share has ended. Its account does not see the list
 * any more, but the rule goes on with the list's latest ranges.
 *
 * @see <a href="https://docs.aws.amazon.com/vpc/latest/userguide/work-with-shared-prefixes.html">Work with shared
 *      prefix lists</a>
 */
public final class EndedShareFixture {
    private static final String LIST = "pl-0a1b2c3d4e5f60718";

    /** The ranges of the list the group names, as the firewall gets them. */
    public static final Map<String, List<String>> RANGES = Map.of(LIST, List.of("10.0.0.0/8"));

    private EndedShareFixture() {
    }

    /** Has {@code group} of {@code account} name the list, in a mock of the EC2 service. */
    public static void nameTheList(Ec2Service ec2, String account, String region, SecurityGroup group) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("-1");
        permission.setPrefixListIds(List.of(new PrefixListId(LIST, null)));
        group.setIpPermissionsEgress(List.of(permission));
        lenient().when(ec2.getManagedPrefixListEntries(anyString(), anyString(), any())).thenThrow(new AwsException(
                "InvalidPrefixListID.NotFound", "The prefix list (" + LIST + ") does not exist.", 400));
        lenient().when(ec2.policyPrefixLists(account, region, List.of(group))).thenReturn(RANGES);
    }
}
