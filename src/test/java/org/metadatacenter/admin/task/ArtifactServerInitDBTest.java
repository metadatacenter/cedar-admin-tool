package org.metadatacenter.admin.task;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.admin.util.AdminOutput;
import org.metadatacenter.admin.util.TaskExecutor;
import org.metadatacenter.admin.util.TaskRegistry;
import org.metadatacenter.server.dao.mongodb.GenericLDDaoMongoDB;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.test.EmbeddedCedarMongo;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The native path that provisions the artifact store: a unique index on {@code @id} in each of the
 * five artifact collections. The artifact server neither creates that index nor notices its
 * absence, and without it two concurrent creates of one identifier both succeed and every lookup is
 * a full scan. Production ran for years without it, so the task that creates it is tested against a
 * real MongoDB rather than trusted.
 */
@Tag("integration")
class ArtifactServerInitDBTest {

  static {
    EmbeddedCedarMongo.startAndRedirectEnvironment();
  }

  private static ArtifactServerInitDB preparedTask() {
    CedarConfig cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
    CedarDataServices.initializeMongoClientFactoryForDocuments(cedarConfig.getArtifactServerConfig().getMongoConnection());
    ArtifactServerInitDB task = new ArtifactServerInitDB();
    task.injectConfig(cedarConfig);
    task.setOutput(new AdminOutput());
    task.init();
    return task;
  }

  private static MongoDatabase database(ArtifactServerInitDB task) {
    return CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(task.mongoDatabaseName);
  }

  private static boolean hasUniqueIdIndex(MongoCollection<Document> collection) {
    return collection.listIndexes().into(new ArrayList<>()).stream()
        .anyMatch(candidate -> new Document("@id", 1).equals(candidate.get("key", Document.class))
            && candidate.getBoolean("unique", false));
  }

  @Test
  void referenceUpgradeRequiresExplicitApplyAndLeavesInstancesAlone() {
    var init = preparedTask();
    var db = database(init);
    var fields = db.getCollection(init.templateFieldsCollectionName);
    var instances = db.getCollection(init.templateInstancesCollectionName);
    String name = TaskRegistry.BACKFILL_VALUE_CONSTRAINT_REFERENCES;
    String key = GenericLDDaoMongoDB.INTERNAL_REFERENCES_FIELD;
    var field = new Document("@id", "backfill-field");
    var instance = new Document("@id", "backfill-instance").append(key, new Document("@value", "answer"));
    try {
      fields.insertOne(field);
      instances.insertOne(instance);
      assertEquals(0, TaskExecutor.executeOneTask(init.cedarConfig, name, init.out, new String[]{name}));
      assertEquals(-1, TaskExecutor.executeOneTask(init.cedarConfig, name, init.out, new String[]{name, "--aply"}));
      assertEquals(field, fields.find(field).first());
      assertEquals(0, TaskExecutor.executeOneTask(init.cedarConfig, name, init.out, new String[]{name, "--apply"}));
      assertEquals(new Document(field).append(key, List.of()), fields.find(field).first());
      assertEquals(instance, instances.find(instance).first());
    } finally {
      fields.deleteOne(field);
      instances.deleteOne(instance);
    }
  }

  @Test
  void theTaskCreatesAUniqueIdIndexOnEveryArtifactCollection() {
    ArtifactServerInitDB task = preparedTask();
    MongoDatabase database = database(task);
    List<String> collections = List.of(task.templateFieldsCollectionName, task.templateElementsCollectionName,
        task.templatesCollectionName, task.templateInstancesCollectionName, task.valueConstraintsCollectionName);
    assertEquals(EmbeddedCedarMongo.ARTIFACT_COLLECTIONS, collections,
        "the task should provision the collections the artifact server uses");

    // The embedded store arrives provisioned, as a real one should be, so the indexes are removed
    // first and the task has to create them.
    collections.forEach(name -> database.getCollection(name).dropIndexes());

    assertEquals(0, task.execute());
    assertEquals(0, task.execute(), "running the task again should change nothing");

    var definitions = database.getCollection(task.valueConstraintsCollectionName);
    String predecessor = "https://repo.metadatacenter.orgx/value-constraints/previous";
    try {
      definitions.insertOne(new Document("@id", "first").append("pav:previousVersion", predecessor));
      MongoWriteException conflict = assertThrows(MongoWriteException.class, () ->
          definitions.insertOne(new Document("@id", "second").append("pav:previousVersion", predecessor)));
      assertEquals(11000, conflict.getError().getCode());
      definitions.insertOne(new Document("@id", "independent"));
    } finally {
      definitions.deleteMany(new Document("@id", new Document("$in", List.of("first", "second", "independent"))));
    }

    for (String name : collections) {
      MongoCollection<Document> collection = database.getCollection(name);
      Document index = collection.listIndexes().into(new ArrayList<>()).stream()
          .filter(candidate -> new Document("@id", 1).equals(candidate.get("key", Document.class)))
          .findFirst()
          .orElseThrow(() -> new AssertionError(name + " has no index on @id"));
      assertTrue(index.getBoolean("unique", false), name + "'s @id index should be unique");

      String id = "https://repo.metadatacenter.orgx/" + name + "/duplicate";
      try {
        collection.insertOne(new Document("@id", id));
        MongoWriteException refused = assertThrows(MongoWriteException.class,
            () -> collection.insertOne(new Document("@id", id)), name + " should refuse a second document with one @id");
        assertEquals(11000, refused.getError().getCode(), "the refusal should be a duplicate key");
      } finally {
        collection.deleteMany(new Document("@id", id));
      }
    }
  }

