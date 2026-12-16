package org.metadatacenter.admin.task.importexport;

import org.junit.jupiter.api.Test;
import org.metadatacenter.model.RelationLabel;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The restorer writes a plan through a recording graph, which can be told to refuse a write. */
class CategoryRestorerTest {

  private static final String ADMIN = "admin";
  private static final String USER = "user";
  private static final String GROUP = "group";

  private static final CategoryRestorePlan.Category ROOT = category("root", null, "Root", ADMIN);
  private static final CategoryRestorePlan.Category DOMAINS = category("domains", "root", "Domains", USER);
  private static final CategoryRestorePlan.Category BIOLOGY = new CategoryRestorePlan.Category(Path.of("biology.zip"),
      "biology", "domains", "Biology", "Life sciences", "BIO", USER,
      List.of(new CategoryRestorePlan.Grant(GROUP, RelationLabel.CLASSIFIER_ROLE)), null);

  @Test
  void eachCategoryIsCreatedUnderItsRestoredParentAndKeepsItsOwnerRolesAndAssignments() {
    RecordingGraph graph = new RecordingGraph();
    CategoryRestorePlan plan = plan(List.of(ROOT, DOMAINS, BIOLOGY),
        Map.of("template", List.of("biology", "domains"), "value-constraint", List.of("biology")));

    CategoryRestorer.Result result = CategoryRestorer.restore(plan, ADMIN, graph);

    assertTrue(result.isComplete(), () -> result.errors().toString());
    assertEquals(List.of("create root under null for admin", "create domains under root for user",
        "create biology under domains for user", "grant CLASSIFIER_ROLE to group on biology"),
        graph.writes.subList(0, 4));
    assertTrue(graph.writes.contains("assign template to [biology, domains]"), graph.writes::toString);
    assertTrue(graph.writes.contains("assign value-constraint to [biology]"), graph.writes::toString);
    assertEquals(Map.of("root", "root", "domains", "domains", "biology", "biology"), result.restoredIds());
    assertEquals(1, result.grantCount());
    assertEquals(3, result.assignmentCount());
    assertTrue(result.warnings().isEmpty(), result.warnings()::toString);
  }

  @Test
  void theRootCategoryKeepsItsOriginalOwner() {
    RecordingGraph graph = new RecordingGraph();
    CategoryRestorePlan plan = plan(List.of(category("root", null, "Root", USER)), Map.of());

    CategoryRestorer.Result result = CategoryRestorer.restore(plan, ADMIN, graph);

    assertTrue(result.isComplete());
    assertEquals(List.of("create root under null for user"), graph.writes);
    assertTrue(result.warnings().isEmpty());
  }

  @Test
  void aCategoryThatCannotBeCreatedFailsTheRestoreAndItsDescendantsAndAssignmentsAreNotWritten() {
    RecordingGraph graph = new RecordingGraph();
    graph.refusedNames.add("Domains");
    CategoryRestorePlan plan = plan(List.of(ROOT, DOMAINS, BIOLOGY), Map.of("template", List.of("biology")));

    CategoryRestorer.Result result = CategoryRestorer.restore(plan, ADMIN, graph);

    assertFalse(result.isComplete());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("domains (Domains) could not be created")),
        result.errors()::toString);
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("biology (Biology) was not restored")),
        result.errors()::toString);
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("template was not assigned")),
        result.errors()::toString);
    assertFalse(graph.writes.stream().anyMatch(w -> w.startsWith("assign")), graph.writes::toString);
  }

  @Test
  void aRefusedRoleOrAssignmentFailsTheRestore() {
    RecordingGraph graph = new RecordingGraph();
    graph.refuseGrants = true;
    graph.refuseAssignments = true;
    CategoryRestorePlan plan = plan(List.of(ROOT, DOMAINS, BIOLOGY), Map.of("template", List.of("biology")));

    CategoryRestorer.Result result = CategoryRestorer.restore(plan, ADMIN, graph);

    assertFalse(result.isComplete());
    assertEquals(2, result.errors().size(), result.errors()::toString);
    assertEquals(0, result.grantCount());
    assertEquals(0, result.assignmentCount());
  }

  @Test
  void aPlanWithErrorsCannotBeRestored() {
    CategoryRestorePlan refused = new CategoryRestorePlan(CategoryRestorePlan.Mode.RESTORE, List.of("broken"),
        List.of(), Map.of(), 0);

    assertThrows(IllegalArgumentException.class, () -> CategoryRestorer.restore(refused, ADMIN, new RecordingGraph()));
  }

  private static CategoryRestorePlan plan(List<CategoryRestorePlan.Category> categories,
                                          Map<String, List<String>> assignments) {
    return new CategoryRestorePlan(CategoryRestorePlan.Mode.RESTORE, List.of(), categories,
        new LinkedHashMap<>(assignments), 0);
  }

  private static CategoryRestorePlan.Category category(String id, String parent, String name, String owner) {
    return new CategoryRestorePlan.Category(Path.of(id + ".zip"), id, parent, name, null, null, owner, List.of(), null);
  }

  private static final class RecordingGraph implements CategoryRestorer.CategoryGraph {

    private final List<String> writes = new ArrayList<>();
    private final Set<String> refusedNames = new HashSet<>();
    private boolean refuseGrants;
    private boolean refuseAssignments;

    @Override
    public String createCategory(CategoryRestorePlan.Category category, String ownerId) {
      if (refusedNames.contains(category.name())) return null;
      writes.add("create " + category.id() + " under " + category.parentId() + " for " + ownerId);
      return category.id();
    }

    @Override
    public boolean grant(String principalId, RelationLabel role, String categoryId) {
      writes.add("grant " + role.getValue() + " to " + principalId + " on " + categoryId);
      return !refuseGrants;
    }

    @Override
    public boolean assign(List<String> categoryIds, String artifactId) {
      writes.add("assign " + artifactId + " to " + categoryIds);
      return !refuseAssignments;
    }
  }
}
