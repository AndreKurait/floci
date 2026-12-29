package io.floci.aws.services.lakeformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.lakeformation.model.Condition;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.FilterCondition;
import io.floci.aws.services.lakeformation.model.LFTag;
import io.floci.aws.services.lakeformation.model.LFTagPair;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.ResourceInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@ApplicationScoped
public class MemoryLakeFormationStorage implements LakeFormationStorage {

    private final AccountAwareStorageBackend<DataLakeSettings> settingsStorage;
    private final AccountAwareStorageBackend<ResourceInfo> resourcesStorage;
    private final AccountAwareStorageBackend<PrincipalResourcePermissions> permissionsStorage;
    private final AccountAwareStorageBackend<LFTag> lfTagsStorage;
    private final AccountAwareStorageBackend<List<LFTagPair>> resourceTagsStorage;

    @Inject
    public MemoryLakeFormationStorage(StorageFactory storageFactory) {
        this.settingsStorage = storageFactory.create("lakeformation", "lakeformation-settings.json", new TypeReference<>() {});
        this.resourcesStorage = storageFactory.create("lakeformation", "lakeformation-resources.json", new TypeReference<>() {});
        this.permissionsStorage = storageFactory.create("lakeformation", "lakeformation-permissions.json", new TypeReference<>() {});
        this.lfTagsStorage = storageFactory.create("lakeformation", "lakeformation-tags.json", new TypeReference<>() {});
        this.resourceTagsStorage = storageFactory.create("lakeformation", "lakeformation-resource-tags.json", new TypeReference<>() {});
    }

    @Override
    public void putDataLakeSettings(String region, String catalogId, DataLakeSettings settings) {
        settingsStorage.put(region + ":" + catalogId, settings);
    }

    @Override
    public Optional<DataLakeSettings> getDataLakeSettings(String region, String catalogId) {
        return settingsStorage.get(region + ":" + catalogId);
    }

    @Override
    public void deleteDataLakeSettings(String region, String catalogId) {
        settingsStorage.delete(region + ":" + catalogId);
    }

    @Override
    public synchronized void registerResource(String region, String resourceArn, String roleArn, boolean useServiceLinkedRole, Boolean withFederation) {
        ResourceInfo info = new ResourceInfo();
        info.setResourceArn(resourceArn);
        info.setRoleArn(roleArn);
        info.setWithFederation(withFederation);
        // Use arn as key for storage
        resourcesStorage.put(region + ":" + resourceArn, info);
    }

    @Override
    public synchronized void updateResource(String region, String resourceArn, String roleArn, String expectedResourceOwnerAccount,
                               Boolean hybridAccessEnabled, Boolean withFederation) {
        String resourceKey = region + ":" + resourceArn;
        ResourceInfo existing = resourcesStorage.get(resourceKey)
                .orElseThrow(() -> new AwsException(
                        "EntityNotFoundException", "Resource not found", 400));
        // Work on a defensive copy so concurrent readers (DescribeResource, ListResources)
        // never observe a partially-mutated ResourceInfo: they see either the old complete
        // state or the new complete state, never a mix of field values.
        ResourceInfo updated = copyOf(existing);
        updated.setRoleArn(roleArn);
        if (expectedResourceOwnerAccount != null) {
            updated.setExpectedResourceOwnerAccount(expectedResourceOwnerAccount);
        }
        if (hybridAccessEnabled != null) {
            updated.setHybridAccessEnabled(hybridAccessEnabled);
        }
        if (withFederation != null) {
            updated.setWithFederation(withFederation);
        }
        resourcesStorage.put(resourceKey, updated);
    }

    private static ResourceInfo copyOf(ResourceInfo source) {
        ResourceInfo copy = new ResourceInfo();
        copy.setExpectedResourceOwnerAccount(source.getExpectedResourceOwnerAccount());
        copy.setHybridAccessEnabled(source.getHybridAccessEnabled());
        copy.setLastModified(source.getLastModified());
        copy.setResourceArn(source.getResourceArn());
        copy.setRoleArn(source.getRoleArn());
        copy.setVerificationStatus(source.getVerificationStatus());
        copy.setWithFederation(source.getWithFederation());
        copy.setWithPrivilegedAccess(source.getWithPrivilegedAccess());
        return copy;
    }

