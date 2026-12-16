package org.metadatacenter.admin.task;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.Document;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.util.dw.ArtifactIdIndexProbe;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.CedarResourceType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ArtifactServerInitDB extends AbstractCedarAdminTask {

  public ArtifactServerInitDB() {
    description.add("Initializes Artifact Server MongoDB collections.");
    description.add("Validates prerequisites and adds unique @id indices to the artifact collections.");
  }

  @Override
  public void init() {
    initMongoCollectionNames();
  }

  private void createUniqueIndex(MongoClient mongoClient, String collectionName, String fieldName) {
    out.info("Creating unique index on: " + collectionName + "." + fieldName);
    MongoCollection<Document> collection = mongoClient.getDatabase(mongoDatabaseName).getCollection(collectionName);

    BsonDocument fields = new BsonDocument();
    fields.append(fieldName, new BsonInt32(1));
    IndexOptions opt = new IndexOptions();
    opt.unique(true);
    collection.createIndex(fields, opt);
  }

  @Override
  public int execute() {
    List<String> configViolations = configurationViolations();
    if (!configViolations.isEmpty()) {
      configViolations.forEach(out::error);
      out.error("Artifact store configuration is incomplete. Nothing was changed.");
      return -1;
    }

    List<String> collections = List.of(
        templateFieldsCollectionName,
        templateElementsCollectionName,
        templatesCollectionName,
        templateInstancesCollectionName,
        valueConstraintsCollectionName);

    MongoClient mongoClientForDocuments = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    MongoDatabase database = mongoClientForDocuments.getDatabase(mongoDatabaseName);

    List<String> storeViolations = storeViolations(database, collections);
    if (!storeViolations.isEmpty()) {
      storeViolations.forEach(out::error);
      out.error((storeViolations.size() == 1 ? "1 prerequisite failed" : storeViolations.size() + " prerequisites failed")
          + ". Nothing was changed. Resolve the issues listed, then run the task again.");
      return -1;
    }

    ArtifactIdIndexProbe probe = new ArtifactIdIndexProbe(mongoClientForDocuments, mongoDatabaseName, collections);
    ArtifactIdIndexProbe.Status current = probe.inspect();
    if (current.unreadable().isPresent()) {
      out.error(current.describe());
      return -1;
    }
    for (String collectionName : current.withoutIndex()) {
      createUniqueIndex(mongoClientForDocuments, collectionName, LinkedData.ID);
    }

    // One successor per predecessor. Initial drafts have no predecessor and remain independent.
    database.getCollection(valueConstraintsCollectionName).createIndex(new Document(PREDECESSOR, 1),
        new IndexOptions().unique(true).partialFilterExpression(HAS_PREDECESSOR));

    ArtifactIdIndexProbe.Status status = probe.inspect();
    if (!status.complete()) {
      out.error(status.describe());
      return -1;
    }
    out.info(status.describe());

    return 0;
  }

  private List<String> configurationViolations() {
    List<String> violations = new ArrayList<>();
    if (isBlank(mongoDatabaseName)) {
      violations.add("Missing MongoDB database name (artifactServer.mongoConnection.databaseName).");
    }
    Map<String, String> requiredCollections = new LinkedHashMap<>();
    requiredCollections.put(CedarResourceType.FIELD.getValue(), templateFieldsCollectionName);
    requiredCollections.put(CedarResourceType.ELEMENT.getValue(), templateElementsCollectionName);
    requiredCollections.put(CedarResourceType.TEMPLATE.getValue(), templatesCollectionName);
    requiredCollections.put(CedarResourceType.INSTANCE.getValue(), templateInstancesCollectionName);
    requiredCollections.put(CedarResourceType.VALUE_CONSTRAINT.getValue(), valueConstraintsCollectionName);
    if (requiredCollections.values().stream().distinct().count() != requiredCollections.size()) {
      violations.add("Each artifact kind requires a separate MongoDB collection.");
    }
    for (Map.Entry<String, String> entry : requiredCollections.entrySet()) {
      if (isBlank(entry.getValue())) {
        violations.add("Missing MongoDB collection configuration for '" + entry.getKey() + "'.");
      }
    }
    return violations;
  }

  private static final String PREDECESSOR = "pav:previousVersion";
  private static final Document HAS_PREDECESSOR = new Document(PREDECESSOR, new Document("$type", "string"));

  private List<String> storeViolations(MongoDatabase database, List<String> collections) {
    List<String> violations = new ArrayList<>();
    for (String collectionName : collections) {
      MongoCollection<Document> collection = database.getCollection(collectionName);
      boolean definitions = collectionName.equals(valueConstraintsCollectionName);
      boolean hasSuccessorIndex = false;
      boolean hasUniqueIdIndex = false;
      boolean hasNonUniqueIdIndex = false;
      for (Document index : collection.listIndexes().into(new ArrayList<>())) {
        Document key = index.get("key", Document.class);
        if (definitions && new Document(PREDECESSOR, 1).equals(key)) {
          if (index.getBoolean("unique", false) && HAS_PREDECESSOR.equals(index.get("partialFilterExpression"))) {
            hasSuccessorIndex = true;
          } else {
            violations.add("Review the incompatible successor index on " + collectionName + "." + PREDECESSOR + ".");
          }
        }
        if (key != null && key.size() == 1 && key.get(LinkedData.ID) instanceof Number direction
            && Math.abs(direction.doubleValue()) == 1) {
          if (index.containsKey("partialFilterExpression")) {
            violations.add("Collection '" + collectionName + "' has a partial index on " + LinkedData.ID + ".");
            continue;
          }
          if (index.getBoolean("unique", false)) {
            hasUniqueIdIndex = true;
          } else {
            hasNonUniqueIdIndex = true;
            violations.add("Collection '" + collectionName + "' has a non-unique index '"
                + index.getString("name") + "' on " + LinkedData.ID
                + ". Review it before retrying.");
          }
        }
      }
      if (definitions && !hasSuccessorIndex && collection.aggregate(List.of(
          new Document("$match", HAS_PREDECESSOR),
          new Document("$group", new Document("_id", "$" + PREDECESSOR).append("count", new Document("$sum", 1))),
          new Document("$match", new Document("count", new Document("$gt", 1))),
          new Document("$limit", 1))).first() != null) {
        violations.add("Multiple value constraints have the same predecessor. Reconcile the version chain first.");
      }
      if (!hasUniqueIdIndex && !hasNonUniqueIdIndex) {
        List<Document> duplicates = collection.aggregate(List.of(
            new Document("$group", new Document("_id", "$" + LinkedData.ID).append("count", new Document("$sum", 1))),
            new Document("$match", new Document("count", new Document("$gt", 1))),
            new Document("$limit", 10)
        )).into(new ArrayList<>());
        for (Document duplicate : duplicates) {
          Object idValue = duplicate.get("_id");
          long count = ((Number) duplicate.get("count")).longValue();
          violations.add("The unique index on " + collectionName + "." + LinkedData.ID + " cannot be created: "
              + count + " documents hold " + (idValue == null ? "<missing/null>" : "'" + idValue + "'") + ".");
        }
      }
    }
    return violations;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

}
