package org.metadatacenter.admin.task;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.admin.util.AdminOutput;
import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.CategoryPermissionServiceSession;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * graphDb-seedDefaultCategories seeds CEDAR's pre-canned category hierarchy idempotently onto an
 * existing installation, preserving any categories that already exist, and accepts {@code --file}
 * for a deployment's own catalog.
 */
@Tag("integration")
@ExtendWith(FreshStores.class)
class GraphDbSeedDefaultCategoriesTest {

  private static CedarConfig cedarConfig;

  @BeforeAll
  static void startTheGraph() {
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.ADMIN_TOOL);
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
  }

  @Test
  void seedingPopulatesMissingDefaultsAndLeavesExistingCategoriesUntouched() throws Exception {
    CedarRequestContext admin = CedarRequestContextFactory.fromUser(TestAuthUtil.getAdminUser(cedarConfig));
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    CategoryServiceSession categories = CedarDataServices.getInstance().getCategoryServiceSession(admin);

    // Simulate an existing deployment that holds only the internal root and CDE.
    CedarDataServices.getInstance().getAdminServiceSession(admin).wipeAllCategories();
    FolderServerCategory root = categories.createCategory(null,
        cedarConfig.getFolderStructureConfig().getRootCategory().getName(),
        cedarConfig.getFolderStructureConfig().getRootCategory().getDescription(),
        cedarConfig.getFolderStructureConfig().getRootCategory().getIdentifier());
    assertNotNull(root);
    FolderServerCategory existingCde = categories.createCategory(root.getResourceId(),
        "CDE", "Existing deployment description", "CDE-CATEGORY-ID");
    assertNotNull(existingCde);

    int totalDefault = cedarConfig.getDefaultCategories().size();
    Console.Run<Integer> first = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES);
    assertEquals(0, first.result(), first.printed());
    assertTrue(first.printed().contains((totalDefault - 1) + " created, 1 already present."), first.printed());

    assertEquals("Existing deployment description",
        categories.getCategoryById(existingCde.getResourceId()).getDescription(),
        "Existing CDE metadata should stay untouched");

    CategoryPermissionServiceSession user1Permissions =
        CedarDataServices.getInstance().getCategoryPermissionServiceSession(user1);
    FolderServerCategory domain = categories.getCategoryByParentAndName(root.getResourceId(), "Domain");
    assertNotNull(domain);
    assertEquals(CategoryRole.VIEWER, user1Permissions.getCategoryAuthority(domain.getResourceId()).role());
    FolderServerCategory biomedical =
        categories.getCategoryByParentAndName(domain.getResourceId(), "Biomedical & Health Sciences");
    assertNotNull(biomedical);
    assertEquals(CategoryRole.CLASSIFIER,
        user1Permissions.getCategoryAuthority(biomedical.getResourceId()).role());

    Console.Run<Integer> repeat = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES);
    assertEquals(0, repeat.result(), repeat.printed());
    assertTrue(repeat.printed().contains("0 created, " + totalDefault + " already present."), repeat.printed());
  }

  @Test
  void customFileSeedsAdditionalBranchesAndRejectsBadUsageOrFiles(@TempDir Path dir) throws Exception {
    Path custom = Files.writeString(dir.resolve("consortia.yml"), """
        categories:
          - name: "Programs & Consortia"
            description: "Ignored for existing node"
            identifier: "CEDAR-CAT-PROGRAMS"
            children:
              - name: "HuBMAP"
                description: "Human BioMolecular Atlas Program"
                identifier: "CUSTOM-PROGRAM-HUBMAP"
        """);

    Console.Run<Integer> ok = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES, "--file", custom.toString());
    assertEquals(0, ok.result(), ok.printed());
    assertTrue(ok.printed().contains("1 created, 1 already present."), ok.printed());

    CedarRequestContext admin = CedarRequestContextFactory.fromUser(TestAuthUtil.getAdminUser(cedarConfig));
    CategoryServiceSession categories = CedarDataServices.getInstance().getCategoryServiceSession(admin);
    FolderServerCategory root = categories.getRootCategory();
    FolderServerCategory programs = categories.getCategoryByParentAndName(root.getResourceId(), "Programs & Consortia");
    FolderServerCategory hubmap = categories.getCategoryByParentAndName(programs.getResourceId(), "HuBMAP");
    assertNotNull(hubmap);

    Console.Run<Integer> badUsage = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES, "--unknown");
    assertEquals(-1, badUsage.result(), badUsage.printed());
    assertTrue(badUsage.printed().contains("Usage:"), badUsage.printed());

    Console.Run<Integer> missingFile = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES, "--file",
        dir.resolve("missing.yml").toString());
    assertEquals(-1, missingFile.result(), missingFile.printed());
    assertTrue(missingFile.printed().contains("Could not load category catalog"), missingFile.printed());

    // Clean up custom node so the graph retains only the packaged seed.
    assertTrue(categories.deleteCategoryById(hubmap.getResourceId()));
  }

  @Test
  void unprovisionedGraphWithoutAdminFailsCleanly() throws Exception {
    CedarRequestContext admin = CedarRequestContextFactory.fromUser(TestAuthUtil.getAdminUser(cedarConfig));
    CedarDataServices.getInstance().getAdminServiceSession(admin).wipeAllData();
    try {
      Console.Run<Integer> failed = run(TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES);
      assertEquals(-1, failed.result(), failed.printed());
      assertTrue(failed.printed().contains("Could not seed default categories"), failed.printed());
    } finally {
      EmbeddedCedarNeo4j.resetAndSeed(cedarConfig);
    }
  }

  private static Console.Run<Integer> run(String... args) throws Exception {
    return Console.run(() -> {
      GraphDbSeedDefaultCategories task = new GraphDbSeedDefaultCategories();
      task.setArguments(args);
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });
  }
}
