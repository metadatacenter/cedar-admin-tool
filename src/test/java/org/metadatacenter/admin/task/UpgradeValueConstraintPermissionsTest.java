package org.metadatacenter.admin.task;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.neo4j.Neo4jConfig;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("integration")
@ExtendWith(FreshStores.class)
class UpgradeValueConstraintPermissionsTest {
  @Test
  void reportAndRepeatDoNotWriteAndOnlyMatchingRightsAreAdded() throws Exception {
    assertEquals(UpgradeValueConstraintPermissions.class,
        TaskRegistry.getTaskClassForKey(TaskRegistry.UPGRADE_VALUE_CONSTRAINT_PERMISSIONS));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.ADMIN_TOOL);
    var config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
    var graph = Neo4jConfig.fromCedarConfig(config);
    try (var driver = GraphDatabase.driver(graph.getUri(), AuthTokens.basic(graph.getUserName(), graph.getUserPassword()));
         Session session = driver.session()) {
      long baseline = UpgradeValueConstraintPermissions.migrate(session, false);
      String read = CedarPermission.TEMPLATE_FIELD_READ.getPermissionName();
      String vcRead = CedarPermission.VALUE_CONSTRAINT_READ.getPermissionName();
      String vcCreate = CedarPermission.VALUE_CONSTRAINT_CREATE.getPermissionName();
      String create = CedarPermission.TEMPLATE_FIELD_CREATE.getPermissionName();
      String creator = CedarUserRole.TEMPLATE_CREATOR.getValue();
      String other = CedarUserRole.METADATA_CREATOR.getValue();
      var original = List.of(read, "retain-this-grant", create, vcCreate);
      var accounts = List.of(
          Map.of("marker", "creator", "roles", List.of(creator, other), "permissions", original),
          Map.of("marker", "other", "roles", List.of(other), "permissions", List.of(read)),
          Map.of("marker", "limited", "roles", List.of(creator), "permissions", List.of("keep")));
      session.run("UNWIND $accounts AS row CREATE (u:User:UpgradeProbe) SET u = row",
          Map.of("accounts", accounts)).consume();
      try {
        assertEquals(baseline + 1, UpgradeValueConstraintPermissions.migrate(session, false));
        assertEquals(original, permissions(session, "creator"));
        assertEquals(baseline + 1, UpgradeValueConstraintPermissions.migrate(session, true));
        assertEquals(0, UpgradeValueConstraintPermissions.migrate(session, true));
        assertEquals(List.of(read, "retain-this-grant", create, vcCreate, vcRead), permissions(session, "creator"));
        assertEquals(List.of(read), permissions(session, "other"));
        assertEquals(List.of("keep"), permissions(session, "limited"));
        assertEquals(List.of(creator, other), session.run(
            "MATCH (u:UpgradeProbe {marker:'creator'}) RETURN u.roles AS roles").single().get("roles").asList());
      } finally {
        session.run("MATCH (u:UpgradeProbe) DELETE u").consume();
      }
    }
  }

  private List<Object> permissions(Session session, String marker) {
    return session.run("MATCH (u:UpgradeProbe {marker:$marker}) RETURN u.permissions AS permissions",
        Map.of("marker", marker)).single().get("permissions").asList();
  }
}
