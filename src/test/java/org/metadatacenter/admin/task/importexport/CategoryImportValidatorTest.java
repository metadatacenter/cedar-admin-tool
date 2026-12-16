package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The category checks run on synthetic exports: a root category with a child and a grandchild, a user who owns them,
 * a group with a role on the child, and a template, a value constraint and a folder.
 */
class CategoryImportValidatorTest {

  private static final String ROOT = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000000";
  private static final String DOMAINS = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000001";
  private static final String BIOLOGY = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-000000000002";
  private static final String ADMIN = "https://metadatacenter.org/users/a0000000-0000-4000-8000-000000000001";
  private static final String USER = "https://metadatacenter.org/users/a0000000-0000-4000-8000-000000000002";
  private static final String GROUP = "https://repo.metadatacenter.org/groups/b0000000-0000-4000-8000-000000000001";
  private static final String TEMPLATE = "https://repo.metadatacenter.org/templates/d0000000-0000-4000-8000-000000000001";
  private static final String VALUE_CONSTRAINT =
      "https://repo.metadatacenter.org/value-constraints/d0000000-0000-4000-8000-000000000002";
  private static final String FOLDER = "https://repo.metadatacenter.org/folders/d0000000-0000-4000-8000-000000000003";

  @TempDir
  Path exportDir;

  private List<Path> users;
  private List<Path> groups;

  @BeforeEach
  void writeUsersAndGroups() throws IOException {
    users = List.of(archive("users/admin.zip", node(ADMIN, "user"), arcs()),
        archive("users/user.zip", node(USER, "user"), arcs()));
    groups = List.of(archive("groups/group.zip", node(GROUP, "group"), arcs(arc(USER, GROUP, "MEMBEROF"))));
  }

  @Test
  void anExportWithoutCategoriesImportsAsBeforeAndCountsTheAssignmentsItCannotRestore() throws Exception {
    Path template = archive("resources/template.zip", node(TEMPLATE, "template"),
        arcs(arc(FOLDER, TEMPLATE, "CONTAINS"), arc(BIOLOGY, TEMPLATE, "CONTAINSARTIFACT")));

    CategoryRestorePlan plan = validate(List.of(), List.of(template));

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    assertEquals(CategoryRestorePlan.Mode.NOT_IN_EXPORT, plan.mode());
    assertEquals(1, plan.skippedLegacyAssignments());
    assertTrue(plan.categories().isEmpty());
  }

  @Test
  void aValidTreeIsRestoredParentsFirstWithItsOwnersRolesAndAssignments() throws Exception {
    List<Path> categories = validTree();
    Path template = archive("resources/template.zip", node(TEMPLATE, "template"),
        arcs(arc(FOLDER, TEMPLATE, "CONTAINS"), arc(BIOLOGY, TEMPLATE, "CONTAINSARTIFACT"),
            arc(DOMAINS, TEMPLATE, "CONTAINSARTIFACT")));
    Path valueConstraint = archive("resources/vc.zip", node(VALUE_CONSTRAINT, "value-constraint"),
        arcs(arc(BIOLOGY, VALUE_CONSTRAINT, "CONTAINSARTIFACT")));
    manifest(categories.size(), true);

    CategoryRestorePlan plan = validate(categories, List.of(template, valueConstraint));

    assertTrue(plan.isValid(), () -> plan.errors().toString());
    assertEquals(CategoryRestorePlan.Mode.RESTORE, plan.mode());
    assertEquals(List.of(ROOT, DOMAINS, BIOLOGY), plan.categories().stream().map(CategoryRestorePlan.Category::id).toList());
    CategoryRestorePlan.Category biology = plan.categories().get(2);
    assertEquals("Biology", biology.name());
    assertEquals("Life sciences", biology.description());
    assertEquals("BIO", biology.identifier());
    assertEquals(USER, biology.ownerId());
    assertEquals(List.of(new CategoryRestorePlan.Grant(GROUP, RelationLabel.CLASSIFIER_ROLE)), biology.grants());
    assertEquals(Map.of(TEMPLATE, List.of(BIOLOGY, DOMAINS), VALUE_CONSTRAINT, List.of(BIOLOGY)), plan.assignments());
    assertEquals(3, plan.assignmentCount());
  }

