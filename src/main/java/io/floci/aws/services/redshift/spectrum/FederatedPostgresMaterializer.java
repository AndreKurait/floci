package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Preserves the original PostgreSQL materializer API while sharing the generalized implementation. */
@ApplicationScoped
@Typed(FederatedPostgresMaterializer.class)
public class FederatedPostgresMaterializer extends FederatedMaterializer {
    private final FederatedMaterializer delegate;

    @Inject
    public FederatedPostgresMaterializer(FederatedMaterializer delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
    }

    public FederatedPostgresMaterializer(FederatedTargetResolver targetResolver,
                                        ExternalMetadataWriter metadataWriter, EmulatorConfig config) {
        this(new FederatedMaterializer(targetResolver, metadataWriter, config));
    }

    FederatedPostgresMaterializer(FederatedTargetResolver targetResolver, ExternalMetadataWriter metadataWriter) {
        this(new FederatedMaterializer(targetResolver, metadataWriter));
    }

    FederatedPostgresMaterializer(FederatedTargetResolver targetResolver, ExternalMetadataWriter metadataWriter,
                                  long maxRows) {
        this(new FederatedMaterializer(targetResolver, metadataWriter, maxRows));
    }

    static FederatedPostgresMaterializer unconfigured() {
        return new FederatedPostgresMaterializer(FederatedMaterializer.unconfigured()) {
            @Override
            public void materialize(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                                    Set<String> tableNames, String clusterRegion) {
                throw new SpectrumSqlException("XX000", "Federated PostgreSQL materializer is not configured");
            }
        };
    }

    @Override
    public void materialize(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                            Set<String> tableNames, String clusterRegion) {
        delegate.materialize(backend, session, binding, tableNames, clusterRegion);
    }

    @Override
    public List<String> dropTableStatements(String clusterKey, String databaseName, String schemaName) {
        return delegate.dropTableStatements(clusterKey, databaseName, schemaName);
    }

    @Override
    public void finishCycle(BackendSql backend) {
        delegate.finishCycle(backend);
    }

    @Override
    public void finishCycle(BackendSql backend, boolean committed) {
        delegate.finishCycle(backend, committed);
    }

    @Override
    public void forgetSchema(String clusterKey, String databaseName, String schemaName) {
        delegate.forgetSchema(clusterKey, databaseName, schemaName);
    }

    @Override
    public void forgetCluster(String clusterKey) {
        delegate.forgetCluster(clusterKey);
    }

    @Override
    public void renameDatabase(String clusterKey, String from, String to) {
        delegate.renameDatabase(clusterKey, from, to);
    }
}
