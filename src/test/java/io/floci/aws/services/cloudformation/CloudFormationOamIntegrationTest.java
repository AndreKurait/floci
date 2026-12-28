package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.oam.OamService;
import io.floci.aws.services.oam.model.OamLink;
import io.floci.aws.services.oam.model.OamSink;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::Oam::Sink} and {@code AWS::Oam::Link}, and who may change them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationOamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String METRIC = "AWS::CloudWatch::Metric";
    private static final String LOGS = "AWS::Logs::LogGroup";

    @Inject
    OamService oam;

    @Test
    void aSinkAndItsLinkChangeInPlaceAndRollBack() {
        deploy("CreateStack", root, template("one", METRIC, ""), "CREATE_COMPLETE");
        String sink = sink().getArn();
        String link = link().getArn();
        assertHas("one", List.of(METRIC), sink, link);

        deploy("UpdateStack", root, template("two", LOGS, CfnStackWaits.failingResourceAfter("Link")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one", List.of(METRIC), sink, link);

        deploy("UpdateStack", root, template("two", LOGS, ""), "UPDATE_COMPLETE");
        assertHas("two", List.of(LOGS), sink, link);

        deleteStack(root);
        assertThrows(AwsException.class, () -> inAccount(() -> oam.getSink(sink)));
        assertThrows(AwsException.class, () -> inAccount(() -> oam.getLink(link)));
    }

    @Test
    void aSinkAndItsLinkAreChangedAndDeletedOnlyByWhoMayDoItToThem() {
        assertCreateRefused(caller(STACKS_ONLY, allow("oam:CreateSink", "oam:TagResource", "oam:CreateLink")),
                template("one", METRIC, ""), "oam:PutSinkPolicy", ":sink/");
        deleteStack(root);
        deploy("CreateStack", root, template("one", METRIC, ""), "CREATE_COMPLETE");
        String sink = sink().getArn();
        String link = link().getArn();
        String tags = allow("oam:TagResource", "oam:UntagResource");
        assertUpdateRefused(caller(STACKS_ONLY, tags, statement("Allow", "oam:PutSinkPolicy", sink + "-other"),
                statement("Allow", "oam:UpdateLink", link)), "oam:PutSinkPolicy on resource: " + sink);
        assertUpdateRefused(caller(STACKS_ONLY, tags, statement("Allow", "oam:PutSinkPolicy", sink),
                statement("Allow", "oam:UpdateLink", link + "-other")), "oam:UpdateLink on resource: " + link);
        deploy("UpdateStack", caller(STACKS_ONLY, tags, statement("Allow", "oam:PutSinkPolicy", sink),
                statement("Allow", "oam:UpdateLink", link)), template("two", LOGS, ""), "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "oam:DeleteSink", sink),
                statement("Allow", "oam:DeleteLink", link)));
    }

    @Test
    void aLinkIsMadeOnlyToASinkThatLetsTheAccountIn() {
        String sink = inAccount(() -> oam.createSink("closed", Map.of(), REGION)).getArn();
        createAs(root, resource("AWS::Oam::Link", """
                "SinkIdentifier": "%s", "LabelTemplate": "$AccountName", "ResourceTypes": ["%s"]"""
                .formatted(sink, METRIC)), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("does not allow this source account to perform oam:CreateLink"));
        inAccount(() -> {
            oam.deleteSink(sink);
            return null;
        });
    }

    private void assertUpdateRefused(Map<String, String> caller, String request) {
        deploy("UpdateStack", caller, template("two", LOGS, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + request));
        assertHas("one", List.of(METRIC), sink().getArn(), link().getArn());
    }

    private void assertHas(String value, List<String> resourceTypes, String sinkArn, String linkArn) {
        OamSink sink = sink();
        assertEquals(sinkArn, sink.getArn());
        assertThat(sink.getPolicy(), containsString("\"Sid\":\"" + value + "\""));
        assertEquals(Map.of("Owner", value), StackTags.others(sink.getTags()));
        OamLink link = link();
        assertEquals(linkArn, link.getArn());
        assertEquals(account, link.getLabel());
        assertEquals(resourceTypes, link.getResourceTypes());
        assertEquals("one".equals(value)
                ? Map.of("MetricConfiguration", Map.of("Filter", "Namespace = 'AWS/EC2'")) : Map.of(),
                link.getLinkConfiguration());
        assertEquals(Map.of("Owner", value), StackTags.others(link.getTags()));
    }

    private OamSink sink() {
        return inAccount(() -> oam.listSinks(REGION)).getFirst();
    }

    private OamLink link() {
        return inAccount(() -> oam.listLinks(REGION)).getFirst();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private String template(String value, String resourceType, String more) {
        String filter = "one".equals(value)
                ? "\"LinkConfiguration\": {\"MetricConfiguration\": {\"Filter\": \"Namespace = 'AWS/EC2'\"}}," : "";
        return """
                {"Resources": {
                  "Sink": {"Type": "AWS::Oam::Sink", "Properties": {"Name": "monitoring", "Tags": {"Owner": "%1$s"},
                    "Policy": {"Version": "2012-10-17", "Statement": [{"Sid": "%1$s", "Effect": "Allow",
                      "Principal": {"AWS": "%2$s"}, "Resource": "*",
                      "Action": ["oam:CreateLink", "oam:UpdateLink"]}]}}},
                  "Link": {"Type": "AWS::Oam::Link", "Properties": {"SinkIdentifier": {"Ref": "Sink"},
                    "LabelTemplate": "$AccountName", %3$s "ResourceTypes": ["%4$s"],
                    "Tags": {"Owner": "%1$s"}}}%5$s}}"""
                .formatted(value, account, filter, resourceType, more);
    }
}
