package org.metadatacenter.admin.task.importexport;

import org.metadatacenter.model.RelationLabel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rebuilds the category tree a {@link CategoryRestorePlan} describes, after the users, groups and artifacts it refers
 * to have been restored.
 *
 * <p>Retain each category's original identifier and provenance. Create its ownership and parent
 * edges with the node, then restore sharing and artifact assignments after their endpoints exist.
 */
public final class CategoryRestorer {

  /** The graph operations a category restore needs. */
  public interface CategoryGraph {

    /** Restore the archived node with the requested owner. A different ID is a failed restore. */
    String createCategory(CategoryRestorePlan.Category category, String ownerId);

    /** Gives a user or group a role on a category. */
    boolean grant(String principalId, RelationLabel role, String categoryId);

    /** Assigns an artifact to every one of the categories. */
    boolean assign(List<String> categoryIds, String artifactId);
  }

  /**
   * The outcome of a restore.
   *
   * @param restoredIds for each exported category identifier, the verified restored identity
   * @param errors      the writes that failed; any one leaves the tree incomplete
   * @param warnings    what the restore kept differently from the export, without failing
   */
  public record Result(Map<String, String> restoredIds, List<String> errors, List<String> warnings,
                       int grantCount, int assignmentCount) {

    public boolean isComplete() {
      return errors.isEmpty();
    }
  }

  private CategoryRestorer() {
  }

  /**
   * Restores the plan's categories, roles and assignments through {@code graph}, acting as {@code administratorId}.
   * A failed write is recorded and the restore continues with every write that does not depend on it.
   */
  public static Result restore(CategoryRestorePlan plan, String administratorId, CategoryGraph graph) {
    if (!plan.isValid()) {
      throw new IllegalArgumentException("A plan with errors cannot be restored");
    }
    Map<String, String> restoredIds = new LinkedHashMap<>();
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    int grants = 0;
    int assignments = 0;

    for (CategoryRestorePlan.Category category : plan.categories()) {
      if (!category.isRoot() && !restoredIds.containsKey(category.parentId())) {
        errors.add("The category " + category.id() + " (" + category.name()
            + ") was not restored, as its parent was not.");
        continue;
      }
      String created;
      try {
        created = graph.createCategory(category, category.ownerId() == null ? administratorId : category.ownerId());
      } catch (RuntimeException e) {
        errors.add("The category " + category.id() + " (" + category.name() + ") could not be created: "
            + e.getMessage());
        continue;
      }
      final String restoredId = created;
      if (!category.id().equals(restoredId)) {
        errors.add("The category " + category.id() + " (" + category.name() + ") could not be created.");
        continue;
      }
      restoredIds.put(category.id(), restoredId);

      if (category.ownerId() == null) {
        warnings.add("The category " + category.id() + " (" + category.name()
            + ") had no owner in the export; the administrator owns it.");
      }

      for (CategoryRestorePlan.Grant grant : category.grants()) {
        if (succeeds(() -> graph.grant(grant.principalId(), grant.role(), restoredId))) {
          grants++;
        } else {
          errors.add("The role " + grant.role().getValue() + " of " + grant.principalId() + " on the category "
              + category.id() + " (" + category.name() + ") could not be restored.");
        }
      }
    }

    for (Map.Entry<String, List<String>> assignment : plan.assignments().entrySet()) {
      List<String> categoryIds = new ArrayList<>();
      List<String> missing = new ArrayList<>();
      for (String exportedId : assignment.getValue()) {
        String restoredId = restoredIds.get(exportedId);
        if (restoredId == null) {
          missing.add(exportedId);
        } else {
          categoryIds.add(restoredId);
        }
      }
      if (!missing.isEmpty()) {
        errors.add("The artifact " + assignment.getKey() + " was not assigned to its categories, as " + missing
            + " were not restored.");
        continue;
      }
      if (succeeds(() -> graph.assign(categoryIds, assignment.getKey()))) {
        assignments += categoryIds.size();
      } else {
        errors.add("The artifact " + assignment.getKey() + " could not be assigned to its categories "
            + assignment.getValue() + ".");
      }
    }

    return new Result(Map.copyOf(restoredIds), List.copyOf(errors), List.copyOf(warnings), grants, assignments);
  }

  private interface Write {
    boolean run();
  }

  private static boolean succeeds(Write write) {
    try {
      return write.run();
    } catch (RuntimeException e) {
      return false;
    }
  }
}
