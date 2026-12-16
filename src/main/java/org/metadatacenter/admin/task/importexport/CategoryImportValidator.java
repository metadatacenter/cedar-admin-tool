package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Checks an export's categories before {@code impex-importAll} empties either store.
 *
 * <p>An export made by a current {@code impex-exportAll} holds a manifest and a {@code categories} directory with one
 * archive per category. Each archive holds the category's graph node and the arcs that end at it: the
 * {@code CONTAINSCATEGORY} arc from its parent, the {@code OWNSCATEGORY} arc from its owner and the role arcs from the
 * users and groups it is shared with. An artifact's assignment to a category is the {@code CONTAINSARTIFACT} arc from
 * the category, which the artifact's own archive records.
 *
 * <p>The checks establish that the categories form one tree, that every arc names a user, group, category or artifact
 * the export holds, and that the manifest agrees with the archives. Any problem refuses the whole import, so a damaged
 * category export can neither be skipped nor restored in part. An export with neither a manifest nor a category
 * directory predates category backup. It imports as before, and the assignments its artifacts record are counted and
 * reported as not restored.
 */
public final class CategoryImportValidator {

  /** The roles a user or group can hold on a category. */
  static final Set<RelationLabel> GRANT_LABELS = EnumSet.of(
      RelationLabel.VIEWER_ROLE, RelationLabel.CLASSIFIER_ROLE, RelationLabel.EDITOR_ROLE, RelationLabel.MANAGER_ROLE);

  /**
   * The labels only an arc that starts or ends at a category carries. Of these, only {@code CONTAINSARTIFACT} can end
   * at an artifact, and none can end at a user or group.
   */
  private static final Set<RelationLabel> CATEGORY_ONLY_LABELS = EnumSet.of(
      RelationLabel.CONTAINSCATEGORY, RelationLabel.CONTAINSARTIFACT, RelationLabel.OWNSCATEGORY,
      RelationLabel.CLASSIFIER_ROLE);

  /** The resource types a category can be assigned to. A folder cannot. */
  static final Set<CedarResourceType> ASSIGNABLE_TYPES = EnumSet.of(
      CedarResourceType.FIELD, CedarResourceType.ELEMENT, CedarResourceType.TEMPLATE, CedarResourceType.INSTANCE,
      CedarResourceType.VALUE_CONSTRAINT);

  private static final String ID = NodeProperty.Label.ID;
  private static final String RESOURCE_TYPE = NodeProperty.Label.RESOURCE_TYPE;

  private final List<String> errors = new ArrayList<>();
  private final Set<String> userIds = new HashSet<>();
  private final Set<String> groupIds = new HashSet<>();
  private final Map<String, CategoryRestorePlan.Category> categories = new LinkedHashMap<>();
  private final Map<String, List<String>> assignments = new LinkedHashMap<>();
  private int skippedLegacyAssignments;

  private CategoryImportValidator() {
  }

  /**
   * Checks the export's categories against its users, groups and resources, and returns the plan a restore follows.
   *
   * @param importPath       the export's root directory, which may hold the manifest and the category directory
   * @param categoryArchives every archive in the category directory
   * @param userArchives     every user archive
   * @param groupArchives    every group archive
   * @param resourceArchives every folder and artifact archive
   */
  public static CategoryRestorePlan validate(Path importPath, List<Path> categoryArchives, List<Path> userArchives,
                                             List<Path> groupArchives, List<Path> resourceArchives) {
    CategoryImportValidator validator = new CategoryImportValidator();
    Path manifest = importPath.resolve(ImportExportConstants.MANIFEST_FILE);
    Path categoryDir = importPath.resolve(ImportExportConstants.CATEGORIES_DIR);
    boolean hasManifest = Files.exists(manifest);
    boolean hasCategoryDir = Files.isDirectory(categoryDir);
    CategoryRestorePlan.Mode mode = hasManifest || hasCategoryDir
        ? CategoryRestorePlan.Mode.RESTORE : CategoryRestorePlan.Mode.NOT_IN_EXPORT;

    if (hasManifest) {
      validator.checkManifest(manifest, hasCategoryDir, categoryDir, categoryArchives.size());
    } else if (hasCategoryDir) {
      validator.errors.add(manifest + ": missing manifest for the category archives");
    } else if (Files.exists(categoryDir)) {
      validator.errors.add(categoryDir + ": it is not a directory");
    }

    validator.readPrincipals(userArchives, validator.userIds, "user");
    validator.readPrincipals(groupArchives, validator.groupIds, "group");

    List<CategoryRestorePlan.Category> ordered = List.of();
    if (mode == CategoryRestorePlan.Mode.RESTORE) {
      for (Path archive : categoryArchives) {
        validator.inspectCategory(archive);
      }
      ordered = validator.checkTree();
      validator.checkAuxiliaryArcs(userArchives);
      validator.checkAuxiliaryArcs(groupArchives);
    }
    validator.collectAssignments(resourceArchives, mode);

    if (!validator.errors.isEmpty()) {
      return new CategoryRestorePlan(mode, List.copyOf(validator.errors), List.of(), Map.of(), 0);
    }
    Map<String, List<String>> frozen = new LinkedHashMap<>();
    validator.assignments.forEach((artifact, ids) -> frozen.put(artifact, List.copyOf(ids)));
    return new CategoryRestorePlan(mode, List.of(), ordered, java.util.Collections.unmodifiableMap(frozen),
        validator.skippedLegacyAssignments);
  }

