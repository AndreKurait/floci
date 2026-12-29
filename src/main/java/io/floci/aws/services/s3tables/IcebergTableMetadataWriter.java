package io.floci.aws.services.s3tables;

import io.floci.aws.services.s3.model.ServiceWriter;

import java.util.Map;

/**
 * Writes the first metadata file of an Iceberg table that {@code CreateTable} describes with a schema, as S3 Tables
 * does: the table's metadata location then names a file an Iceberg client can load.
 */
public interface IcebergTableMetadataWriter {

    /**
     * Writes the metadata {@code iceberg}, the request's {@code metadata.iceberg}, describes as the first metadata
     * file under {@code warehouseLocation}, and answers its location, or null when it writes none for a table it
     * accepts. Metadata that does not describe an Iceberg table, properties without a schema included, is refused
     * with {@code BadRequestException}.
     *
     * @param writer the service principal that writes it, whom the policy of the table's KMS key has to let use the key
     */
    String writeInitialMetadata(ServiceWriter writer, String warehouseLocation, Map<?, ?> iceberg);
}
