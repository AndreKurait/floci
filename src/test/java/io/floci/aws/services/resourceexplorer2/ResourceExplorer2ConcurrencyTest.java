package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.resourceexplorer2.model.Index;
import io.floci.aws.services.resourceexplorer2.model.IndexState;
import io.floci.aws.services.resourceexplorer2.model.IndexType;
import io.floci.aws.services.resourceexplorer2.model.SearchFilter;
import io.floci.aws.services.resourceexplorer2.model.View;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** A call that has read an index or view and not yet written: the call that comes second waits for it. */
class ResourceExplorer2ConcurrencyTest {

    private static final String REGION = "eu-west-1";
    private static final String OTHER_REGION = "eu-central-1";

    private final ReadStore<Index> indexes = new ReadStore<>();
    private final ReadStore<View> views = new ReadStore<>();
    private final InMemoryStorage<String, String> defaultViews = new InMemoryStorage<>();
    @SuppressWarnings("unchecked")
    private final ResourceExplorer2Service service = new ResourceExplorer2Service(mock(Instance.class),
            new RegionResolver("us-east-1", "000000000000"), JacksonConfig.jsonMapper(), indexes, views, defaultViews);

    private String index;
    private String view;

    @BeforeEach
    void createAnIndexWithAView() {
        index = service.createIndex(REGION, Map.of()).arn();
        view = createView("first");
    }

    @Test
    void aViewDeletedDuringItsUpdateStaysDeleted() throws Exception {
        views.reads.parkNextRead();

        assertOperationWaitsForParkedStore(views.reads,
                () -> service.updateView(view, new SearchFilter("service:s3"), null), () -> service.deleteView(view));

        assertEquals(List.of(), viewNames());
    }

    @Test
    void aViewTaggedDuringItsUpdateKeepsBoth() throws Exception {
        views.reads.parkNextRead();

        assertOperationWaitsForParkedStore(views.reads,
                () -> service.updateView(view, new SearchFilter("service:s3"), null),
                () -> service.tagResource(view, Map.of("team", "search")));

        assertEquals("service:s3", service.getView(view).filters().filterString());
        assertEquals(Map.of("team", "search"), service.listTags(view));
    }

    @Test
    void anIndexDeletedDuringTheChangeOfItsTypeStaysDeleted() throws Exception {
        indexes.reads.parkNextRead();

        assertOperationWaitsForParkedStore(indexes.reads,
                () -> service.updateIndexType(index, IndexType.AGGREGATOR), () -> service.deleteIndex(index));

        assertEquals(IndexState.DELETED, indexes.get(index).orElseThrow().state());
    }

    @Test
    void onlyOneOfTwoIndexesBecomesTheAggregator() throws Exception {
        String other = service.createIndex(OTHER_REGION, Map.of()).arn();
        indexes.reads.parkNextRead();

        assertOperationWaitsForParkedStore(indexes.reads,
                () -> service.updateIndexType(index, IndexType.AGGREGATOR),
                () -> assertConflict(() -> service.updateIndexType(other, IndexType.AGGREGATOR)));

        assertEquals(IndexType.LOCAL, service.getIndex(OTHER_REGION).type());
    }

    @Test
    void aViewDeletedWhileItBecomesTheDefaultLeavesNoDefault() throws Exception {
        views.reads.parkNextRead();

        assertOperationWaitsForParkedStore(views.reads,
                () -> service.associateDefaultView(REGION, view), () -> service.deleteView(view));

        assertEquals(Optional.empty(), defaultViews.get(REGION));
    }

    @Test
    void anIndexDeletedDuringASetupTakesTheNewViewWithIt() throws Exception {
        indexes.reads.parkNextRead();

        assertOperationWaitsForParkedStore(indexes.reads, () -> setUp("second"), () -> service.deleteIndex(index));

        assertEquals(List.of(), viewNames());
        assertEquals(Optional.empty(), defaultViews.get(REGION));
    }

    @Test
    void theSecondOfTwoSetupsUsesTheIndexOfTheFirst() throws Exception {
        service.deleteIndex(index);
        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        indexes.reads.parkNextRead();

        assertOperationWaitsForParkedStore(indexes.reads,
                () -> first.set(setUp("one")), () -> second.set(setUp("two")));

        String created = indexOf(first.get());
        assertEquals(service.getIndex(REGION).arn(), created);
        assertEquals(created, indexOf(second.get()));
    }

    @Test
    void twoViewsOfARegionDoNotGetOneName() throws Exception {
        views.reads.parkNextRead();

        assertOperationWaitsForParkedStore(views.reads,
                () -> createView("second"), () -> assertConflict(() -> createView("second")));

        assertEquals(List.of("first", "second"), viewNames());
    }

    private static void assertConflict(Runnable call) {
        assertEquals("ConflictException", assertThrows(AwsException.class, call::run).getErrorCode());
    }

    private String setUp(String viewName) {
        return service.createResourceExplorerSetup(List.of(REGION), viewName, null);
    }

    private String indexOf(String task) {
        JsonNode outcome = service.getResourceExplorerSetup(task, null, null).at("/Regions/0/Index");
        assertEquals("SUCCEEDED", outcome.at("/Status").asString());
        return outcome.at("/Index/Arn").asString();
    }

    private String createView(String name) {
        return service.createView(REGION, name, null, null, null, null).viewArn();
    }

    private List<String> viewNames() {
        return views.scan(_ -> true).stream().map(View::viewName).sorted().toList();
    }

    /** Holds an armed call once it has read an entry or looked through all of them. */
    private static final class ReadStore<V> extends InMemoryStorage<String, V> {

        private final ParkingStore<V> reads = new ParkingStore<>();

        @Override
        public Optional<V> get(String key) {
            Optional<V> found = super.get(key);
            reads.get(key);
            return found;
        }

        @Override
        public List<V> scan(Predicate<String> keyFilter) {
            List<V> found = super.scan(keyFilter);
            reads.get("scan");
            return found;
        }
    }
}