  private void checkManifest(Path manifest, boolean hasCategoryDir, Path categoryDir, int archiveCount) {
    JsonNode content;
    try (InputStream in = Files.newInputStream(manifest)) {
      content = JsonMapper.STRICT_MAPPER.readTree(in);
    } catch (IOException e) {
      errors.add(manifest + ": it cannot be read (" + e.getMessage() + ")");
      return;
    }
    if (!(content instanceof ObjectNode)) {
      errors.add(manifest + ": it holds no JSON object");
      return;
    }
    JsonNode version = content.get(ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY);
    if (version == null || !version.isInt() || version.asInt() < 1) {
      errors.add(manifest + ": it records no valid " + ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY);
    } else if (version.asInt() > ImportExportConstants.MANIFEST_FORMAT_VERSION) {
      errors.add(manifest + ": format version " + version.asInt() + " is newer than this tool reads ("
          + ImportExportConstants.MANIFEST_FORMAT_VERSION + ")");
    }
    JsonNode complete = content.get(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY);
    if (complete == null || !complete.isBoolean()) {
      errors.add(manifest + ": it records no valid " + ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY);
    } else if (!complete.asBoolean()) {
      errors.add(manifest + ": the export could not read every category, so its category tree is incomplete");
    }
    JsonNode count = content.get(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY);
    if (count == null || !count.isInt() || count.asInt() < 0) {
      errors.add(manifest + ": it records no valid " + ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY);
      return;
    }
    if (!hasCategoryDir) {
      // A copy of the export can drop an empty directory, which is harmless when the manifest records no archives.
      if (count.asInt() == 0) {
        return;
      }
      errors.add(manifest + ": it records " + count.asInt() + " category archives, but " + categoryDir
          + " is missing or not a directory");
    } else if (count.asInt() != archiveCount) {
      errors.add(manifest + ": it records " + count.asInt() + " category archives, but " + categoryDir + " holds "
          + archiveCount);
    }
  }

  /** Reads the identifier of each user or group. An unreadable archive is reported by the archive checks. */
  private void readPrincipals(List<Path> archives, Set<String> ids, String kind) {
    for (Path archive : archives) {
      try (ZipFile zip = new ZipFile(archive.toFile())) {
        JsonNode node = archivedPart(zip, ImportExportConstants.NODE_SUFFIX);
        String id = node == null ? null : text(node.get(ID));
        if (id != null) {
          ids.add(id);
        }
      } catch (IOException e) {
        // The user and group archive checks refuse an unreadable archive.
      }
    }
  }

