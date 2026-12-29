package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateInstanceNetworkInterfaceSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.RequestLaunchTemplateData;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;

/**
 * The condition keys of an instance and of the network interface of its launch that no member of theirs is named as:
 * the metadata options, the market, the instance profile and the public address, of a launch by what it asks for, else
 * by its launch template, and of an instance by what it has.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2LaunchKeysIamIntegrationTest extends Ec2ConditionKeysFixture {

    private static final String ALLOWED = "DryRunOperation";
    private static final String REFUSED = "UnauthorizedOperation";

    /**
     * The EC2 user guide's policies on the metadata service, by which a launch has to require the use of IMDSv2 and may
     * give the token at most three hops.
     */
    @Test
    void theGuidesPoliciesLaunchOnlyWithTokensAndAFewHops() throws Exception {
        String tokens = template(data -> data.metadataOptions(options -> options.httpTokens("required")));
        String hops = template(data -> data.metadataOptions(options -> options.httpTokens("required")
                .httpPutResponseHopLimit(4)));
        String policy = policy(allow("ec2:RunInstances"),
                deny("ec2:RunInstances", "instance/*", "StringNotEquals", "ec2:MetadataHttpTokens", "required"),
                deny("ec2:RunInstances", "instance/*", "NumericGreaterThan", "ec2:MetadataHttpPutResponseHopLimit",
                        "3"));
        as(policy, caller -> {
            launch(caller, REFUSED, launch -> { });
            launch(caller, REFUSED, launch -> launch.metadataOptions(options -> options.httpTokens("optional")));
            launch(caller, ALLOWED, launch -> launch.metadataOptions(options -> options.httpTokens("required")));
            launch(caller, ALLOWED, launch -> launch.metadataOptions(options -> options.httpTokens("required")
                    .httpPutResponseHopLimit(3)));
            launch(caller, REFUSED, launch -> launch.metadataOptions(options -> options.httpTokens("required")
                    .httpPutResponseHopLimit(4)));
            launch(caller, ALLOWED, from(tokens));
            launch(caller, REFUSED, from(tokens).andThen(launch -> launch.metadataOptions(options -> options
                    .httpTokens("optional"))));
            launch(caller, REFUSED, from(hops));
        });
    }

    /** An On-Demand launch asks for no market, and one from a template takes the template's where it asks for none. */
    @Test
    void aLaunchIsCheckedOnTheMarketItIsFrom() throws Exception {
        String spot = template(data -> data.instanceMarketOptions(market -> market.marketType("spot")));
        String policy = policy(allow("ec2:RunInstances"),
                deny("ec2:RunInstances", "instance/*", "StringNotEquals", "ec2:InstanceMarketType", "on-demand"));
        as(policy, caller -> {
            launch(caller, ALLOWED, launch -> { });
            launch(caller, REFUSED, launch -> launch.instanceMarketOptions(market -> market.marketType("spot")));
            launch(caller, REFUSED, from(spot));
        });
        as(policy(allow("ec2:RunInstances"),
                deny("ec2:RunInstances", "instance/*", "StringNotEquals", "ec2:InstanceMarketType",
                        "spot")), caller -> {
            launch(caller, REFUSED, launch -> { });
            launch(caller, ALLOWED, from(spot));
        });
    }

    @Test
    void aLaunchIsCheckedOnTheProfileItGivesItsInstance() throws Exception {
        String web = profile("web");
        String other = profile("other");
        String named = template(data -> data.iamInstanceProfile(profile -> profile.name(name(web))));
        String policy = policy(allow("iam:PassRole"), allow("ec2:RunInstances"),
                deny("ec2:RunInstances", "instance/*", "ArnNotEquals", "ec2:InstanceProfile", web));
        as(policy, caller -> {
            launch(caller, REFUSED, launch -> { });
            launch(caller, ALLOWED, launch -> launch.iamInstanceProfile(profile -> profile.arn(web)));
            launch(caller, ALLOWED, launch -> launch.iamInstanceProfile(profile -> profile.name(name(web))));
            launch(caller, REFUSED, launch -> launch.iamInstanceProfile(profile -> profile.arn(other)));
            launch(caller, ALLOWED, from(named));
            launch(caller, REFUSED, from(named).andThen(launch -> launch.iamInstanceProfile(profile -> profile
                    .arn(other))));
        });
    }

    /** By what the launch asks for: one that leaves the public address to its subnet asks for none. */
    @Test
    void aLaunchIsCheckedOnThePublicAddressItAsksFor() throws Exception {
        String open = template(data -> data.networkInterfaces(LaunchTemplateInstanceNetworkInterfaceSpecificationRequest
                .builder().deviceIndex(0).associatePublicIpAddress(true).build()));
        String policy = policy(allow("ec2:RunInstances"),
                deny("ec2:RunInstances", "network-interface/*", "Bool", "ec2:AssociatePublicIpAddress", "true"));
        as(policy, caller -> {
            launch(caller, ALLOWED, launch -> { });
            launch(caller, REFUSED, launch -> launch.networkInterfaces(placed -> placed.deviceIndex(0)
                    .associatePublicIpAddress(true)));
            launch(caller, ALLOWED, launch -> launch.networkInterfaces(placed -> placed.deviceIndex(0)
                    .associatePublicIpAddress(false)));
            launch(caller, REFUSED, from(open));
        });
    }

    /** An instance keeps what its launch gave it, by which a request on it is checked. */
    @Test
    void aStopIsCheckedOnWhatTheInstanceHas() throws Exception {
        String web = profile("held");
        String plain = instance(launch -> { });
        String spot = instance(launch -> launch.instanceMarketOptions(market -> market.marketType("spot"))
                .metadataOptions(options -> options.httpTokens("required"))
                .iamInstanceProfile(profile -> profile.arn(web)));
        for (String[] condition : List.of(new String[] {"StringEquals", "ec2:InstanceMarketType", "spot"},
                new String[] {"StringEquals", "ec2:MetadataHttpTokens", "required"},
                new String[] {"ArnEquals", "ec2:InstanceProfile", web})) {
            as(policy(allow("ec2:StopInstances", "instance/*", condition[0], condition[1], condition[2])),
                    caller -> {
                        assertAwsError(ALLOWED, 412, () -> caller.stopInstances(r -> r.instanceIds(spot).dryRun(true)));
                        assertAwsError(REFUSED, 403, () -> caller.stopInstances(r -> r.instanceIds(plain)
                                .dryRun(true)));
                    });
        }
        as(policy(allow("ec2:StopInstances", "instance/*", "StringEquals", "ec2:InstanceMarketType",
                "on-demand")), caller -> {
            assertAwsError(ALLOWED, 412, () -> caller.stopInstances(r -> r.instanceIds(plain).dryRun(true)));
            assertAwsError(REFUSED, 403, () -> caller.stopInstances(r -> r.instanceIds(spot).dryRun(true)));
        });
    }

    /**
     * The guide: "These condition keys control the use of the RunInstances and the ModifyInstanceMetadataOptions APIs",
     * by "a parameter in the API call". So a change is checked on the tokens it asks for, whatever the instance has,
     * and on the instance's where it asks for none.
     */
    @Test
    void aChangeOfTheMetadataOptionsIsCheckedOnWhatItAsksFor() throws Exception {
        String optional = instance(launch -> launch.metadataOptions(options -> options.httpTokens("optional")));
        String required = instance(launch -> launch.metadataOptions(options -> options.httpTokens("required")));
        String change = "ec2:ModifyInstanceMetadataOptions";
        as(policy(allow(change),
                deny(change, "instance/*", "StringNotEquals", "ec2:MetadataHttpTokens", "required")), caller -> {
            assertAwsError(REFUSED, 403, () -> caller.modifyInstanceMetadataOptions(r -> r.instanceId(required)
                    .httpTokens("optional").dryRun(true)));
            assertAwsError(ALLOWED, 412, () -> caller.modifyInstanceMetadataOptions(r -> r.instanceId(optional)
                    .httpTokens("required").dryRun(true)));
            assertAwsError(ALLOWED, 412, () -> caller.modifyInstanceMetadataOptions(r -> r.instanceId(required)
                    .httpPutResponseHopLimit(2).dryRun(true)));
            assertAwsError(REFUSED, 403, () -> caller.modifyInstanceMetadataOptions(r -> r.instanceId(optional)
                    .httpPutResponseHopLimit(2).dryRun(true)));
        });
    }

    private void launch(Ec2Client caller, String answer, Consumer<RunInstancesRequest.Builder> with) {
        assertAwsError(answer, ALLOWED.equals(answer) ? 412 : 403, () -> caller.runInstances(dryRun(with)));
    }

    private static Consumer<RunInstancesRequest.Builder> from(String template) {
        return launch -> launch.launchTemplate(named -> named.launchTemplateId(template));
    }

    private String template(Consumer<RequestLaunchTemplateData.Builder> data) {
        RequestLaunchTemplateData.Builder given = RequestLaunchTemplateData.builder().imageId(IMAGE);
        data.accept(given);
        String template = admin.createLaunchTemplate(r -> r.launchTemplateName("launch-keys-" + UUID.randomUUID())
                .launchTemplateData(given.build())).launchTemplate().launchTemplateId();
        cleanup.register(() -> admin.deleteLaunchTemplate(r -> r.launchTemplateId(template)));
        return template;
    }
}
