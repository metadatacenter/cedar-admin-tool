package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Corruption, linkage and identity checks of {@link CategoryImportValidator}. Each refusal case damages one part of a
 * minimal valid export: a root category owned by the administrator, two users and a group.
 */
class CategoryIntegrityTest {

  private static final String ROOT = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000000";
  private static final String CHILD = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000001";
  private static final String SIBLING = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000002";
  private static final String ADMIN = "https://metadatacenter.org/users/a0000000-0000-4000-8000-000000000001";
  private static final String USER = "https://metadatacenter.org/users/a0000000-0000-4000-8000-000000000002";
  private static final String GROUP = "https://repo.metadatacenter.org/groups/b0000000-0000-4000-8000-000000000001";
  private static final String TEMPLATE = "https://repo.metadatacenter.org/templates/d0000000-0000-4000-8000-000000000001";
  private static final String FIELD = "https://repo.metadatacenter.org/template-fields/d0000000-0000-4000-8000-000000000002";

  private static final String ID = NodeProperty.Label.ID;
  private static final String TYPE = NodeProperty.Label.RESOURCE_TYPE;
  private static final String NAME = NodeProperty.Label.NAME;
  private static final String PARENT = NodeProperty.Label.PARENT_CATEGORY_ID;
  private static final String OWNED_BY = NodeProperty.Label.OWNED_BY;

  @TempDir
  Path exportDir;

  private List<Path> users;
  private List<Path> groups;

  @BeforeEach
  void writePrincipals() throws IOException {
    users = List.of(archive("users/admin.zip", node(ADMIN, "user"), arcs()),
        archive("users/user.zip", node(USER, "user"), arcs()));
    groups = List.of(archive("groups/group.zip", node(GROUP, "group"), arcs(arc(USER, GROUP, "MEMBEROF"))));
  }

  // Manifest and directory state

