package org.metadatacenter.admin.task;

import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfigurationException;
import org.metadatacenter.config.DefaultCategoryCatalog;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.AdminServiceSession;
import org.metadatacenter.server.DefaultCategorySeedReport;

import java.nio.file.Path;

public class GraphDbSeedDefaultCategories extends AbstractCedarAdminTask {

  public GraphDbSeedDefaultCategories() {
    description.add("Creates missing default CEDAR categories and their default Everyone roles.");
    description.add("Leaves existing categories, descriptions and permissions unchanged.");
    description.add("Pass --file <path> to seed from a custom category catalog YAML file.");
  }

  @Override
  public void init() {
  }

  @Override
  public int execute() {
    String name = TaskRegistry.GRAPH_DB_SERVER_SEED_DEFAULT_CATEGORIES;
    DefaultCategoryCatalog catalog;
    if (arguments == null || arguments.size() <= 1) {
      catalog = cedarConfig.getDefaultCategories();
    } else if (arguments.size() == 3 && "--file".equals(arguments.get(1)) && !arguments.get(2).isBlank()) {
      try {
        catalog = DefaultCategoryCatalog.load(Path.of(arguments.get(2)));
      } catch (CedarConfigurationException e) {
        out.error("Could not load category catalog: " + e.getMessage());
        return -1;
      }
    } else {
      out.error("Usage: " + name + " [--file <path>]");
      return -1;
    }

    try {
      CedarRequestContext adminContext = CedarRequestContextFactory.fromAdminUser(cedarConfig, getNeoUserService());
      AdminServiceSession adminSession = CedarDataServices.getInstance().getAdminServiceSession(adminContext);
      DefaultCategorySeedReport report = adminSession.ensureDefaultCategoriesExist(catalog);
      out.println("Default categories: " + report.created() + " created, " + report.existing() + " already present.");
      return 0;
    } catch (RuntimeException e) {
      out.error("Could not seed default categories.", e);
      return -1;
    }
  }
}