  private void inspectCategory(Path archive) {
    JsonNode node;
    JsonNode arcs;
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      node = archivedPart(zip, ImportExportConstants.NODE_SUFFIX);
      arcs = archivedPart(zip, ImportExportConstants.INCOMING_SUFFIX);
    } catch (IOException e) {
      errors.add(archive + ": it cannot be read (" + e.getMessage() + ")");
      return;
    }
    if (!(node instanceof ObjectNode)) {
      errors.add(archive + ": it holds no category graph node");
      return;
    }
    if (CedarResourceType.forValue(Objects.toString(text(node.get(RESOURCE_TYPE)), "")) != CedarResourceType.CATEGORY) {
      errors.add(archive + ": its graph node is not a category");
      return;
    }
    String id = text(node.get(ID));
    if (id == null || id.isBlank()) {
      errors.add(archive + ": the category has no @id");
      return;
    }
    try {
      var iri = java.net.URI.create(id);
      if (iri.getHost() == null || !Set.of("https", "http").contains(iri.getScheme())
          || iri.getQuery() != null || iri.getFragment() != null || iri.getUserInfo() != null
          || !iri.getRawPath().matches("/categories/[A-Za-z0-9_-]+")) {
        errors.add(archive + ": invalid category @id " + id);
      }
    } catch (IllegalArgumentException e) {
      errors.add(archive + ": invalid category @id " + id);
    }
    for (String key : List.of(NodeProperty.Label.CREATED_ON, NodeProperty.Label.LAST_UPDATED_ON,
        NodeProperty.Label.CREATED_BY, NodeProperty.Label.LAST_UPDATED_BY)) {
      optionalText(archive, id, node, key);
    }
    for (String key : List.of(NodeProperty.Label.CREATED_ON_TS, NodeProperty.Label.LAST_UPDATED_ON_TS)) {
      if (node.hasNonNull(key) && (!node.get(key).isIntegralNumber() || !node.get(key).canConvertToLong()))
        errors.add(archive + ": invalid category timestamp " + key);
    }
    String name = text(node.get(NodeProperty.Label.NAME));
    if (name == null || name.isBlank()) {
      errors.add(archive + ": the category " + id + " has no name");
    }
    String description = optionalText(archive, id, node, NodeProperty.Label.DESCRIPTION);
    String identifier = optionalText(archive, id, node, NodeProperty.Label.IDENTIFIER);
    String parentId = optionalText(archive, id, node, NodeProperty.Label.PARENT_CATEGORY_ID);
    if (parentId != null && parentId.isBlank()) {
      errors.add(archive + ": the category " + id + " has a blank parentCategoryId");
    }
    String ownedBy = optionalText(archive, id, node, NodeProperty.Label.OWNED_BY);

    if (!(arcs instanceof ArrayNode arcArray)) {
      errors.add(archive + ": the category " + id + " has no incoming arcs array");
      return;
    }
    List<String> parentArcs = new ArrayList<>();
    List<String> ownerArcs = new ArrayList<>();
    List<CategoryRestorePlan.Grant> grants = new ArrayList<>();
    for (int i = 0; i < arcArray.size(); i++) {
      JsonNode arc = arcArray.get(i);
      String source = arc == null ? null : text(arc.get("sourceId"));
      String target = arc == null ? null : text(arc.get("targetId"));
      String labelText = arc == null ? null : text(arc.get("label"));
      RelationLabel label = labelText == null ? null : RelationLabel.forValue(labelText);
      if (source == null || source.isBlank() || target == null || label == null) {
        errors.add(archive + ": incoming arc at index " + i + " lacks a source, a target or a known label");
        continue;
      }
      if (!id.equals(target)) {
        errors.add(archive + ": incoming arc at index " + i + " ends at " + target + ", not at the category " + id);
        continue;
      }
      if (label == RelationLabel.CONTAINSCATEGORY) {
        parentArcs.add(source);
      } else if (label == RelationLabel.OWNSCATEGORY) {
        ownerArcs.add(source);
      } else if (GRANT_LABELS.contains(label)) {
        boolean known = userIds.contains(source) || groupIds.contains(source);
        if (!known) {
          errors.add(archive + ": the category " + id + " grants " + label.getValue() + " to " + source
              + ", which is no user or group in the export");
        } else {
          grants.add(new CategoryRestorePlan.Grant(source, label));
        }
      } else {
        errors.add(archive + ": incoming arc at index " + i + " has the label " + label.getValue()
            + ", which no arc ending at a category carries");
      }
    }

