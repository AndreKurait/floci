package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Export;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An export that another stack imports keeps its value and stays, as recorded against a real account: an update
 * that changes it, or leaves it out, ends UPDATE_ROLLBACK_COMPLETE with the reason {@code Update canceled. Cannot
 * update export X as it is in use by Y.} (a removal says {@code Delete canceled. Cannot delete export ...}), and
 * DeleteStack on the stack that exports it is answered and not run: the stack keeps its status and says why. Nothing
 * is deleted by the refusal, and it ends with the importer: when that is deleted, or no longer imports the name,
 * the same update or delete goes through.
 *
 * <p>An export belongs to one account and one Region. A second stack in another Region or account that exports the
 * same name has an export of its own: no importer here holds it, and it holds none of the importers here. An
 * importer there does not find the export here ("No export named ... found"), so it holds nothing here.
 */
@QuarkusTest
class CloudFormationExportInUseIntegrationTest {

    private static final String STACK_TYPE = "AWS::CloudFormation::Stack";
    private static final String OTHER_ACCOUNT = "000000000042";

    /** A stack and the client of the account and Region it lives in, deleted in reverse order of creation. */
    private record Deployed(CloudFormationClient client, String name) {
    }

    @Inject
    CloudFormationService service;

    private final List<Deployed> deployed = new ArrayList<>();
    private final List<CloudFormationClient> clients = new ArrayList<>();
    private CloudFormationClient cfn;
    private String suffix;
    private String exportName;
    private String exporter;
    private String importer;

    @BeforeEach
    void setUp() {
        suffix = Long.toString(System.nanoTime(), 36);
        exportName = "shared-" + suffix;
        exporter = "exporter-" + suffix;
        importer = "importer-" + suffix;
        cfn = client("test", Region.US_EAST_1);
    }

    @AfterEach
    void cleanUp() {
        try {
            for (Deployed stack : deployed.reversed()) {
                CfnStackWaits.deleteStack(stack.client(), stack.name());
            }
        } finally {
            clients.forEach(CloudFormationClient::close);
        }
    }

    @Test
    void changingAnImportedExportRollsTheUpdateBackAndKeepsItsValue() {
        exportedAndImported(false);

        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(updateRefusal(importer), latestReason(exporter, "UPDATE_ROLLBACK_IN_PROGRESS"));
        assertEquals("one", exported(cfn, exportName));
        assertEquals("one", CfnStackWaits.output(describe(exporter), "Shared"));
        assertEquals("CREATE_COMPLETE", describe(importer).stackStatusAsString());
    }

