package org.metadatacenter.admin.task;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.metadatacenter.admin.StubHttpServer;
import org.metadatacenter.admin.util.AdminOutput;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two tasks ask the resource server to rebuild or empty the search index, as the administrator. The server runs
 * either as a background job: it answers 202 when it has queued the job, and 409 when another job holds the index.
 * The task succeeds only when the job was queued, and otherwise fails, so that a script or system-reset that runs it
 * stops there. Here the resource server's address points at a local stand-in.
 */
@Tag("integration")
@ExtendWith(FreshStores.class)
class IndexTasksTest {

  private record Case(String key, Supplier<AbstractCedarAdminTaskWithAdminUser> task, String path, Boolean force) {
  }

  private static final List<Case> CASES = List.of(
      new Case("search-regenerateIndex", SearchRegenerateIndex::new, "/command/regenerate-search-index", true),
      new Case("search-generateEmptyIndex", SearchGenerateEmptyIndex::new, "/command/generate-empty-search-index", null));

  private static StubHttpServer resourceServer;
  private static Map<String, String> environmentBefore;
  private static CedarConfig cedarConfig;

  @BeforeAll
  static void pointAtAStandInResourceServer() throws Exception {
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.ADMIN_TOOL);
    resourceServer = new StubHttpServer();
    environmentBefore = CedarEnvironmentSource.hasOverride() ? CedarEnvironmentSource.getAll() : null;
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_RESOURCE_SERVER_HOST", resourceServer.host());
    environment.put("CEDAR_RESOURCE_HTTP_PORT", String.valueOf(resourceServer.port()));
    CedarEnvironmentSource.setOverride(environment);
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
  }

  @AfterAll
  static void restoreTheEnvironment() {
    CedarEnvironmentSource.setOverride(environmentBefore);
    resourceServer.close();
  }

  @Test
  void eachTaskSucceedsWhenTheServerQueuesTheJob() throws Exception {
    for (Case c : CASES) {
      resourceServer.answer("POST", c.path(), 202, "{\"jobId\": \"j-1\"}", Map.of("Location", "/jobs/j-1"));
      Console.Run<Integer> run = run(c);
      assertEquals(0, run.result(), c.key() + ": " + run.printed());
      assertTrue(run.printed().contains("queued"), c.key() + ": " + run.printed());
      assertTrue(run.printed().contains(resourceServer.url() + "/jobs/j-1"), c.key() + ": " + run.printed());
      assertFalse(run.printed().contains("not completed"), c.key() + ": " + run.printed());

      StubHttpServer.Request request = resourceServer.requests("POST", c.path()).get(0);
      assertEquals("apiKey " + cedarConfig.getAdminUserConfig().getApiKey(), request.authorization(), c.key());
      JsonNode body = JsonMapper.STRICT_MAPPER.readTree(request.body());
      assertEquals(c.force() == null ? 0 : 1, body.size(), c.key() + ": " + request.body());
      if (c.force() != null) {
        assertEquals(c.force(), body.get("force").asBoolean(), c.key());
      }
    }
  }

  @Test
  void eachTaskFailsAndNamesTheRunningJobWhenTheIndexIsBusy() throws Exception {
    for (Case c : CASES) {
      resourceServer.answer("POST", c.path(), 409,
          "{\"message\": \"A regenerate-search-index job started at 2026-12-09T04:28:17Z is still running\"}",
          Map.of("Location", "/jobs/j-0"));
      Console.Run<Integer> run = run(c);
      assertEquals(-1, run.result(), c.key());
      assertTrue(run.printed().contains("already running"), c.key() + ": " + run.printed());
      assertTrue(run.printed().contains(resourceServer.url() + "/jobs/j-0"), c.key() + ": " + run.printed());
      assertTrue(run.printed().contains("started at 2026-12-09T04:28:17Z"), c.key() + ": " + run.printed());
    }
  }

  @Test
  void eachTaskFailsWhenTheServerRefuses() throws Exception {
    // 200 is not how the server answers a queued job, so it is not taken to mean the job will run.
    for (int status : new int[]{200, 503}) {
      for (Case c : CASES) {
        resourceServer.answer("POST", c.path(), status, "{}");
        Console.Run<Integer> run = run(c);
        assertEquals(-1, run.result(), c.key() + " " + status);
        assertTrue(run.printed().contains("HTTP status code: " + status), c.key() + ": " + run.printed());
      }
    }
  }

  private static Console.Run<Integer> run(Case c) throws Exception {
    return Console.run(() -> {
      AbstractCedarAdminTaskWithAdminUser task = c.task().get();
      task.setArguments(new String[]{c.key()});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });
  }
}
