package org.metadatacenter.admin.task;

import java.util.Map;

public class SearchGenerateEmptyIndex extends AbstractCedarAdminTaskWithAdminUser {

  public SearchGenerateEmptyIndex() {
    description.add("It makes a REST call to the Resource server to generate an empty Elasticsearch search index");
    description.add("Note that the Resource server must be running before executing this command");
    description.add("The Resource server runs the generation in the background; the task returns once it is queued");
  }

  @Override
  public int execute() {
    String url = cedarConfig.getServers().getResource().getGenerateEmptySearchIndex();
    return requestQueuedJob("empty search index generation", url, Map.of()) ? 0 : -1;
  }

}
