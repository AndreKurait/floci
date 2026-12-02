package io.floci.aws.services.appsync;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppSyncResourceTypeTest {

    @Test
    void preservesManagementAndAuthorizationResourcePaths() {
        assertThat(AppSyncResourceType.API.resource("api")).isEqualTo("apis/api");
        assertThat(AppSyncResourceType.DATA_SOURCE.resource("api", "source"))
                .isEqualTo("apis/api/datasources/source");
        assertThat(AppSyncResourceType.FUNCTION.resource("api", "function"))
                .isEqualTo("apis/api/functions/function");
        assertThat(AppSyncResourceType.RESOLVER.resource("api", "Query", "field"))
                .isEqualTo("apis/api/types/Query/resolvers/field");
        assertThat(AppSyncResourceType.FIELD.resource("api", "Query", "field"))
                .isEqualTo("apis/api/types/Query/fields/field");
        assertThat(AppSyncResourceType.API_RESOURCES.resource("api")).isEqualTo("apis/api/*");
        assertThat(AppSyncResourceType.CHANNEL_NAMESPACE.resource("api", "namespace"))
                .isEqualTo("apis/api/channelNamespace/namespace");
        assertThat(AppSyncResourceType.SOURCE_API_ASSOCIATION.resource("merged", "association"))
                .isEqualTo("apis/merged/sourceApiAssociations/association");
    }

    @Test
    void rejectsMissingOrExtraIdentifiersInsteadOfSilentlyFormattingTheWrongResource() {
        assertThatThrownBy(() -> AppSyncResourceType.SOURCE_API_ASSOCIATION.resource("merged"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppSyncResourceType.API.resource("api", "extra"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