    @Override
    public synchronized void deregisterResource(String region, String resourceArn) {
        resourcesStorage.delete(region + ":" + resourceArn);
    }

    @Override
    public List<ResourceInfo> listResources(String region, List<FilterCondition> filterConditions, Integer maxResults, String nextToken) {
        // Deliberate omission: MaxResults and NextToken are ignored. All results fit on a single page.
        return resourcesStorage.scan(k -> k.startsWith(region + ":")).stream()
                .filter(r -> {
                    if (filterConditions != null) {
                        for (FilterCondition filterCondition : filterConditions) {
                            if ("RESOURCE_ARN".equals(filterCondition.getField())) {
                                String arn = r.getResourceArn();
                                List<String> values = filterCondition.getStringValueList();
                                if (values != null && !values.isEmpty()) {
                                    String op = filterCondition.getComparisonOperator();
                                    if ("EQ".equals(op)) {
                                        if (!values.contains(arn)) return false;
                                    } else if ("NE".equals(op)) {
                                        if (values.contains(arn)) return false;
                                    } else if ("BEGINS_WITH".equals(op)) {
                                        if (values.stream().noneMatch(arn::startsWith)) return false;
                                    } else {
                                        throw new AwsException("InvalidInputException", "Unsupported ComparisonOperator: " + op, 400);
                                    }
                                }
                            }
                        }
                    }
                    return true;
                })
                .collect(Collectors.toList());
    }

    @Override
    public Optional<ResourceInfo> describeResource(String region, String resourceArn) {
        return resourcesStorage.get(region + ":" + resourceArn);
    }

    @Override
    public void grantPermissions(String region, String catalogId, PrincipalResourcePermissions permissions) {
        String key = grantKeys(region, catalogId, permissions).stream().findFirst()
                .orElseGet(() -> region + ":" + buildPermissionsKey(catalogId, permissions));
        PrincipalResourcePermissions existing = permissionsStorage.get(key).orElse(null);
        if (existing != null) {
            if (permissions.getPermissions() != null) {
                List<String> current = new ArrayList<>(existing.getPermissions() != null ? existing.getPermissions() : List.of());
                for (String p : permissions.getPermissions()) {
                    if (!current.contains(p)) {
                        current.add(p);
                    }
                }
                existing.setPermissions(current);
            }
            if (permissions.getPermissionsWithGrantOption() != null) {
                List<String> current = new ArrayList<>(existing.getPermissionsWithGrantOption() != null ? existing.getPermissionsWithGrantOption() : List.of());
                for (String p : permissions.getPermissionsWithGrantOption()) {
                    if (!current.contains(p)) {
                        current.add(p);
                    }
                }
                existing.setPermissionsWithGrantOption(current);
            }
            permissionsStorage.put(key, existing);
        } else {
            permissionsStorage.put(key, permissions);
        }
    }

    @Override
    public void revokePermissions(String region, String catalogId, PrincipalResourcePermissions permissions) {
        grantKeys(region, catalogId, permissions).forEach(key -> permissionsStorage.get(key).ifPresent(existing -> {
            boolean empty = true;
            if (existing.getPermissions() != null && permissions.getPermissions() != null) {
                List<String> current = new ArrayList<>(existing.getPermissions());
                current.removeAll(permissions.getPermissions());
                existing.setPermissions(current);
                
                if (existing.getPermissionsWithGrantOption() != null) {
                    List<String> currentGrants = new ArrayList<>(existing.getPermissionsWithGrantOption());
                    currentGrants.removeAll(permissions.getPermissions());
                    existing.setPermissionsWithGrantOption(currentGrants);
                }
            }
            
            if (existing.getPermissionsWithGrantOption() != null && permissions.getPermissionsWithGrantOption() != null) {
                List<String> current = new ArrayList<>(existing.getPermissionsWithGrantOption());
                current.removeAll(permissions.getPermissionsWithGrantOption());
                existing.setPermissionsWithGrantOption(current);
            }

            if (existing.getPermissions() != null && !existing.getPermissions().isEmpty()) {
                empty = false;
            }
            if (existing.getPermissionsWithGrantOption() != null && !existing.getPermissionsWithGrantOption().isEmpty()) {
                empty = false;
            }

            if (empty) {
                permissionsStorage.delete(key);
            } else {
                permissionsStorage.put(key, existing);
            }
        }));
    }

