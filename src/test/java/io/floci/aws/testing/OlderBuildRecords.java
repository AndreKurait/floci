package io.floci.aws.testing;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.elasticache.ElastiCacheQueryHandler;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.rds.RdsQueryHandler;
import io.quarkus.arc.Arc;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Makes resources of RDS, DocumentDB, Neptune and ElastiCache as the builds did that stored a name in the letters a
 * request gives: by the operation's handler itself, which is past the entry that puts the names in lower case.
 */
public final class OlderBuildRecords {

    private OlderBuildRecords() {
    }

    /** Runs {@code action} of {@code service} ({@code rds}, {@code docdb}, {@code neptune} or {@code elasticache}). */
    public static void create(String service, String account, String region, String action, String... parameters) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            form.putSingle(parameters[i], parameters[i + 1]);
        }
        Response response = RequestScopes.callAs(account, region, () -> switch (service) {
            case "rds" -> handler(RdsQueryHandler.class).handle(action, form, region);
            case "docdb" -> handler(DocDbQueryHandler.class).handle(action, form, null);
            case "neptune" -> handler(NeptuneQueryHandler.class).handle(action, form, null);
            case "elasticache" -> handler(ElastiCacheQueryHandler.class).handle(action, form, region);
            default -> throw new IllegalArgumentException(service);
        });
        assertEquals(200, response.getStatus(), () -> action + ": " + response.getEntity());
    }

    private static <T> T handler(Class<T> type) {
        return Arc.container().instance(type).get();
    }
}