  @Test
  void aCategoryWhoseParentIsMissingIsRefused() throws Exception {
    List<Path> categories = new ArrayList<>(validTree());
    Files.delete(categories.remove(1));
    manifest(categories.size(), true);

    CategoryRestorePlan plan = validate(categories, List.of());

    assertRefused(plan, "the parent " + DOMAINS + " of the category " + BIOLOGY + " is not in the export");
  }

  @Test
  void aCycleIsRefused() throws Exception {
    Path root = category("root", ROOT, null, "Root", ADMIN, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY")));
    Path domains = category("domains", DOMAINS, BIOLOGY, "Domains", USER,
        arcs(arc(BIOLOGY, DOMAINS, "CONTAINSCATEGORY"), arc(USER, DOMAINS, "OWNSCATEGORY")));
    Path biology = category("biology", BIOLOGY, DOMAINS, "Biology", USER,
        arcs(arc(DOMAINS, BIOLOGY, "CONTAINSCATEGORY"), arc(USER, BIOLOGY, "OWNSCATEGORY")));

    CategoryRestorePlan plan = validate(List.of(root, domains, biology), List.of());

    assertRefused(plan, "cannot be reached from the root category");
  }

  @Test
  void twoRootsAreRefused() throws Exception {
    Path root = category("root", ROOT, null, "Root", ADMIN, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY")));
    Path other = category("other", DOMAINS, null, "Other Root", ADMIN, arcs(arc(ADMIN, DOMAINS, "OWNSCATEGORY")));

    assertRefused(validate(List.of(root, other), List.of()), "2 root categories");
  }

  @Test
  void siblingsWithTheSameNameIgnoringCaseAreRefused() throws Exception {
    Path root = category("root", ROOT, null, "Root", ADMIN, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY")));
    Path domains = category("domains", DOMAINS, ROOT, "Domains", USER,
        arcs(arc(ROOT, DOMAINS, "CONTAINSCATEGORY"), arc(USER, DOMAINS, "OWNSCATEGORY")));
    Path twin = category("twin", BIOLOGY, ROOT, "DOMAINS", USER,
        arcs(arc(ROOT, BIOLOGY, "CONTAINSCATEGORY"), arc(USER, BIOLOGY, "OWNSCATEGORY")));

    assertRefused(validate(List.of(root, domains, twin), List.of()), "has the same name as its sibling");
  }

  @Test
  void aParentArcThatDisagreesWithTheRecordedParentIsRefused() throws Exception {
    Path root = category("root", ROOT, null, "Root", ADMIN, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY")));
    Path domains = category("domains", DOMAINS, ROOT, "Domains", USER,
        arcs(arc(ROOT, DOMAINS, "CONTAINSCATEGORY"), arc(USER, DOMAINS, "OWNSCATEGORY")));
    Path biology = category("biology", BIOLOGY, DOMAINS, "Biology", USER,
        arcs(arc(ROOT, BIOLOGY, "CONTAINSCATEGORY"), arc(USER, BIOLOGY, "OWNSCATEGORY")));

    assertRefused(validate(List.of(root, domains, biology), List.of()),
        "records the parent " + DOMAINS + " but is contained in [" + ROOT + "]");
  }

  @Test
  void aRoleForAPrincipalOutsideTheExportIsRefused() throws Exception {
    String stranger = "https://repo.metadatacenter.org/groups/b0000000-0000-4000-8000-00000000ffff";
    Path root = category("root", ROOT, null, "Root", ADMIN,
        arcs(arc(ADMIN, ROOT, "OWNSCATEGORY"), arc(stranger, ROOT, "VIEWER_ROLE")));

    assertRefused(validate(List.of(root), List.of()), "which is no user or group in the export");
  }

  @Test
  void anOwnerOutsideTheExportIsRefused() throws Exception {
    String stranger = "https://metadatacenter.org/users/a0000000-0000-4000-8000-00000000ffff";
    Path root = category("root", ROOT, null, "Root", stranger, arcs(arc(stranger, ROOT, "OWNSCATEGORY")));

    assertRefused(validate(List.of(root), List.of()), "which is no user in the export");
  }

  @Test
  void anArcWithALabelNoCategoryReceivesIsRefused() throws Exception {
    Path root = category("root", ROOT, null, "Root", ADMIN,
        arcs(arc(ADMIN, ROOT, "OWNSCATEGORY"), arc(FOLDER, ROOT, "CONTAINS")));

    assertRefused(validate(List.of(root), List.of()), "which no arc ending at a category carries");
  }

  @Test
  void anAssignmentToACategoryOutsideTheExportIsRefused() throws Exception {
    List<Path> categories = validTree();
    String missing = "https://repo.metadatacenter.org/categories/c0000000-0000-4000-8000-00000000ffff";
    Path template = archive("resources/template.zip", node(TEMPLATE, "template"),
        arcs(arc(missing, TEMPLATE, "CONTAINSARTIFACT")));

    assertRefused(validate(categories, List.of(template)),
        "it is assigned to the category " + missing + ", which is not in the export");
  }

  @Test
  void anAssignmentToAFolderIsRefused() throws Exception {
    List<Path> categories = validTree();
    Path folder = archive("resources/folder.zip", node(FOLDER, "folder"), arcs(arc(BIOLOGY, FOLDER, "CONTAINSARTIFACT")));

    assertRefused(validate(categories, List.of(folder)), "a folder cannot be assigned to a category");
  }

  @Test
  void anUnreadableCategoryArchiveIsRefused() throws Exception {
    List<Path> categories = new ArrayList<>(validTree());
    Files.writeString(categories.get(2), "not a zip");

    assertRefused(validate(categories, List.of()), "cannot be read");
  }

  @Test
  void aManifestThatDisagreesWithTheArchivesIsRefused() throws Exception {
    List<Path> categories = validTree();
    manifest(categories.size() + 1, true);

    assertRefused(validate(categories, List.of()), "records 4 category archives");
  }

  @Test
  void aManifestWhoseCategoryDirectoryIsMissingIsRefusedRatherThanImportedWithoutCategories() throws Exception {
    manifest(3, true);
    Path template = archive("resources/template.zip", node(TEMPLATE, "template"),
        arcs(arc(BIOLOGY, TEMPLATE, "CONTAINSARTIFACT")));

    CategoryRestorePlan plan = validate(List.of(), List.of(template));

    assertRefused(plan, "is missing or not a directory");
    assertEquals(CategoryRestorePlan.Mode.RESTORE, plan.mode());
  }

  @Test
  void anExportThatCouldNotReadItsCategoriesIsRefused() throws Exception {
    List<Path> categories = validTree();
    manifest(categories.size(), false);

    assertRefused(validate(categories, List.of()), "could not read every category");
  }

  @Test
  void aManifestFromANewerExportIsRefused() throws Exception {
    List<Path> categories = validTree();
    ObjectNode manifest = JsonMapper.STRICT_MAPPER.createObjectNode();
    manifest.put(ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY, ImportExportConstants.MANIFEST_FORMAT_VERSION + 1);
    manifest.put(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY, categories.size());
    manifest.put(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY, true);
    Files.writeString(exportDir.resolve(ImportExportConstants.MANIFEST_FILE), manifest.toString());

    assertRefused(validate(categories, List.of()), "is newer than this tool reads");
  }

  @Test
  void aCategoryArcInAUserArchiveIsRefused() throws Exception {
    List<Path> categories = validTree();
    users = List.of(archive("users/admin.zip", node(ADMIN, "user"), arcs()),
        archive("users/user.zip", node(USER, "user"), arcs(arc(BIOLOGY, USER, "CONTAINSARTIFACT"))));

    assertRefused(validate(categories, List.of()), "involves a category but ends at a user or group");
  }

  private CategoryRestorePlan validate(List<Path> categories, List<Path> resources) {
    return CategoryImportValidator.validate(exportDir, categories, users, groups, resources);
  }

  private static void assertRefused(CategoryRestorePlan plan, String expected) {
    assertFalse(plan.isValid(), "the plan should be refused");
    assertTrue(plan.errors().stream().anyMatch(e -> e.contains(expected)), () -> "expected '" + expected + "' in "
        + plan.errors());
    assertTrue(plan.categories().isEmpty(), "a refused plan restores no category");
    assertTrue(plan.assignments().isEmpty(), "a refused plan restores no assignment");
  }

  /** Root, Domains under it and Biology under Domains; the group is a classifier of Biology. */
  private List<Path> validTree() throws IOException {
    Path root = category("root", ROOT, null, "Root", ADMIN, arcs(arc(ADMIN, ROOT, "OWNSCATEGORY")));
    Path domains = category("domains", DOMAINS, ROOT, "Domains", USER,
        arcs(arc(ROOT, DOMAINS, "CONTAINSCATEGORY"), arc(USER, DOMAINS, "OWNSCATEGORY")));
    ObjectNode biologyNode = categoryNode(BIOLOGY, DOMAINS, "Biology", USER);
    biologyNode.put("schema:description", "Life sciences");
    biologyNode.put("schema:identifier", "BIO");
    Path biology = archive("categories/c0/biology.zip", biologyNode,
        arcs(arc(DOMAINS, BIOLOGY, "CONTAINSCATEGORY"), arc(USER, BIOLOGY, "OWNSCATEGORY"),
            arc(GROUP, BIOLOGY, "CLASSIFIER_ROLE")));
    return List.of(root, domains, biology);
  }

  private void manifest(int count, boolean complete) throws IOException {
    ObjectNode manifest = JsonMapper.STRICT_MAPPER.createObjectNode();
    manifest.put(ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY, ImportExportConstants.MANIFEST_FORMAT_VERSION);
    manifest.put(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY, count);
    manifest.put(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY, complete);
    Files.writeString(exportDir.resolve(ImportExportConstants.MANIFEST_FILE), manifest.toString());
  }

  private Path category(String file, String id, String parent, String name, String owner, ArrayNode arcs)
      throws IOException {
    return archive("categories/c0/" + file + ".zip", categoryNode(id, parent, name, owner), arcs);
  }

  private static ObjectNode categoryNode(String id, String parent, String name, String owner) {
    ObjectNode node = node(id, "category");
    node.put("schema:name", name);
    if (parent != null) {
      node.put("parentCategoryId", parent);
    } else {
      node.putNull("parentCategoryId");
    }
    node.put("ownedBy", owner);
    return node;
  }

  private static ObjectNode node(String id, String type) {
    ObjectNode node = JsonMapper.STRICT_MAPPER.createObjectNode();
    node.put("@id", id);
    node.put("resourceType", type);
    node.put("schema:name", id.substring(id.lastIndexOf('/') + 1));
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

  private Path archive(String relative, JsonNode node, JsonNode arcs) throws IOException {
    Path archive = exportDir.resolve(relative);
    Files.createDirectories(archive.getParent());
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      zip.putNextEntry(new ZipEntry(ImportExportConstants.NODE_SUFFIX));
      zip.write(node.toString().getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry(ImportExportConstants.INCOMING_SUFFIX));
      zip.write(arcs.toString().getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return archive;
  }
}