    /**
     * The keys the principal's grant on the resource is stored under, compared as {@link #getResourceKey} names it now:
     * an earlier version kept each spelling of its database, table or catalog as a grant of its own, and a revoke takes
     * the permissions from all of them.
     */
    private List<String> grantKeys(String region, String catalogId, PrincipalResourcePermissions permissions) {
        String named = buildPermissionsKey(catalogId, permissions);
        return permissionsStorage.keys().stream()
                .filter(key -> key.startsWith(region + ":" + catalogId + ":"))
                .filter(key -> permissionsStorage.get(key)
                        .filter(held -> named.equals(buildPermissionsKey(catalogId, held))).isPresent())
                .sorted()
                .toList();
    }

    @Override
    public List<PrincipalResourcePermissions> listPermissions(String region, String catalogId, DataLakePrincipal principal, Resource resource, String resourceType, boolean includeRelated, Integer maxResults, String nextToken) {
        // Deliberate omission: MaxResults, NextToken, ResourceType, and IncludeRelated are ignored.
        // All results fit on a single page, and SDKs tolerate unset optional filters.
        String filterResourceKey = resource != null ? getResourceKey(catalogId, resource) : null;
        String principalId = principal != null ? principal.getDataLakePrincipalIdentifier() : null;
        String keyPrefix = principalId != null
                ? region + ":" + catalogId + ":" + principalId + ":"
                : region + ":" + catalogId + ":";
        return permissionsStorage.scan(k -> k.startsWith(keyPrefix)).stream()
                .filter(p -> {
                    if (principalId != null) {
                        if (p.getPrincipal() == null || !principalId.equals(p.getPrincipal().getDataLakePrincipalIdentifier())) {
                            return false;
                        }
                    }
                    if (filterResourceKey != null) {
                        if (p.getResource() == null || !filterResourceKey.equals(getResourceKey(catalogId, p.getResource()))) {
                            return false;
                        }
                    }
                    return true;
                })
                .collect(Collectors.toList());
    }

    @Override
    public void createLFTag(String region, String catalogId, String tagKey, List<String> tagValues) {
        LFTag tag = new LFTag();
        tag.setTagKey(tagKey);
        tag.setTagValues(tagValues);
        lfTagsStorage.put(region + ":" + catalogId + ":" + tagKey, tag);
    }

    @Override
    public Optional<LFTag> getLFTag(String region, String catalogId, String tagKey) {
        return lfTagsStorage.get(region + ":" + catalogId + ":" + tagKey);
    }

    @Override
    public void updateLFTag(String region, String catalogId, String tagKey, List<String> tagValuesToAdd, List<String> tagValuesToDelete) {
        lfTagsStorage.get(region + ":" + catalogId + ":" + tagKey).ifPresent(tag -> {
            List<String> currentValues = new ArrayList<>(tag.getTagValues() != null ? tag.getTagValues() : List.of());
            if (tagValuesToDelete != null) {
                currentValues.removeAll(tagValuesToDelete);
            }
            if (tagValuesToAdd != null) {
                for (String val : tagValuesToAdd) {
                    if (!currentValues.contains(val)) {
                        currentValues.add(val);
                    }
                }
            }
            tag.setTagValues(currentValues);
            lfTagsStorage.put(region + ":" + catalogId + ":" + tagKey, tag);
        });
    }

    @Override
    public void deleteLFTag(String region, String catalogId, String tagKey) {
        lfTagsStorage.delete(region + ":" + catalogId + ":" + tagKey);
    }

    @Override
    public List<LFTagPair> listLFTags(String region, String catalogId, String resourceShareType, Integer maxResults, String nextToken) {
        // Deliberate omission: MaxResults and NextToken are ignored. All results fit on a single page.
        return lfTagsStorage.scan(k -> k.startsWith(region + ":" + catalogId + ":")).stream()
                .map(tag -> {
                    LFTagPair pair = new LFTagPair();
                    pair.setCatalogId(catalogId);
                    pair.setTagKey(tag.getTagKey());
                    pair.setTagValues(tag.getTagValues());
                    return pair;
                })
                .collect(Collectors.toList());
    }