  @Test
  void upgradingAnExistingStoreAddsTheValueConstraintsIndexWithoutTouchingExistingData() {
    ArtifactServerInitDB task = preparedTask();
    MongoDatabase database = database(task);
    assertEquals(0, task.execute());

    String existingTemplateId = "https://repo.metadatacenter.orgx/templates/existing-before-upgrade";
    MongoCollection<Document> templates = database.getCollection(task.templatesCollectionName);
    MongoCollection<Document> valueConstraints = database.getCollection(task.valueConstraintsCollectionName);
    try {
      templates.insertOne(new Document("@id", existingTemplateId).append("schema:name", "Existing Template"));
      // Simulate an installation provisioned before value-constraints existed.
      valueConstraints.drop();
      assertFalse(hasUniqueIdIndex(valueConstraints));

      assertEquals(0, task.execute(), "upgrading an existing store should succeed");
      assertEquals(0, task.execute(), "repeating the upgrade should be idempotent");
      assertTrue(hasUniqueIdIndex(valueConstraints), "value-constraints should carry a unique @id index after upgrade");
      assertEquals(1, templates.countDocuments(new Document("@id", existingTemplateId)),
          "existing documents in other collections must remain untouched");
    } finally {
      templates.deleteMany(new Document("@id", existingTemplateId));
      assertEquals(0, task.execute());
    }
  }

  @Test
  void anAliasedValueConstraintCollectionIsRefused() throws Exception {
    ArtifactServerInitDB task = preparedTask();
    task.valueConstraintsCollectionName = task.templateFieldsCollectionName;
    Console.Run<Integer> refused = Console.run(task::execute);
    assertEquals(-1, refused.result(), refused.printed());
    assertTrue(refused.printed().contains("separate MongoDB collection"), refused.printed());
  }

  @Test
  void missingCollectionConfigurationIsRefusedBeforeAnythingChanges() throws Exception {
    ArtifactServerInitDB task = preparedTask();
    MongoDatabase database = database(task);
    MongoCollection<Document> valueConstraints = database.getCollection(task.valueConstraintsCollectionName);
    try {
      valueConstraints.dropIndexes();
      task.valueConstraintsCollectionName = null;

      Console.Run<Integer> refused = Console.run(task::execute);

      assertEquals(-1, refused.result(), refused.printed());
      assertTrue(refused.printed().contains("Missing MongoDB collection configuration for 'value-constraint'"),
          refused.printed());
      assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
      assertFalse(hasUniqueIdIndex(valueConstraints), "no index should be created when configuration is incomplete");
    } finally {
      assertEquals(0, preparedTask().execute());
    }
  }

  @Test
  void duplicateIdsInAnUnindexedCollectionAreRefusedBeforeAnythingChanges() throws Exception {
    ArtifactServerInitDB task = preparedTask();
    MongoDatabase database = database(task);
    MongoCollection<Document> fields = database.getCollection(task.templateFieldsCollectionName);
    MongoCollection<Document> valueConstraints = database.getCollection(task.valueConstraintsCollectionName);
    String duplicateId = "https://repo.metadatacenter.orgx/value-constraints/duplicate-before-init";
    try {
      fields.dropIndexes();
      valueConstraints.dropIndexes();
      valueConstraints.insertOne(new Document("@id", duplicateId));
      valueConstraints.insertOne(new Document("@id", duplicateId));

      Console.Run<Integer> refused = Console.run(task::execute);

      assertEquals(-1, refused.result(), refused.printed());
      assertTrue(refused.printed().contains(task.valueConstraintsCollectionName + ".@id"), refused.printed());
      assertTrue(refused.printed().contains(duplicateId), refused.printed());
      assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
      assertFalse(hasUniqueIdIndex(fields), "earlier collections should not be modified when a prerequisite fails");
      assertFalse(hasUniqueIdIndex(valueConstraints));
    } finally {
      valueConstraints.deleteMany(new Document("@id", duplicateId));
      assertEquals(0, preparedTask().execute());
    }
  }

  @Test
  void aNonUniqueIdIndexIsRefusedBeforeAnythingChanges() throws Exception {
    ArtifactServerInitDB task = preparedTask();
    MongoDatabase database = database(task);
    MongoCollection<Document> valueConstraints = database.getCollection(task.valueConstraintsCollectionName);
    try {
      valueConstraints.dropIndexes();
      valueConstraints.createIndex(new Document("@id", 1));

      Console.Run<Integer> refused = Console.run(task::execute);

      assertEquals(-1, refused.result(), refused.printed());
      assertTrue(refused.printed().contains("non-unique index"), refused.printed());
      assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
      assertFalse(hasUniqueIdIndex(valueConstraints));
    } finally {
      valueConstraints.dropIndexes();
      assertEquals(0, preparedTask().execute());
    }
  }
}