    @Test
    void anUpdateThatLeavesTheImportedExportAloneStillGoesThrough() {
        exportedAndImported(true);

        CfnStackWaits.updateStack(cfn, exporter, exporting("one", "changed", true, true, ""), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(cfn, exporter, exporting("one", "changed", true, false, ""), "UPDATE_COMPLETE");

        assertEquals("one", exported(cfn, exportName));
        assertNull(exported(cfn, "spare-" + suffix), "an export nobody imports can be dropped");
    }

    @Test
    void removingAnImportedExportRollsTheUpdateBackAndKeepsIt() {
        exportedAndImported(true);

        CfnStackWaits.updateStack(cfn, exporter, exporting("one", "holder", false, true, ""),
                "UPDATE_ROLLBACK_COMPLETE");

        List<StackEvent> events = stackEvents(exporter);
        List<StackEvent> refused = events.subList(events.size() - 4, events.size());
        assertEquals(List.of("UPDATE_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS",
                        "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS", "UPDATE_ROLLBACK_COMPLETE"),
                refused.stream().map(StackEvent::resourceStatusAsString).toList());
        assertEquals("User Initiated", refused.getFirst().resourceStatusReason());
        assertEquals(removalRefusal(importer), refused.get(1).resourceStatusReason());
        assertEquals("one", exported(cfn, exportName));
        assertEquals("spare", exported(cfn, "spare-" + suffix));
    }

    @Test
    void deletingTheExportingStackIsCanceledWhileAnotherStackImportsIt() {
        exportedAndImported(false);

        cfn.deleteStack(request -> request.stackName(exporter));

        Stack kept = describe(exporter);
        assertEquals("CREATE_COMPLETE", kept.stackStatusAsString());
        assertEquals(removalRefusal(importer), kept.stackStatusReason());
        assertEquals(removalRefusal(importer), stackEvents(exporter).getLast().resourceStatusReason());
        assertEquals("one", exported(cfn, exportName));
        assertEquals("CREATE_COMPLETE", cfn.describeStackResources(request -> request.stackName(exporter))
                .stackResources().getFirst().resourceStatusAsString());

        delete(cfn, importer);
        delete(cfn, exporter);
        assertNull(exported(cfn, exportName));
    }

    @Test
    void aCanceledDeleteFailsTheFutureOfACallerThatWaitsForTheDeletion() throws Exception {
        exportedAndImported(false);

        Future<?> deletion = service.deleteStack(exporter, "us-east-1", "000000000000");

        ExecutionException failure = assertThrows(ExecutionException.class, deletion::get);
        assertEquals(removalRefusal(importer), failure.getCause().getMessage());
        assertEquals("CREATE_COMPLETE", describe(exporter).stackStatusAsString());
    }

    @Test
    void theExportIsHeldUntilTheLastImporterIsGone() {
        exportedAndImported(false);
        String second = "second-importer-" + suffix;
        deploy(cfn, second, importing(second, exportName, ""), "CREATE_COMPLETE");

        delete(cfn, importer);
        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(updateRefusal(second), latestReason(exporter, "UPDATE_ROLLBACK_IN_PROGRESS"));

        delete(cfn, second);
        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""), "UPDATE_COMPLETE");
        assertEquals("two", exported(cfn, exportName));
    }

    @Test
    void aStackThatImportsItsOwnExportsOldValueIsNotLockedByIt() {
        deploy(cfn, exporter, exporting("one", "holder", true, false, ""), "CREATE_COMPLETE");
        String copy = "," + parameter("Copy", "/export-in-use/" + suffix + "/copy",
                "{\"Fn::ImportValue\":\"" + exportName + "\"}");

        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, copy), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(cfn, exporter, exporting("three", "holder", true, false, copy), "UPDATE_COMPLETE");
        assertEquals("three", exported(cfn, exportName));

        delete(cfn, exporter);
        assertNull(exported(cfn, exportName));
    }

    @Test
    void anImporterThatNoLongerImportsTheNameReleasesTheExport() {
        exportedAndImported(false);

        CfnStackWaits.updateStack(cfn, importer, importing(importer, null, ""), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""), "UPDATE_COMPLETE");

        assertEquals("two", exported(cfn, exportName));
    }

    @Test
    void anImporterWhoseCreateRolledBackHoldsNothing() {
        deploy(cfn, exporter, exporting("one", "holder", true, false, ""), "CREATE_COMPLETE");
        deploy(cfn, importer, importing(importer, exportName, CfnStackWaits.failingResourceAfter("Mirror")),
                "ROLLBACK_COMPLETE");

        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""), "UPDATE_COMPLETE");

        assertEquals("two", exported(cfn, exportName));
    }

    @Test
    void anImporterWhoseUpdateRolledBackStillHoldsTheExportItImported() {
        exportedAndImported(false);

        CfnStackWaits.updateStack(cfn, importer,
                importing(importer, null, CfnStackWaits.failingResourceAfter("Mirror")), "UPDATE_ROLLBACK_COMPLETE");
        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(updateRefusal(importer), latestReason(exporter, "UPDATE_ROLLBACK_IN_PROGRESS"));
        assertEquals("one", exported(cfn, exportName));
    }

    /**
     * What a second stack in another Region or account sees: an export of the same name there is its own. An
     * importer here does not hold it, and the stack that exports it is not held by what imports this one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"region", "account"})
    void anExportOfTheSameNameInAnotherRegionOrAccountIsNotHeldByTheImporterHere(String scope) {
        CloudFormationClient elsewhere = elsewhere(scope);
        exportedAndImported(false);
        deploy(elsewhere, exporter, exporting("elsewhere", "holder", true, false, ""), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(elsewhere, exporter, exporting("elsewhere-two", "holder", true, false, ""),
                "UPDATE_COMPLETE");
        assertEquals("elsewhere-two", exported(elsewhere, exportName));

        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("one", exported(cfn, exportName));
        assertEquals("elsewhere-two", exported(elsewhere, exportName));

        delete(elsewhere, exporter);
    }

    /**
     * What a second stack in another Region or account sees of an export here: none. Its import fails ("No export
     * named ... found"), so it holds nothing, and the export here changes and goes as if nothing imported it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"region", "account"})
    void anImporterInAnotherRegionOrAccountFindsNoExportAndHoldsNone(String scope) {
        CloudFormationClient elsewhere = elsewhere(scope);
        deploy(cfn, exporter, exporting("one", "holder", true, false, ""), "CREATE_COMPLETE");
        String stranger = "stranger-" + suffix;

        deploy(elsewhere, stranger, importing(stranger, exportName, ""), "ROLLBACK_COMPLETE");
        assertTrue(elsewhere.describeStackEvents(request -> request.stackName(stranger)).stackEvents().stream()
                .anyMatch(event -> event.resourceStatusReason() != null
                        && event.resourceStatusReason().contains("No export named " + exportName)));

        CfnStackWaits.updateStack(cfn, exporter, exporting("two", "holder", true, false, ""), "UPDATE_COMPLETE");
        assertEquals("two", exported(cfn, exportName));
        delete(cfn, exporter);
        assertNull(exported(cfn, exportName));
    }

    private String updateRefusal(String importingStack) {
        return "Update canceled. Cannot update export " + exportName + " as it is in use by " + importingStack + ".";
    }

    private String removalRefusal(String importingStack) {
        return "Delete canceled. Cannot delete export " + exportName + " as it is in use by " + importingStack + ".";
    }

    private void exportedAndImported(boolean withSpare) {
        deploy(cfn, exporter, exporting("one", "holder", true, withSpare, ""), "CREATE_COMPLETE");
        deploy(cfn, importer, importing(importer, exportName, ""), "CREATE_COMPLETE");
    }

    private CloudFormationClient elsewhere(String scope) {
        return "region".equals(scope)
                ? client("test", Region.US_WEST_2)
                : client(OTHER_ACCOUNT, Region.US_EAST_1);
    }

    private CloudFormationClient client(String account, Region region) {
        CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), account, region);
        clients.add(client);
        return client;
    }

    private void deploy(CloudFormationClient client, String name, String template, String status) {
        deployed.add(new Deployed(client, name));
        CfnStackWaits.createStack(client, name, template, status);
    }

    private void delete(CloudFormationClient client, String name) {
        CfnStackWaits.deleteStack(client, name);
        deployed.remove(new Deployed(client, name));
    }

    private Stack describe(String name) {
        return cfn.describeStacks(request -> request.stackName(name)).stacks().getFirst();
    }

    /** The stack's own events, oldest first. */
    private List<StackEvent> stackEvents(String name) {
        List<StackEvent> events = new ArrayList<>(cfn.describeStackEvents(request -> request.stackName(name))
                .stackEvents().stream()
                .filter(event -> STACK_TYPE.equals(event.resourceType()) && name.equals(event.logicalResourceId()))
                .toList());
        Collections.reverse(events);
        return events;
    }

    private String latestReason(String name, String status) {
        return stackEvents(name).reversed().stream()
                .filter(event -> status.equals(event.resourceStatusAsString()))
                .findFirst().orElseThrow().resourceStatusReason();
    }

    private String exported(CloudFormationClient client, String name) {
        return client.listExports().exports().stream().filter(export -> name.equals(export.name()))
                .map(Export::value).findFirst().orElse(null);
    }

    /** A stack that exports {@code Shared} (and, with {@code spare}, a second name nobody imports). */
    private String exporting(String label, String holderValue, boolean shared, boolean spare, String more) {
        List<String> outputs = new ArrayList<>();
        if (shared) {
            outputs.add("\"Shared\":{\"Value\":\"" + label + "\",\"Export\":{\"Name\":\"" + exportName + "\"}}");
        }
        if (spare) {
            outputs.add("\"Spare\":{\"Value\":\"spare\",\"Export\":{\"Name\":\"spare-" + suffix + "\"}}");
        }
        return "{\"Resources\":{"
                + parameter("Holder", "/export-in-use/" + suffix + "/" + exporter, "\"" + holderValue + "\"")
                + more + "}" + (outputs.isEmpty() ? "" : ",\"Outputs\":{" + String.join(",", outputs) + "}") + "}";
    }

    /** A stack whose one resource holds the value of {@code imported}, or a constant when that is null. */
    private String importing(String stack, String imported, String more) {
        return "{\"Resources\":{"
                + parameter("Mirror", "/export-in-use/" + suffix + "/" + stack,
                        imported == null ? "\"none\"" : "{\"Fn::ImportValue\":\"" + imported + "\"}")
                + more + "}}";
    }

    private String parameter(String logicalId, String name, String valueJson) {
        return "\"" + logicalId + "\":{\"Type\":\"AWS::SSM::Parameter\",\"Properties\":{\"Name\":\"" + name
                + "\",\"Type\":\"String\",\"Value\":" + valueJson + "}}";
    }
}