    if (parentId == null && !parentArcs.isEmpty()) {
      errors.add(archive + ": the root category " + id + " is contained in " + parentArcs);
    }
    if (parentId != null && (parentArcs.size() != 1 || !parentId.equals(parentArcs.get(0)))) {
      errors.add(archive + ": the category " + id + " records the parent " + parentId
          + " but is contained in " + parentArcs);
    }
    String ownerId = null;
    if (ownerArcs.size() > 1) {
      errors.add(archive + ": the category " + id + " has " + ownerArcs.size() + " owners " + ownerArcs);
    } else if (ownerArcs.size() == 1) {
      ownerId = ownerArcs.get(0);
      if (!userIds.contains(ownerId)) {
        errors.add(archive + ": the category " + id + " is owned by " + ownerId + ", which is no user in the export");
      }
      if (ownedBy != null && !ownedBy.equals(ownerId)) {
        errors.add(archive + ": the category " + id + " records the owner " + ownedBy
            + " but its ownership arc starts at " + ownerId);
      }
    } else if (ownedBy != null) {
      errors.add(archive + ": the category " + id + " records the owner " + ownedBy + " but has no ownership arc");
    }

    CategoryRestorePlan.Category category = new CategoryRestorePlan.Category(archive, id, parentId, name, description,
        identifier, ownerId, List.copyOf(grants), node);
    CategoryRestorePlan.Category existing = categories.putIfAbsent(id, category);
    if (existing != null) {
      errors.add(archive + ": duplicate category @id " + id + " (also in " + existing.archive() + ")");
    }
  }

  /** Checks that the categories form one tree with unique sibling names, and returns them parents first. */
  private List<CategoryRestorePlan.Category> checkTree() {
    if (categories.isEmpty()) {
      return List.of();
    }
    List<CategoryRestorePlan.Category> roots = categories.values().stream()
        .filter(CategoryRestorePlan.Category::isRoot).toList();
    if (roots.isEmpty()) {
      errors.add("The export's categories have no root category");
    } else if (roots.size() > 1) {
      errors.add("The export's categories have " + roots.size() + " root categories: "
          + roots.stream().map(CategoryRestorePlan.Category::id).toList());
    }

    Map<String, List<CategoryRestorePlan.Category>> children = new HashMap<>();
    Map<String, String> siblingNames = new HashMap<>();
    for (CategoryRestorePlan.Category category : categories.values()) {
      if (category.isRoot()) {
        continue;
      }
      if (!categories.containsKey(category.parentId())) {
        errors.add(category.archive() + ": the parent " + category.parentId() + " of the category " + category.id()
            + " is not in the export");
        continue;
      }
      children.computeIfAbsent(category.parentId(), p -> new ArrayList<>()).add(category);
      if (category.name() != null) {
        String key = category.parentId() + "\u0000" + category.name().toLowerCase(Locale.ROOT);
        String clash = siblingNames.putIfAbsent(key, category.id());
        if (clash != null) {
          errors.add(category.archive() + ": the category " + category.id() + " has the same name as its sibling "
              + clash + ", ignoring case");
        }
      }
    }

    if (roots.size() != 1) {
      return List.of();
    }
    // Parents first, siblings by name, so the restore is deterministic. A category the walk never reaches sits on a
    // cycle, or below one.
    List<CategoryRestorePlan.Category> ordered = new ArrayList<>();
    Deque<CategoryRestorePlan.Category> queue = new ArrayDeque<>(roots);
    Set<String> reached = new HashSet<>();
    while (!queue.isEmpty()) {
      CategoryRestorePlan.Category next = queue.removeFirst();
      if (!reached.add(next.id())) {
        continue;
      }
      ordered.add(next);
      List<CategoryRestorePlan.Category> below = new ArrayList<>(children.getOrDefault(next.id(), List.of()));
      below.sort(Comparator.comparing((CategoryRestorePlan.Category c) -> Objects.toString(c.name(), ""))
          .thenComparing(CategoryRestorePlan.Category::id));
      queue.addAll(below);
    }
    for (CategoryRestorePlan.Category category : categories.values()) {
      if (!reached.contains(category.id()) && categories.containsKey(Objects.toString(category.parentId(), ""))) {
        errors.add(category.archive() + ": the category " + category.id()
            + " cannot be reached from the root category; its ancestors form a cycle or include a category missing "
            + "from the export");
      }
    }
    return ordered;
  }

  /** A user or group archive cannot hold an arc that starts or ends at a category. */
  private void checkAuxiliaryArcs(List<Path> archives) {
    for (Path archive : archives) {
      JsonNode arcs = readArcs(archive);
      if (!(arcs instanceof ArrayNode array)) {
        continue;
      }
      for (JsonNode arc : array) {
        String source = text(arc.get("sourceId"));
        RelationLabel label = RelationLabel.forValue(Objects.toString(text(arc.get("label")), ""));
        if (categories.containsKey(source) || (label != null && CATEGORY_ONLY_LABELS.contains(label))) {
          errors.add(archive + ": the arc " + label + " from " + source
              + " involves a category but ends at a user or group");
        }
      }
    }
  }

  /**
   * Collects the {@code CONTAINSARTIFACT} arcs the resource archives record. With categories in the export, each must
   * start at an exported category and end at the archive's own artifact. Without them, each is counted as an
   * assignment the import cannot restore.
   */
  private void collectAssignments(List<Path> resourceArchives, CategoryRestorePlan.Mode mode) {
    for (Path archive : resourceArchives) {
      JsonNode node;
      JsonNode arcs;
      try (ZipFile zip = new ZipFile(archive.toFile())) {
        node = archivedPart(zip, ImportExportConstants.NODE_SUFFIX);
        arcs = archivedPart(zip, ImportExportConstants.INCOMING_SUFFIX);
      } catch (IOException e) {
        // The resource archive checks refuse an unreadable archive.
        continue;
      }
      if (!(arcs instanceof ArrayNode array) || !(node instanceof ObjectNode)) {
        continue;
      }
      String artifactId = text(node.get(ID));
      CedarResourceType type = CedarResourceType.forValue(Objects.toString(text(node.get(RESOURCE_TYPE)), ""));
      for (JsonNode arc : array) {
        String source = text(arc.get("sourceId"));
        String target = text(arc.get("targetId"));
        RelationLabel label = RelationLabel.forValue(Objects.toString(text(arc.get("label")), ""));
        boolean fromCategory = categories.containsKey(source);
        boolean categoryLabel = label != null && CATEGORY_ONLY_LABELS.contains(label);
        if (!fromCategory && !categoryLabel) {
          continue;
        }
        if (mode == CategoryRestorePlan.Mode.NOT_IN_EXPORT) {
          if (label == RelationLabel.CONTAINSARTIFACT) {
            skippedLegacyAssignments++;
          }
          continue;
        }
        if (label != RelationLabel.CONTAINSARTIFACT) {
          errors.add(archive + ": the arc " + label + " from " + source + " cannot end at a folder or artifact");
          continue;
        }
        if (!fromCategory) {
          errors.add(archive + ": it is assigned to the category " + source + ", which is not in the export");
          continue;
        }
        if (artifactId == null || !artifactId.equals(target)) {
          errors.add(archive + ": its assignment to the category " + source + " ends at " + target
              + ", not at the archive's own node " + artifactId);
          continue;
        }
        if (type == null || !ASSIGNABLE_TYPES.contains(type)) {
          errors.add(archive + ": it is assigned to the category " + source + ", but a "
              + (type == null ? "node of unknown type" : type.getValue()) + " cannot be assigned to a category");
          continue;
        }
        List<String> assigned = assignments.computeIfAbsent(artifactId, a -> new ArrayList<>());
        if (!assigned.contains(source)) {
          assigned.add(source);
        }
      }
    }
  }

  private String optionalText(Path archive, String id, JsonNode node, String key) {
    JsonNode value = node.get(key);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isTextual()) {
      errors.add(archive + ": the category " + id + " has a " + key + " that is not text");
      return null;
    }
    return value.asText();
  }

  private static JsonNode readArcs(Path archive) {
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      return archivedPart(zip, ImportExportConstants.INCOMING_SUFFIX);
    } catch (IOException e) {
      return null;
    }
  }

  private static JsonNode archivedPart(ZipFile zip, String name) throws IOException {
    ZipEntry entry = zip.getEntry(name);
    if (entry == null) {
      return null;
    }
    try (InputStream in = zip.getInputStream(entry)) {
      return JsonMapper.STRICT_MAPPER.readTree(in);
    }
  }

  private static String text(JsonNode node) {
    return node != null && node.isTextual() ? node.asText() : null;
  }
}