    @Override
    public void addLFTagsToResource(String region, String catalogId, Resource resource, List<LFTagPair> lfTags) {
        String resourceKey = region + ":" + catalogId + ":" + getResourceKey(catalogId, resource);
        List<LFTagPair> currentTags = resourceTagsStorage.get(resourceKey).orElse(new ArrayList<>());
        
        for (LFTagPair newTag : lfTags) {
            // Remove existing tag with same key if it exists, to replace values
            currentTags.removeIf(t -> t.getTagKey().equals(newTag.getTagKey()));
            currentTags.add(newTag);
        }
        
        resourceTagsStorage.put(resourceKey, currentTags);
    }

    @Override
    public List<LFTagPair> resourceLFTags(String region, String catalogId, Resource resource) {
        return resourceTagsStorage.get(region + ":" + catalogId + ":" + getResourceKey(catalogId, resource))
                .orElse(List.of()).stream().map(tag -> {
                    LFTagPair copy = new LFTagPair();
                    copy.setCatalogId(tag.getCatalogId());
                    copy.setTagKey(tag.getTagKey());
                    copy.setTagValues(tag.getTagValues());
                    return copy;
                }).toList();
    }

    @Override
    public void removeLFTagsFromResource(String region, String catalogId, Resource resource, List<LFTagPair> lfTags) {
        String resourceKey = region + ":" + catalogId + ":" + getResourceKey(catalogId, resource);
        resourceTagsStorage.get(resourceKey).ifPresent(currentTags -> {
            for (LFTagPair tagToRemove : lfTags) {
                for (LFTagPair currentTag : currentTags) {
                    if (currentTag.getTagKey().equals(tagToRemove.getTagKey())) {
                        if (currentTag.getTagValues() != null && tagToRemove.getTagValues() != null) {
                            List<String> updatedValues = new ArrayList<>(currentTag.getTagValues());
                            updatedValues.removeAll(tagToRemove.getTagValues());
                            currentTag.setTagValues(updatedValues);
                        }
                    }
                }
                currentTags.removeIf(t -> t.getTagValues() != null && t.getTagValues().isEmpty());
            }
            resourceTagsStorage.put(resourceKey, currentTags);
        });
    }

    /** A grant under a condition is another than the one without, or under another condition. */
    private static String conditionKey(Condition condition) {
        return condition == null ? "" : ":condition:"
                + URLEncoder.encode(String.valueOf(condition.getExpression()), StandardCharsets.UTF_8);
    }

    private String buildPermissionsKey(String catalogId, PrincipalResourcePermissions p) {
        String principalId = p.getPrincipal() != null ? p.getPrincipal().getDataLakePrincipalIdentifier() : "unknown";
        String resourceKey = p.getResource() != null ? getResourceKey(catalogId, p.getResource()) : "unknown";
        return catalogId + ":" + principalId + ":" + resourceKey + conditionKey(p.getCondition());
    }

