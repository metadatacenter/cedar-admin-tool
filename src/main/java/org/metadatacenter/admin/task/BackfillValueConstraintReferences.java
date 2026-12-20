package org.metadatacenter.admin.task;

import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;

import java.io.IOException;
import java.util.List;

public final class BackfillValueConstraintReferences extends AbstractCedarAdminTask {

  public BackfillValueConstraintReferences() {
    description.add("Report missing MongoDB value constraint reference lists.");
    description.add("Pass --apply to create indexes and populate missing lists on unchanged documents.");
  }

  @Override public void init() {
    initMongoCollectionNames();
  }

  @Override public int execute() {
    String name = TaskRegistry.BACKFILL_VALUE_CONSTRAINT_REFERENCES;
    boolean apply = List.of(name, "--apply").equals(arguments);
    if (!apply && !List.of(name).equals(arguments)) {
      out.error("Usage: " + name + " [--apply]");
      return -1;
    }
    try {
      var client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
      var collections = new ValueConstraintReferenceGuard.Collections(templateFieldsCollectionName,
          templateElementsCollectionName, templatesCollectionName, valueConstraintsCollectionName);
      var result = new ValueConstraintReferenceGuard(client, mongoDatabaseName, collections).backfillReferences(apply);
      out.println("Eligible: " + result.eligible() + ", updated: " + result.updated()
          + ", unreadable: " + result.unreadable());
      if (result.unreadable() > 0 || (apply && result.eligible() != result.updated())) {
        out.error("Check unreadable references or concurrent changes and repeat the report.");
        return -1;
      }
      return 0;
    } catch (IOException | RuntimeException e) {
      out.error("Could not complete the reference backfill. Rerun the report before retrying.", e);
      return -1;
    }
  }
}
