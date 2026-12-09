package org.metadatacenter.admin.task;

import java.util.Map;

public class SearchRegenerateIndex extends AbstractCedarAdminTaskWithAdminUser {

  public SearchRegenerateIndex() {
    description.add("It makes a REST call to the Resource server to regenerate the Elasticsearch search index");
    description.add("Note that the Resource server must be running before executing this command");
    description.add("The Resource server runs the regeneration in the background; the task returns once it is queued");
  }

  @Override
  public int execute() {
    String url = cedarConfig.getServers().getResource().getRegenerateSearchIndex();
    return requestQueuedJob("search index regeneration", url, Map.of("force", true)) ? 0 : -1;
  }

}
