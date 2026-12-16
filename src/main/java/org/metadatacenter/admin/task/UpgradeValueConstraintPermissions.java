package org.metadatacenter.admin.task;

import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.server.neo4j.Neo4jConfig;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.util.List;
import java.util.Map;

/** Upgrade existing creators without recomputing roles or replacing unrelated grants. */
public final class UpgradeValueConstraintPermissions extends AbstractCedarAdminTask {
  private static final List<Map<String, String>> PAIRS = List.of(
      pair(CedarPermission.TEMPLATE_FIELD_CREATE, CedarPermission.VALUE_CONSTRAINT_CREATE),
      pair(CedarPermission.TEMPLATE_FIELD_READ, CedarPermission.VALUE_CONSTRAINT_READ),
      pair(CedarPermission.TEMPLATE_FIELD_UPDATE, CedarPermission.VALUE_CONSTRAINT_UPDATE),
      pair(CedarPermission.TEMPLATE_FIELD_DELETE, CedarPermission.VALUE_CONSTRAINT_DELETE));

  private static Map<String, String> pair(CedarPermission field, CedarPermission constraint) {
    return Map.of("field", field.getPermissionName(), "constraint", constraint.getPermissionName());
  }

  private static final String ELIGIBLE = """
      MATCH (u:User)
      WHERE $creator IN u.roles AND any(p IN $pairs
        WHERE p.field IN u.permissions AND NOT p.constraint IN u.permissions)
      """;

  // Depend directly on the current node properties on the right side of SET so concurrent
  // changes are rechecked at the write lock. Never write a previously read list back to Neo4j.
  private static final String GRANT = """
      SET u.permissions = u.permissions +
          [p IN $pairs WHERE $creator IN u.roles AND p.field IN u.permissions
             AND NOT p.constraint IN u.permissions | p.constraint]
      """;

  public UpgradeValueConstraintPermissions() {
    description.add("Counts template creators missing value constraint permissions for their existing field rights.");
    description.add("Pass --apply to grant only those rights. Preserves roles and unrelated permissions.");
  }

  @Override public void init() {
    // This upgrade uses stored grants only.
  }

  @Override public int execute() {
    String name = TaskRegistry.UPGRADE_VALUE_CONSTRAINT_PERMISSIONS;
    boolean apply = List.of(name, "--apply").equals(arguments);
    if (!apply && !List.of(name).equals(arguments)) {
      out.error("Usage: " + name + " [--apply]");
      return -1;
    }

    Neo4jConfig graph = Neo4jConfig.fromCedarConfig(cedarConfig);
    try (var driver = GraphDatabase.driver(graph.getUri(), AuthTokens.basic(graph.getUserName(), graph.getUserPassword()));
         Session session = driver.session()) {
      long count = migrate(session, apply);
      out.println((apply ? "Updated accounts: " : "Accounts eligible for upgrade: ") + count);
      return 0;
    } catch (RuntimeException e) {
      out.error("Could not complete the value constraint permission upgrade", e);
      return -1;
    }
  }

  static long migrate(Session session, boolean apply) {
    var parameters = Map.<String, Object>of("creator", CedarUserRole.TEMPLATE_CREATOR.getValue(), "pairs", PAIRS);
    var query = ELIGIBLE + (apply ? GRANT : "") + "RETURN count(u) AS affected";
    return apply
        ? session.executeWrite(tx -> tx.run(query, parameters).single().get("affected").asLong())
        : session.executeRead(tx -> tx.run(query, parameters).single().get("affected").asLong());
  }
}
