package org.metadatacenter.admin.task.importexport;

import org.metadatacenter.model.RelationLabel;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The categories an export holds, checked against the rest of the export, and the order in which a restore writes
 * them. {@link CategoryImportValidator} builds a plan before either store is changed. A plan with errors holds no
 * categories and no assignments, so nothing can be restored from it.
 *
 * @param mode        whether the export holds categories at all
 * @param errors      every problem found; any one refuses the import
 * @param categories  the categories, each after its parent
 * @param assignments for each artifact, the exported identifiers of the categories it is assigned to
 * @param skippedLegacyAssignments the assignments an export without categories records, which cannot be restored
 */
public record CategoryRestorePlan(
    Mode mode,
    List<String> errors,
    List<Category> categories,
    Map<String, List<String>> assignments,
    int skippedLegacyAssignments) {

  /** Whether the export holds categories. */
  public enum Mode {
    /** The export has neither a manifest nor a category directory, as every export made before category backup. */
    NOT_IN_EXPORT,
    /** The export holds a category tree, which the restore rebuilds. */
    RESTORE
  }

  /**
   * One exported category.
   *
   * @param ownerId the user its ownership arc starts from, or {@code null} when the export records no owner
   */
  public record Category(
      Path archive,
      String id,
      String parentId,
      String name,
      String description,
      String identifier,
      String ownerId,
      List<Grant> grants,
      com.fasterxml.jackson.databind.JsonNode node) {

    public boolean isRoot() {
      return parentId == null;
    }
  }

  /** A role a user or group holds on a category. */
  public record Grant(String principalId, RelationLabel role) {
  }

  public boolean isValid() {
    return errors.isEmpty();
  }

  /** The exported identifiers of every category in the plan. */
  public Set<String> categoryIds() {
    Set<String> ids = new LinkedHashSet<>();
    categories.forEach(c -> ids.add(c.id()));
    return ids;
  }

  public int assignmentCount() {
    return assignments.values().stream().mapToInt(List::size).sum();
  }

  public int grantCount() {
    return categories.stream().mapToInt(c -> c.grants().size()).sum();
  }
}
