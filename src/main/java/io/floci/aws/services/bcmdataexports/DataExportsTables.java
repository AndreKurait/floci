package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * The tables a Data Exports query can select from, as the Data Exports user guide's table dictionary names them. The
 * list is the vendored {@code aws/data-exports-tables.json}, which {@code tools/aws/fetch_data_exports_tables.py} reads
 * from the guide and nothing else writes. A missing or malformed file is a build defect, so loading fails.
 */
final class DataExportsTables {

    private static final String RESOURCE_NAME = "aws/data-exports-tables.json";
    private static final Set<String> NAMES = VendoredResources.read(RESOURCE_NAME, "Data Exports tables",
            DataExportsTables::names);

    private DataExportsTables() {
    }

    /** Whether Data Exports has a table of this name: "The column names and table names are case-sensitive". */
    static boolean has(String name) {
        return NAMES.contains(name);
    }

    private static Set<String> names(InputStream input) {
        Set<String> names = new HashSet<>();
        for (JsonNode table : JacksonConfig.jsonMapper().readTree(input).path("tables")) {
            String name = JsonNodes.asText(table.path("name"), null);
            if (name == null || name.isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " holds a table without its name: " + table);
            }
            names.add(name);
        }
        if (names.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " holds no table");
        }
        return Set.copyOf(names);
    }
}