    /**
     * A string naming the resource, the same for every spelling of it: Glue resolves a database's and a table's name
     * ignoring case, and a resource naming no catalog is in the request's. A table wildcard is every table of its
     * database whatever name stands beside it, as it is when a read is checked.
     */
    private static String getResourceKey(String catalogId, Resource r) {
        // Basic unique string representation of the resource union
        if (r.getCatalog() != null) {
            return "catalog:" + r.getCatalog().getId();
        }
        if (r.getDatabase() != null) {
            String cat = otherCatalog(r.getDatabase().getCatalogId(), catalogId);
            return cat + "database:" + glueName(r.getDatabase().getName());
        }
        if (r.getTable() != null) {
            String cat = otherCatalog(r.getTable().getCatalogId(), catalogId);
            if (r.getTable().getTableWildcard() != null) {
                return cat + "tableWildcard:" + glueName(r.getTable().getDatabaseName());
            }
            return cat + "table:" + glueName(r.getTable().getDatabaseName()) + ":" + glueName(r.getTable().getName());
        }
        if (r.getTableWithColumns() != null) {
            String cat = otherCatalog(r.getTableWithColumns().getCatalogId(), catalogId);
            StringBuilder sb = new StringBuilder(cat + "tableWithColumns:"
                    + glueName(r.getTableWithColumns().getDatabaseName()) + ":" + glueName(r.getTableWithColumns().getName()));
            if (r.getTableWithColumns().getColumnNames() != null && !r.getTableWithColumns().getColumnNames().isEmpty()) {
                sb.append(":cols:").append(r.getTableWithColumns().getColumnNames().stream().map(c -> URLEncoder.encode(c, StandardCharsets.UTF_8)).sorted().collect(Collectors.joining(",")));
            } else if (r.getTableWithColumns().getColumnWildcard() != null) {
                sb.append(":wildcard");
                if (r.getTableWithColumns().getColumnWildcard().getExcludedColumnNames() != null && !r.getTableWithColumns().getColumnWildcard().getExcludedColumnNames().isEmpty()) {
                    sb.append(":excl:").append(r.getTableWithColumns().getColumnWildcard().getExcludedColumnNames().stream().map(c -> URLEncoder.encode(c, StandardCharsets.UTF_8)).sorted().collect(Collectors.joining(",")));
                }
            }
            return sb.toString();
        }
        if (r.getDataLocation() != null) {
            String cat = otherCatalog(r.getDataLocation().getCatalogId(), catalogId);
            return cat + "dataLocation:" + r.getDataLocation().getResourceArn();
        }
        if (r.getDataCellsFilter() != null) {
            String cat = otherCatalog(r.getDataCellsFilter().getTableCatalogId(), catalogId);
            return cat + "dataCellsFilter:" + glueName(r.getDataCellsFilter().getDatabaseName()) + ":"
                    + glueName(r.getDataCellsFilter().getTableName()) + ":" + r.getDataCellsFilter().getName();
        }
        if (r.getLfTag() != null) {
            String cat = otherCatalog(r.getLfTag().getCatalogId(), catalogId);
            StringBuilder sb = new StringBuilder(cat + "lfTag:" + URLEncoder.encode(r.getLfTag().getTagKey(), StandardCharsets.UTF_8));
            if (r.getLfTag().getTagValues() != null) {
                sb.append("=").append(r.getLfTag().getTagValues().stream().map(v -> URLEncoder.encode(v, StandardCharsets.UTF_8)).sorted().collect(Collectors.joining(",")));
            }
            return sb.toString();
        }
        if (r.getLfTagExpression() != null) {
            String cat = otherCatalog(r.getLfTagExpression().getCatalogId(), catalogId);
            return cat + "lfTagExpression:" + r.getLfTagExpression().getName();
        }
        if (r.getLfTagPolicy() != null) {
            String cat = otherCatalog(r.getLfTagPolicy().getCatalogId(), catalogId);
            StringBuilder sb = new StringBuilder(cat + "lfTagPolicy:" + r.getLfTagPolicy().getResourceType());
            if (r.getLfTagPolicy().getExpressionName() != null) {
                sb.append(":exprName:").append(r.getLfTagPolicy().getExpressionName());
            }
            if (r.getLfTagPolicy().getExpression() != null) {
                sb.append(":expr:").append(r.getLfTagPolicy().getExpression().stream()
                        .map(e -> URLEncoder.encode(e.getTagKey(), StandardCharsets.UTF_8) + "=" + e.getTagValues().stream().map(v -> URLEncoder.encode(v, StandardCharsets.UTF_8)).sorted().collect(Collectors.joining(",")))
                        .sorted().collect(Collectors.joining(";")));
            }
            return sb.toString();
        }
        return "unknown";
    }

    private static String otherCatalog(String resourceCatalogId, String catalogId) {
        return resourceCatalogId == null || resourceCatalogId.equals(catalogId) ? ""
                : "catalog:" + resourceCatalogId + ":";
    }

    private static String glueName(String name) {
        return name == null ? null : GlueService.normalizeName(name);
    }
}
