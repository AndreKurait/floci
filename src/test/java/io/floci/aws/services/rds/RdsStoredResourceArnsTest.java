package io.floci.aws.services.rds;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RdsStoredResourceArnsTest {
    @Test
    void anUntaggedOwnerDoesNotBorrowTagsFromALegacyArnCollision() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), mock(RegionResolver.class));
        when(rds.storedTags(arn)).thenReturn(Map.of("Owner", "rds"));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.of(Map.of()));
        assertEquals(Map.of(), lookup.storedTags(arn));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of("Owner", "rds"), lookup.storedTags(arn));
        when(neptune.storedTags(arn)).thenReturn(Optional.of(Map.of("Owner", "neptune")));
        assertEquals(Map.of("Owner", "neptune"), lookup.storedTags(arn));
    }

    @Test
    void aDocumentDbOrNeptuneInstanceIsRecordedAsTheServiceThatOwnsItDescribesIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        NeptuneService neptune = mock(NeptuneService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, neptune,
                mock(RdsExportTaskService.class), mock(RegionResolver.class));
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceClass("db.r5.large");
        when(docdb.storedInstance(arn)).thenReturn(Optional.of(instance));
        when(docdb.storageEncrypted(instance)).thenReturn(true);
        List<String> members = List.of("DBInstanceClass", "Engine", "MultiAZ", "StorageEncrypted", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("docdb"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("true")), lookup.recordedValues(arn, members));
        NeptuneInstance graph = new NeptuneInstance();
        graph.setDbInstanceClass("db.r6g.large");
        when(neptune.storedInstance(arn)).thenReturn(Optional.of(graph));
        assertEquals(Map.of("DBInstanceClass", List.of("db.r6g.large"), "Engine", List.of("neptune"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("false")), lookup.recordedValues(arn, members));
        when(neptune.storedInstance(arn)).thenReturn(Optional.empty());
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        when(rds.storedInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A DB instance the table finds is the one RDS holds of the resource ID the request names, the one member the
     * table finds a DB instance by; another type is found by its names as before.
     */
    @Test
    void aDbInstanceTheTableFindsIsTheOneOfTheResourceIdTheRequestNames() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(NeptuneService.class), mock(RdsExportTaskService.class), mock(RegionResolver.class));
        when(rds.storedInstanceArnByResourceId("db-SOURCE", "us-east-1")).thenReturn(Optional.of(arn));
        List<String> member = List.of("SourceDbiResourceId");
        assertEquals(Optional.of(arn), lookup.findByMembers("db", member, List.of("db-SOURCE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of("db-GONE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of(), "us-east-1"));
        String proxy = "arn:aws:rds:us-east-1:000000000000:db-proxy:prx-1";
        when(rds.findStoredArn("proxy", List.of("shop"), "us-east-1")).thenReturn(Optional.of(proxy));
        assertEquals(Optional.of(proxy), lookup.findByMembers("proxy", List.of("DBProxyName"), List.of("shop"),
                "us-east-1"));
    }
}