  static Stream<Arguments> corruptManifests() {
    String v = ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY;
    String c = ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY;
    String n = ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY;
    return Stream.of(
        arguments("unparsable", "{", "it cannot be read"),
        arguments("array", "[1]", "it holds no JSON object"),
        arguments("no version", manifestJson(null, "true", "1"), "it records no valid " + v),
        arguments("text version", manifestJson("\"2\"", "true", "1"), "it records no valid " + v),
        arguments("zero version", manifestJson("0", "true", "1"), "it records no valid " + v),
        arguments("no completeness", manifestJson("2", null, "1"), "it records no valid " + c),
        arguments("text completeness", manifestJson("2", "\"true\"", "1"), "it records no valid " + c),
        arguments("no count", manifestJson("2", "true", null), "it records no valid " + n),
        arguments("negative count", manifestJson("2", "true", "-1"), "it records no valid " + n),
        arguments("text count", manifestJson("2", "true", "\"1\""), "it records no valid " + n));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptManifests")
  void aCorruptManifestIsRefused(String label, String manifest, String expected) throws IOException {
    List<Path> categories = List.of(root(rootNode(), rootArcs()));
    Files.writeString(exportDir.resolve(ImportExportConstants.MANIFEST_FILE), manifest);

    CategoryRestorePlan plan = validate(categories, List.of());

    assertRefused(plan, ImportExportConstants.MANIFEST_FILE + ": " + expected);
    assertEquals(CategoryRestorePlan.Mode.RESTORE, plan.mode());
  }

  @Test
  void aCategoryDirectoryWithoutManifestIsRefused() throws IOException {
    assertRefused(validate(List.of(root(rootNode(), rootArcs())), List.of()),
        "missing manifest for the category archives");
  }

  @Test
  void aCategoryPathThatIsAFileIsRefused() throws IOException {
    Files.writeString(exportDir.resolve(ImportExportConstants.CATEGORIES_DIR), "not a directory");

    CategoryRestorePlan plan = validate(List.of(), List.of());

    assertRefused(plan, "it is not a directory");
    assertEquals(CategoryRestorePlan.Mode.NOT_IN_EXPORT, plan.mode());
  }

  @Test
  void aManifestOfNoArchivesNeedsNoCategoryDirectory() throws IOException {
    manifest(0);

    CategoryRestorePlan plan = validate(List.of(), List.of());

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    assertEquals(CategoryRestorePlan.Mode.RESTORE, plan.mode());
    assertTrue(plan.categories().isEmpty());
  }

  // Malformed archives and graph nodes

  static Stream<Arguments> malformedArchives() {
    String node = rootNode().toString();
    String arcs = rootArcs().toString();
    return Stream.of(
        arguments("no node entry", entries(ImportExportConstants.INCOMING_SUFFIX, arcs),
            "it holds no category graph node"),
        arguments("node is an array", entries(ImportExportConstants.NODE_SUFFIX, "[]",
            ImportExportConstants.INCOMING_SUFFIX, arcs), "it holds no category graph node"),
        arguments("truncated node", entries(ImportExportConstants.NODE_SUFFIX, "{",
            ImportExportConstants.INCOMING_SUFFIX, arcs), "it cannot be read"),
        arguments("no arcs entry", entries(ImportExportConstants.NODE_SUFFIX, node), "has no incoming arcs array"),
        arguments("arcs is an object", entries(ImportExportConstants.NODE_SUFFIX, node,
            ImportExportConstants.INCOMING_SUFFIX, "{}"), "has no incoming arcs array"),
        arguments("truncated arcs", entries(ImportExportConstants.NODE_SUFFIX, node,
            ImportExportConstants.INCOMING_SUFFIX, "[{"), "it cannot be read"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedArchives")
  void aMalformedCategoryArchiveIsRefused(String label, Map<String, String> entries, String expected)
      throws IOException {
    Path archive = rawArchive("categories/c0/root.zip", entries);
    manifest(1);

    assertRefusedAt(validate(List.of(archive), List.of()), archive, expected);
  }

  @Test
  void anEmptyCategoryFileIsRefused() throws IOException {
    Path archive = exportDir.resolve("categories/c0/root.zip");
    Files.createDirectories(archive.getParent());
    Files.write(archive, new byte[0]);
    manifest(1);

    assertRefusedAt(validate(List.of(archive), List.of()), archive, "it cannot be read");
  }

  static Stream<Arguments> corruptNodes() {
    String base = "https://repo.metadatacenter.org/";
    return Stream.of(
        nodeCase("folder type", n -> n.put(TYPE, "folder"), "its graph node is not a category"),
        nodeCase("no type", n -> n.remove(TYPE), "its graph node is not a category"),
        nodeCase("no @id", n -> n.remove(ID), "the category has no @id"),
        nodeCase("blank @id", n -> n.put(ID, " "), "the category has no @id"),
        nodeCase("numeric @id", n -> n.put(ID, 42), "the category has no @id"),
        nodeCase("ftp scheme", n -> n.put(ID, "ftp://repo.metadatacenter.org/categories/c1"), "invalid category @id"),
        nodeCase("no host", n -> n.put(ID, "https:///categories/c1"), "invalid category @id"),
        nodeCase("query", n -> n.put(ID, ROOT + "?x=1"), "invalid category @id"),
        nodeCase("fragment", n -> n.put(ID, ROOT + "#x"), "invalid category @id"),
        nodeCase("user info", n -> n.put(ID, "https://u@repo.metadatacenter.org/categories/c1"),
            "invalid category @id"),
        nodeCase("folder path", n -> n.put(ID, base + "folders/c1"), "invalid category @id"),
        nodeCase("nested path", n -> n.put(ID, base + "categories/c1/c2"), "invalid category @id"),
        nodeCase("unparsable @id", n -> n.put(ID, base + "categories/c 1"), "invalid category @id"),
        nodeCase("numeric creator", n -> n.put(NodeProperty.Label.CREATED_BY, 7),
            "has a " + NodeProperty.Label.CREATED_BY + " that is not text"),
        nodeCase("boolean update date", n -> n.put(NodeProperty.Label.LAST_UPDATED_ON, true),
            "has a " + NodeProperty.Label.LAST_UPDATED_ON + " that is not text"),
        nodeCase("text timestamp", n -> n.put(NodeProperty.Label.CREATED_ON_TS, "soon"),
            "invalid category timestamp " + NodeProperty.Label.CREATED_ON_TS),
        nodeCase("fractional timestamp", n -> n.put(NodeProperty.Label.LAST_UPDATED_ON_TS, 1.5),
            "invalid category timestamp " + NodeProperty.Label.LAST_UPDATED_ON_TS),
        nodeCase("overflowing timestamp",
            n -> n.put(NodeProperty.Label.CREATED_ON_TS, new BigInteger("99999999999999999999")),
            "invalid category timestamp " + NodeProperty.Label.CREATED_ON_TS),
        nodeCase("no name", n -> n.remove(NAME), "has no name"),
        nodeCase("blank name", n -> n.put(NAME, "  "), "has no name"),
        nodeCase("numeric name", n -> n.put(NAME, 3), "has no name"),
        nodeCase("numeric description", n -> n.put(NodeProperty.Label.DESCRIPTION, 5),
            "has a " + NodeProperty.Label.DESCRIPTION + " that is not text"),
        nodeCase("array identifier", n -> n.putArray(NodeProperty.Label.IDENTIFIER),
            "has a " + NodeProperty.Label.IDENTIFIER + " that is not text"),
        nodeCase("blank parent", n -> n.put(PARENT, ""), "has a blank parentCategoryId"),
        nodeCase("numeric parent", n -> n.put(PARENT, 1), "has a " + PARENT + " that is not text"),
        nodeCase("numeric owner", n -> n.put(OWNED_BY, 1), "has a " + OWNED_BY + " that is not text"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptNodes")
  void aCorruptCategoryNodeIsRefused(String label, Consumer<ObjectNode> damage, String expected) throws IOException {
    ObjectNode node = rootNode();
    damage.accept(node);
    Path archive = root(node, rootArcs());
    manifest(1);

    assertRefusedAt(validate(List.of(archive), List.of()), archive, expected);
  }

  // Malformed incoming arcs and linkage

  static Stream<Arguments> corruptRootArcs() {
    String lacks = "incoming arc at index 1 lacks a source, a target or a known label";
    ObjectNode noSource = arc(USER, ROOT, "VIEWER_ROLE");
    noSource.remove("sourceId");
    ObjectNode noTarget = arc(USER, ROOT, "VIEWER_ROLE");
    noTarget.remove("targetId");
    ObjectNode numericLabel = arc(USER, ROOT, "VIEWER_ROLE");
    numericLabel.put("label", 3);
    return Stream.of(
        arcCase("null arc", a -> a.addNull(), lacks),
        arcCase("text arc", a -> a.add("arc"), lacks),
        arcCase("no source", a -> a.add(noSource), lacks),
        arcCase("blank source", a -> a.add(arc(" ", ROOT, "VIEWER_ROLE")), lacks),
        arcCase("no target", a -> a.add(noTarget), lacks),
        arcCase("unknown label", a -> a.add(arc(USER, ROOT, "SUPERVISOR_ROLE")), lacks),
        arcCase("numeric label", a -> a.add(numericLabel), lacks),
        arcCase("foreign target", a -> a.add(arc(USER, CHILD, "VIEWER_ROLE")),
            "incoming arc at index 1 ends at " + CHILD + ", not at the category " + ROOT),
        arcCase("artifact arc", a -> a.add(arc(TEMPLATE, ROOT, "CONTAINSARTIFACT")),
            "has the label " + RelationLabel.CONTAINSARTIFACT.getValue() + ", which no arc ending at a category carries"),
        arcCase("contained root", a -> a.add(arc(CHILD, ROOT, "CONTAINSCATEGORY")),
            "the root category " + ROOT + " is contained in [" + CHILD + "]"),
        arcCase("unknown grantee", a -> a.add(arc(FIELD, ROOT, "EDITOR_ROLE")),
            "to " + FIELD + ", which is no user or group in the export"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptRootArcs")
  void aCorruptIncomingArcIsRefused(String label, Consumer<ArrayNode> damage, String expected) throws IOException {
    ArrayNode arcs = rootArcs();
    damage.accept(arcs);
    Path archive = root(rootNode(), arcs);
    manifest(1);

    assertRefusedAt(validate(List.of(archive), List.of()), archive, expected);
  }

  static Stream<Arguments> brokenChildLinks() {
    ObjectNode parent = arc(ROOT, CHILD, "CONTAINSCATEGORY");
    ObjectNode ownedByUser = arc(USER, CHILD, "OWNSCATEGORY");
    return Stream.of(
        arguments("no parent arc", arcs(ownedByUser),
            "records the parent " + ROOT + " but is contained in []"),
        arguments("two parent arcs", arcs(parent, parent.deepCopy(), ownedByUser),
            "records the parent " + ROOT + " but is contained in [" + ROOT + ", " + ROOT + "]"),
        arguments("parent arc from a sibling", arcs(arc(SIBLING, CHILD, "CONTAINSCATEGORY"), ownedByUser),
            "records the parent " + ROOT + " but is contained in [" + SIBLING + "]"),
        arguments("two owners", arcs(parent, ownedByUser, arc(ADMIN, CHILD, "OWNSCATEGORY")),
            "has 2 owners [" + USER + ", " + ADMIN + "]"),
        arguments("owner arc disagrees", arcs(parent, arc(ADMIN, CHILD, "OWNSCATEGORY")),
            "records the owner " + USER + " but its ownership arc starts at " + ADMIN),
        arguments("no owner arc", arcs(parent), "records the owner " + USER + " but has no ownership arc"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("brokenChildLinks")
  void aChildWhoseArcsDisagreeWithItsNodeIsRefused(String label, ArrayNode childArcs, String expected)
      throws IOException {
    Path child = archive("categories/c0/child.zip", categoryNode(CHILD, ROOT, "Child", USER), childArcs);
    List<Path> categories = List.of(root(rootNode(), rootArcs()), child);
    manifest(categories.size());

    assertRefusedAt(validate(categories, List.of()), child, "the category " + CHILD + " " + expected);
  }

  // Tree and identifier integrity

  @Test
  void aSelfContainedCategoryLeavesNoRoot() throws IOException {
    Path loop = archive("categories/c0/loop.zip", categoryNode(CHILD, CHILD, "Loop", USER),
        arcs(arc(CHILD, CHILD, "CONTAINSCATEGORY"), arc(USER, CHILD, "OWNSCATEGORY")));
    manifest(1);

    assertRefused(validate(List.of(loop), List.of()), "The export's categories have no root category");
  }

  @Test
  void aDuplicateCategoryIdIsRefused() throws IOException {
    Path first = root(rootNode(), rootArcs());
    Path second = archive("categories/c1/copy.zip", rootNode(), rootArcs());
    manifest(2);

    assertRefusedAt(validate(List.of(first, second), List.of()), second,
        "duplicate category @id " + ROOT + " (also in " + first + ")");
  }

  // Arcs in user, group and resource archives

  static Stream<Arguments> categoryArcsInUserArchives() {
    return Stream.of(
        arguments("arc from a category", arc(ROOT, USER, "CONTAINS")),
        arguments("category-only label", arc(ADMIN, USER, "CLASSIFIER_ROLE")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("categoryArcsInUserArchives")
  void aUserArchiveArcInvolvingACategoryIsRefused(String label, ObjectNode stray) throws IOException {
    Path user = archive("users/user.zip", node(USER, "user"), arcs(stray));
    users = List.of(users.get(0), user);
    List<Path> categories = List.of(root(rootNode(), rootArcs()));
    manifest(1);

    assertRefusedAt(validate(categories, List.of()), user, "involves a category but ends at a user or group");
  }

  static Stream<Arguments> badAssignments() {
    ObjectNode anonymous = node(TEMPLATE, "template");
    anonymous.remove(ID);
    return Stream.of(
        arguments("ownership arc", node(TEMPLATE, "template"), arcs(arc(ROOT, TEMPLATE, "OWNSCATEGORY")),
            "from " + ROOT + " cannot end at a folder or artifact"),
        arguments("role from a user", node(TEMPLATE, "template"), arcs(arc(USER, TEMPLATE, "CLASSIFIER_ROLE")),
            "from " + USER + " cannot end at a folder or artifact"),
        arguments("foreign target", node(TEMPLATE, "template"), arcs(arc(ROOT, FIELD, "CONTAINSARTIFACT")),
            "its assignment to the category " + ROOT + " ends at " + FIELD + ", not at the archive's own node "
                + TEMPLATE),
        arguments("node without @id", anonymous, arcs(arc(ROOT, TEMPLATE, "CONTAINSARTIFACT")),
            "ends at " + TEMPLATE + ", not at the archive's own node null"),
        arguments("unknown type", node(TEMPLATE, "gadget"), arcs(arc(ROOT, TEMPLATE, "CONTAINSARTIFACT")),
            "but a node of unknown type cannot be assigned to a category"),
        arguments("category type", node(TEMPLATE, "category"), arcs(arc(ROOT, TEMPLATE, "CONTAINSARTIFACT")),
            "but a category cannot be assigned to a category"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("badAssignments")
  void aBadAssignmentIsRefused(String label, ObjectNode node, ArrayNode arcs, String expected) throws IOException {
    Path resource = archive("resources/resource.zip", node, arcs);
    manifest(1);

    assertRefusedAt(validate(List.of(root(rootNode(), rootArcs())), List.of(resource)), resource, expected);
  }

  // Valid controls

  @Test
  void unreadableOrIrrelevantAuxiliaryArchivesDoNotBlockAValidRestore() throws IOException {
    ObjectNode node = rootNode();
    node.put(NodeProperty.Label.CREATED_ON, "2026-01-01T00:00:00Z");
    node.put(NodeProperty.Label.CREATED_ON_TS, 1767225600L);
    node.putNull(NodeProperty.Label.DESCRIPTION);
    Path root = root(node, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY"), arc(USER, ROOT, "VIEWER_ROLE"),
        arc(GROUP, ROOT, "MANAGER_ROLE")));
    users = List.of(users.get(0), users.get(1), garbage("users/garbage.zip"),
        rawArchive("users/nodeless.zip", entries(ImportExportConstants.INCOMING_SUFFIX, "[]")));
    groups = List.of(archive("groups/group.zip", node(GROUP, "group"), JsonMapper.STRICT_MAPPER.createObjectNode()));
    List<Path> resources = List.of(garbage("resources/garbage.zip"),
        rawArchive("resources/arcless.zip", entries(ImportExportConstants.NODE_SUFFIX, node(FIELD, "field").toString())),
        archive("resources/folder.zip", node("https://repo.metadatacenter.org/folders/f1", "folder"),
            arcs(arc(ADMIN, "https://repo.metadatacenter.org/folders/f1", "OWNS"))),
        archive("resources/template.zip", node(TEMPLATE, "template"),
            arcs(arc(ROOT, TEMPLATE, "CONTAINSARTIFACT"), arc(ROOT, TEMPLATE, "CONTAINSARTIFACT"))));
    manifest(1);

    CategoryRestorePlan plan = validate(List.of(root), resources);

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    CategoryRestorePlan.Category category = plan.categories().get(0);
    assertEquals(ADMIN, category.ownerId());
    assertNull(category.description());
    assertEquals(List.of(new CategoryRestorePlan.Grant(USER, RelationLabel.VIEWER_ROLE),
        new CategoryRestorePlan.Grant(GROUP, RelationLabel.MANAGER_ROLE)), category.grants());
    assertEquals(Map.of(TEMPLATE, List.of(ROOT)), plan.assignments());
  }

  @Test
  void unownedChildrenAreOrderedByName() throws IOException {
    Path beta = archive("categories/c0/beta.zip", categoryNode(CHILD, ROOT, "beta", null),
        arcs(arc(ROOT, CHILD, "CONTAINSCATEGORY")));
    Path alpha = archive("categories/c0/alpha.zip", categoryNode(SIBLING, ROOT, "Alpha", null),
        arcs(arc(ROOT, SIBLING, "CONTAINSCATEGORY")));
    List<Path> categories = List.of(beta, root(rootNode(), rootArcs()), alpha);
    manifest(categories.size());

    CategoryRestorePlan plan = validate(categories, List.of());

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    assertEquals(List.of(ROOT, SIBLING, CHILD), List.copyOf(plan.categoryIds()));
    assertNull(plan.categories().get(1).ownerId());
  }

  @Test
  void aLegacyExportCountsOnlyAssignmentsAndIgnoresOtherCategoryArcs() throws IOException {
    users = List.of(archive("users/user.zip", node(USER, "user"), arcs(arc(ROOT, USER, "CONTAINSARTIFACT"))));
    Path template = archive("resources/template.zip", node(TEMPLATE, "template"),
        arcs(arc(ROOT, TEMPLATE, "CONTAINSARTIFACT"), arc(CHILD, TEMPLATE, "CONTAINSARTIFACT"),
            arc(USER, TEMPLATE, "CLASSIFIER_ROLE")));

    CategoryRestorePlan plan = validate(List.of(), List.of(template));

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    assertEquals(CategoryRestorePlan.Mode.NOT_IN_EXPORT, plan.mode());
    assertEquals(2, plan.skippedLegacyAssignments());
    assertTrue(plan.assignments().isEmpty());
  }

  // Fixtures

  private CategoryRestorePlan validate(List<Path> categories, List<Path> resources) {
    return CategoryImportValidator.validate(exportDir, categories, users, groups, resources);
  }

  private static void assertRefused(CategoryRestorePlan plan, String expected) {
    assertFalse(plan.isValid(), "the plan should be refused");
    assertTrue(plan.errors().stream().anyMatch(e -> e.contains(expected)),
        () -> "expected '" + expected + "' in " + plan.errors());
    assertTrue(plan.categories().isEmpty(), "a refused plan restores no category");
    assertTrue(plan.assignments().isEmpty(), "a refused plan restores no assignment");
  }

  /** Asserts the refusal names the damaged archive and states the expected problem in one diagnostic. */
  private static void assertRefusedAt(CategoryRestorePlan plan, Path archive, String expected) {
    assertRefused(plan, expected);
    assertTrue(plan.errors().stream().anyMatch(e -> e.startsWith(archive + ": ") && e.contains(expected)),
        () -> "expected '" + expected + "' for " + archive + " in " + plan.errors());
  }

  private static Arguments nodeCase(String label, Consumer<ObjectNode> damage, String expected) {
    return arguments(label, damage, expected);
  }

  private static Arguments arcCase(String label, Consumer<ArrayNode> damage, String expected) {
    return arguments(label, damage, expected);
  }

  private static String manifestJson(String version, String complete, String count) {
    StringBuilder json = new StringBuilder("{\"_\":0");
    if (version != null) {
      json.append(",\"").append(ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY).append("\":").append(version);
    }
    if (complete != null) {
      json.append(",\"").append(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY).append("\":").append(complete);
    }
    if (count != null) {
      json.append(",\"").append(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY).append("\":").append(count);
    }
    return json.append('}').toString();
  }

  private void manifest(int count) throws IOException {
    Files.writeString(exportDir.resolve(ImportExportConstants.MANIFEST_FILE),
        manifestJson(String.valueOf(ImportExportConstants.MANIFEST_FORMAT_VERSION), "true", String.valueOf(count)));
  }

  private static ObjectNode rootNode() {
    return categoryNode(ROOT, null, "Root", ADMIN);
  }

  private static ArrayNode rootArcs() {
    return arcs(arc(ADMIN, ROOT, "OWNSCATEGORY"));
  }

  private Path root(ObjectNode node, ArrayNode arcs) throws IOException {
    return archive("categories/c0/root.zip", node, arcs);
  }

  private static ObjectNode categoryNode(String id, String parent, String name, String owner) {
    ObjectNode node = node(id, "category");
    node.put(NAME, name);
    node.put(PARENT, parent);
    if (owner != null) {
      node.put(OWNED_BY, owner);
    }
    return node;
  }

  private static ObjectNode node(String id, String type) {
    ObjectNode node = JsonMapper.STRICT_MAPPER.createObjectNode();
    node.put(ID, id);
    node.put(TYPE, type);
    return node;
  }

  private static ArrayNode arcs(ObjectNode... arcs) {
    ArrayNode array = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (ObjectNode arc : arcs) {
      array.add(arc);
    }
    return array;
  }

  private static ObjectNode arc(String source, String target, String label) {
    ObjectNode arc = JsonMapper.STRICT_MAPPER.createObjectNode();
    arc.put("sourceId", source);
    arc.put("targetId", target);
    arc.put("label", label);
    return arc;
  }

  private static Map<String, String> entries(String... nameThenContent) {
    Map<String, String> entries = new LinkedHashMap<>();
    for (int i = 0; i < nameThenContent.length; i += 2) {
      entries.put(nameThenContent[i], nameThenContent[i + 1]);
    }
    return entries;
  }

  private Path archive(String relative, JsonNode node, JsonNode arcs) throws IOException {
    return rawArchive(relative, entries(ImportExportConstants.NODE_SUFFIX, node.toString(),
        ImportExportConstants.INCOMING_SUFFIX, arcs.toString()));
  }

  private Path rawArchive(String relative, Map<String, String> entries) throws IOException {
    Path archive = exportDir.resolve(relative);
    Files.createDirectories(archive.getParent());
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      for (Map.Entry<String, String> entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return archive;
  }

  private Path garbage(String relative) throws IOException {
    Path file = exportDir.resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, "not a zip");
    return file;
  }
}
