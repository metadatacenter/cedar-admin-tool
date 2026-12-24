package org.metadatacenter.admin.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import org.apache.commons.io.FileUtils;
import org.bson.BsonDocument;
import org.bson.Document;
import org.metadatacenter.admin.task.importexport.CategoryImportValidator;
import org.metadatacenter.admin.task.importexport.CategoryRestorePlan;
import org.metadatacenter.admin.task.importexport.CategoryRestorer;
import org.metadatacenter.admin.task.importexport.ImpexArtifactStores;
import org.metadatacenter.admin.task.importexport.ImportExportConstants;
import org.metadatacenter.admin.task.importexport.ValueConstraintImportValidator;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.util.dw.ArtifactIdIndexProbe;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.exception.security.CedarAccessException;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarUntypedResourceId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.AdminServiceSession;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.GraphServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

public class ImpexImportAll extends AbstractNeo4JAccessTask {

  public static final String DEFAULT_SORT = "name";

  private GraphServiceSession neo4jGraphSession;
  private ObjectMapper prettyMapper;
  private List<CedarResourceType> resourceTypeList;
  private List<String> sortList;
  /** The artifact store's services, every bound-schema write checked by the value-constraint reference guard. */
  private ImpexArtifactStores stores;


  /** The archives whose document the import could not write; any fails the import. */
  private List<String> documentsNotWritten;

  /** The exported identifiers of the categories, whose arcs the category restore writes instead of the arc replay. */
  private Set<String> categoryIds = java.util.Collections.emptySet();

  public ImpexImportAll() {
    description.add("Imports users, groups, categories, folders and resources from a directory structure");
    description.add("The import is executed using the cedar-admin user");
    description.add("The import source is the $CEDAR_HOME/import folder");
  }

  @Override
  public void init() {
    super.init();
  }

  @Override
  public int execute() {
    String importDir = cedarConfig.getImportExportConfig().getImportDir();
    out.println("Import dir:=>" + importDir + "<=");
    Path staged = null;
    try {
      staged = Files.createTempDirectory("cedar-import-");
      stageExport(Paths.get(importDir), staged);
      return restore(staged, importDir);
    } catch (IOException e) {
      out.error("Cannot stage export " + importDir + ": " + e.getMessage() + ". Nothing was changed.");
      return -1;
    } finally {
      if (staged != null) {
        try {
          FileUtils.deleteDirectory(staged.toFile());
        } catch (IOException e) {
          out.warn("Could not remove private export copy " + staged + ": " + e.getMessage());
        }
      }
    }
  }

  // Validate and restore the same private copy, even if the original export changes during confirmation.
  static void stageExport(Path source, Path staged) throws IOException {
    for (String name : List.of("users", "groups", "resources", ImportExportConstants.CATEGORIES_DIR,
        ImportExportConstants.MANIFEST_FILE)) {
      Path entry = source.resolve(name);
      if (Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }
      try (var paths = Files.walk(entry)) {
        var iterator = paths.iterator();
        while (iterator.hasNext()) {
          Path path = iterator.next();
          if (Files.isSymbolicLink(path) || !(Files.isDirectory(path) || Files.isRegularFile(path))) {
            throw new IOException("Unsupported export entry " + path);
          }
          Files.copy(path, staged.resolve(source.relativize(path)));
        }
      } catch (java.io.UncheckedIOException e) {
        throw e.getCause();
      }
    }
  }

  private int restore(Path importPath, String importDir) {
    Path userImportPath = importPath.resolve("users");
    Path groupImportPath = importPath.resolve("groups");
    Path resourceImportPath = importPath.resolve("resources");

    // Operator diagnostics name the original export, which remains after the private copy is removed.
    Path source = Paths.get(importDir);
    java.util.function.Consumer<String> report = message -> out.error(message.replace(importPath.toString(), source.toString()));
    List<Path> userArchives = collectArchives(userImportPath);
    List<Path> groupArchives = collectArchives(groupImportPath);
    List<Path> resourceArchives = collectArchives(resourceImportPath);

    // The import acts throughout as the export's administrator, recognized by the configured API key, so it needs an
    // administrator neither in the graph it replaces nor in the one it builds.
    CedarRequestContext administrator;
    try {
      administrator = exportedAdministrator(userArchives);
    } catch (IllegalStateException e) {
      report.accept(e.getMessage() + ". Nothing was changed.");
      return -1;
    }
    if (administrator == null) {
      out.error("The import holds no user with the configured administrator's API key. Nothing was changed.");
      return -1;
    }

    // The import empties both stores before it reads an artifact's archive, so every archive, standalone
    // value constraint, predecessor chain, bound-field reference and effective rule snapshot is validated first.
    List<String> auxiliaryErrors = new ArrayList<>();
    for (Path p : userArchives) {
      String reason = ValueConstraintImportValidator.validateAuxiliaryArchive(p, true);
      if (reason != null) {
        auxiliaryErrors.add(reason);
      }
    }
    for (Path p : groupArchives) {
      String reason = ValueConstraintImportValidator.validateAuxiliaryArchive(p, false);
      if (reason != null) {
        auxiliaryErrors.add(reason);
      }
    }

    ValueConstraintImportValidator.ValidationResult validation =
        ValueConstraintImportValidator.validateResourceArchives(resourceArchives);
    // The category tree, its roles and its assignments are checked against the users, groups and artifacts in the
    // export, so a damaged category export refuses the import rather than being skipped or restored in part.
    List<Path> categoryArchives = collectArchives(importPath.resolve(ImportExportConstants.CATEGORIES_DIR));
    CategoryRestorePlan categoryPlan = CategoryImportValidator.validate(importPath, categoryArchives, userArchives,
        groupArchives, resourceArchives);
    if (!auxiliaryErrors.isEmpty() || !validation.isValid() || !categoryPlan.isValid()) {
      auxiliaryErrors.forEach(report);
      validation.errors().forEach(report);
      categoryPlan.errors().forEach(report);
      int resourceErrorCount = validation.errors().size();
      int categoryErrorCount = categoryPlan.errors().size();
      if (resourceErrorCount > 0) {
        out.error((resourceErrorCount == 1 ? "1 resource archive cannot" : resourceErrorCount + " resource archives cannot")
            + " be imported. Nothing was changed.");
      } else if (!auxiliaryErrors.isEmpty()) {
        out.error((auxiliaryErrors.size() == 1 ? "1 user or group archive cannot"
            : auxiliaryErrors.size() + " user or group archives cannot") + " be imported. Nothing was changed.");
      } else {
        out.error((categoryErrorCount == 1 ? "1 category problem prevents" : categoryErrorCount
            + " category problems prevent") + " the import. Nothing was changed.");
      }
      return -1;
    }
    categoryIds = categoryPlan.categoryIds();

    // Every collection is emptied before anything is written, so all five must be configured, even for an export
    // made before value constraints existed. Opening the stores here also builds the reference guard before the
    // wipe, so a store that cannot be opened refuses the import while both stores are intact.
    MongoConfig artifactServerConfig = cedarConfig.getArtifactServerConfig();
    String mongoDatabaseName = artifactServerConfig.getDatabaseName();
    List<CedarResourceType> unconfigured = ImpexArtifactStores.unconfiguredTypes(artifactServerConfig);
    if (!unconfigured.isEmpty()) {
      out.error("The artifact store configuration names no MongoDB collection for "
          + unconfigured.stream().map(CedarResourceType::getValue).toList() + ". Nothing was changed.");
      return -1;
    }
    MongoClient mongoClientForDocuments = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    try {
      stores = ImpexArtifactStores.open(mongoClientForDocuments, artifactServerConfig);
    } catch (RuntimeException e) {
      out.error("The artifact store cannot be opened for the restore. Nothing was changed.", e);
      return -1;
    }

    if (validation.valueConstraintCount() > 0) {
      String vcCollection = artifactServerConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);
      ArtifactIdIndexProbe.Status vcIndexStatus =
          new ArtifactIdIndexProbe(mongoClientForDocuments, mongoDatabaseName, List.of(vcCollection)).inspect();
      if (!vcIndexStatus.complete()) {
        out.error("The value-constraint collection is not ready for import: " + vcIndexStatus.describe()
            + " Run artifactServer-initDB first. Nothing was changed.");
        return -1;
      }
    }

    // Reading any predecessor exercises the same unique partial index the store requires on
    // successor creation. The current contents of the collection are irrelevant to this check.
    if (validation.predecessorForIndexCheck().isPresent()) {
      try {
        stores.valueConstraints().hasSuccessor(validation.predecessorForIndexCheck().orElseThrow());
      } catch (IOException missingIndex) {
        out.error("The value-constraint successor index is unavailable. Run artifactServer-initDB first. "
            + "Nothing was changed.", missingIndex);
        return -1;
      }
    }

    if (!confirmReplacement(importDir, mongoDatabaseName)) {
      return -1;
    }

    prettyMapper = new ObjectMapper();
    prettyMapper.enable(SerializationFeature.INDENT_OUTPUT);

    resourceTypeList = new ArrayList<>();
    resourceTypeList.add(CedarResourceType.FOLDER);
    resourceTypeList.add(CedarResourceType.FIELD);
    resourceTypeList.add(CedarResourceType.ELEMENT);
    resourceTypeList.add(CedarResourceType.TEMPLATE);
    resourceTypeList.add(CedarResourceType.INSTANCE);
    resourceTypeList.add(CedarResourceType.VALUE_CONSTRAINT);

    sortList = new ArrayList<>();
    sortList.add(DEFAULT_SORT);

    linkedDataUtil = cedarConfig.getLinkedDataUtil();
    documentsNotWritten = new ArrayList<>();

    out.info("Deleting data from MongoDB");
    deleteAllMongoData();

    out.info("Deleting everything from Neo4J");
    AdminServiceSession adminSession = CedarDataServices.getInstance().getAdminServiceSession(administrator);
    if (!adminSession.wipeAllData()) {
      out.error("Neo4j could not be emptied, so nothing was imported. The artifact store has already been emptied.");
      return -1;
    }

    neo4jGraphSession = CedarDataServices.getInstance().getGraphServiceSession(administrator);

    try {
      out.info("Importing users");
      userArchives.forEach(this::importUser);
      out.info("Importing groups");
      groupArchives.forEach(this::importGroup);
      // Insert each value constraint after its predecessor and before the artifacts that reference it.
      out.info("Importing resources");
      validation.restoreOrder().forEach(path -> importResource(path, source.resolve(importPath.relativize(path))));
      // An arc can join nodes in different archives. Restore it only after both endpoints exist.
      out.info("Importing arcs");
      userArchives.forEach(this::importIncomingArcs);
      groupArchives.forEach(this::importIncomingArcs);
      resourceArchives.forEach(this::importIncomingArcs);
    } catch (IllegalStateException e) {
      report.accept("Restore incomplete after clearing the stores. " + e.getMessage());
      return -1;
    }

    // A folder records its parent's identifier, which the export leaves to the CONTAINS arcs.
    out.info("Recording each folder's parent");
    if (!adminSession.backfillFolderParentIds()) {
      out.error("The folders' parent identifiers could not be recorded.");
      return -1;
    }

    // The categories come last, as their owners, roles and assignments name users, groups and artifacts.
    CategoryRestorer.Result categoryResult = null;
    if (categoryPlan.mode() == CategoryRestorePlan.Mode.RESTORE) {
      out.info("Restoring categories");
      categoryResult = CategoryRestorer.restore(categoryPlan, administrator.getCedarUser().getId(),
          categoryGraph(administrator));
      categoryResult.warnings().forEach(out::warn);
    }

    boolean failed = false;
    if (!documentsNotWritten.isEmpty()) {
      out.error((documentsNotWritten.size() == 1 ? "1 document was" : documentsNotWritten.size() + " documents were")
          + " not written to the artifact store, so their artifacts cannot be opened: " + documentsNotWritten);
      failed = true;
    }
    if (categoryResult != null && !categoryResult.isComplete()) {
      categoryResult.errors().forEach(report);
      out.error((categoryResult.errors().size() == 1 ? "1 category write" : categoryResult.errors().size()
          + " category writes") + " failed, so the category tree is incomplete. Both stores have already been "
          + "replaced, so restore the export again after correcting the cause.");
      failed = true;
    }
    if (failed) {
      return -1;
    }
    reportRestoreSummary(userArchives.size(), groupArchives.size(), validation, categoryPlan, categoryResult);
    return 0;
  }

  private void reportRestoreSummary(int userCount, int groupCount,
                                    ValueConstraintImportValidator.ValidationResult validation,
                                    CategoryRestorePlan categoryPlan, CategoryRestorer.Result categoryResult) {
    var counts = validation.resourceCounts();
    out.info("Restored " + userCount + " users, " + groupCount + " groups, "
        + counts.getOrDefault(CedarResourceType.FOLDER, 0) + " folders, "
        + counts.getOrDefault(CedarResourceType.FIELD, 0) + " fields, "
        + counts.getOrDefault(CedarResourceType.ELEMENT, 0) + " elements, "
        + counts.getOrDefault(CedarResourceType.TEMPLATE, 0) + " templates, "
        + counts.getOrDefault(CedarResourceType.INSTANCE, 0) + " instances, and "
        + validation.valueConstraintCount() + " value constraints ("
        + validation.boundFieldCount() + " bound fields verified).");
    String notRestoredCategories = "";
    if (categoryResult != null) {
      out.info("Restored " + categoryResult.restoredIds().size() + " categories with "
          + categoryResult.grantCount() + " roles and " + categoryResult.assignmentCount()
          + " artifact assignments. Category identifiers and archived provenance were retained.");
    } else {
      notRestoredCategories = "categories and category assignments (the export predates category backup"
          + (categoryPlan.skippedLegacyAssignments() > 0
          ? "; " + categoryPlan.skippedLegacyAssignments() + " recorded assignments were skipped" : "")
          + "; run graphDb-createGlobalObjects to create a root category), ";
    }
    out.info("Not restored by impex-importAll: " + notRestoredCategories + "OpenSearch index "
        + "(run search-regenerateIndex), Keycloak accounts/credentials, MongoDB/Neo4j indexes and constraints "
        + "(run artifactServer-initDB / graphDb-createIndices), and external terminology server releases.");
  }

  /** The graph operations of a category restore, through the graph library's sessions, acting as the administrator. */
  protected CategoryRestorer.CategoryGraph categoryGraph(CedarRequestContext administrator) {
    CategoryServiceSession categories = CedarDataServices.getInstance().getCategoryServiceSession(administrator);
    GraphServiceSession graph = CedarDataServices.getInstance().getGraphServiceSession(administrator);
    return new CategoryRestorer.CategoryGraph() {
      @Override
      public String createCategory(CategoryRestorePlan.Category category, String ownerId) {
        FolderServerCategory created = graph.restoreCategory(category.node(), CedarUserId.build(ownerId));
        return created == null ? null : created.getId();
      }

      @Override
      public boolean grant(String principalId, RelationLabel role, String categoryId) {
        return graph.createArc(CedarUntypedResourceId.build(principalId), role, CedarCategoryId.build(categoryId));
      }

      @Override
      public boolean assign(List<String> restoredCategoryIds, String artifactId) {
        return categories.restoreCategoriesOnArtifact(
            restoredCategoryIds.stream().map(CedarCategoryId::build).toList(), CedarUntypedArtifactId.build(artifactId));
      }
    };
  }

  static List<Path> collectArchives(Path rootFolder) {
    if (Files.notExists(rootFolder)) {
      return List.of();
    }
    try (var paths = Files.walk(rootFolder)) {
      return paths.filter(Files::isRegularFile).toList();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException("Cannot enumerate " + rootFolder, e);
    }
  }

  protected boolean confirmReplacement(String importDir, String mongoDatabaseName) {
    return getConfirmInput("Deleting every artifact document from MongoDB database '" + mongoDatabaseName +
        "' and all CEDAR data from Neo4j before importing from '" + importDir + "'...");
  }

  private void deleteAllMongoData() {
    MongoConfig store = cedarConfig.getArtifactServerConfig();
    MongoClient mongoClientForDocuments = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    for (CedarResourceType type : ImpexArtifactStores.DOCUMENT_TYPES) {
      emptyCollection(mongoClientForDocuments, store.getDatabaseName(), store.getMongoCollectionName(type));
    }
  }

  protected void emptyCollection(MongoClient client, String databaseName, String collectionName) {
    out.info("Deleting all data from collection: " + collectionName + ".");
    MongoCollection<Document> collection = client.getDatabase(databaseName).getCollection(collectionName);
    BsonDocument allFilter = new BsonDocument();
    collection.deleteMany(allFilter);
  }


  static JsonNode getArchivedFile(Path path, String name) {
    try (ZipFile zip = new ZipFile(path.toFile())) {
      var entry = zip.getEntry(name);
      if (entry == null) {
        if (ImportExportConstants.INCOMING_SUFFIX.equals(name)) {
          return JsonMapper.STRICT_MAPPER.createArrayNode();
        }
        throw new IOException("required entry is missing");
      }
      try (InputStream input = zip.getInputStream(entry)) {
        JsonNode body = JsonMapper.STRICT_MAPPER.readTree(input);
        if (body == null || body.isMissingNode() || body.isNull()) {
          throw new IOException("empty archive entry");
        }
        return body;
      }
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read " + path + " entry " + name + ": " + e.getMessage(), e);
    }
  }

  private void importUser(Path p) {
    System.out.println("Import user:" + p);
    neo4jGraphSession.createUser(getArchivedFile(p, ImportExportConstants.NODE_SUFFIX));
  }

  private CedarRequestContext exportedAdministrator(List<Path> userArchives) {
    String adminApiKey = cedarConfig.getAdminUserConfig().getApiKey();
    List<CedarUser> administrators = new ArrayList<>();
    userArchives.forEach(p -> {
      try {
        JsonNode content = getArchivedFile(p, ImportExportConstants.CONTENT_SUFFIX);
        if (content == null || !content.isObject()) {
          return;
        }
        CedarUser user = JsonMapper.TOLERANT_MAPPER.treeToValue(content, CedarUser.class);
        if (user != null && user.getApiKeys() != null
            && user.getApiKeys().stream().anyMatch(key -> adminApiKey.equals(key.getKey()))) {
          administrators.add(user);
        }
      } catch (JsonProcessingException e) {
        throw new IllegalStateException("Unreadable user in " + p, e);
      }
    });
    if (administrators.isEmpty()) {
      return null;
    }
    try {
      return CedarRequestContextFactory.fromUser(administrators.get(0));
    } catch (CedarAccessException e) {
      throw new IllegalStateException("The exported administrator cannot act", e);
    }
  }

  private void importGroup(Path p) {
    System.out.println("Import group:" + p);
    neo4jGraphSession.createGroup(getArchivedFile(p, ImportExportConstants.NODE_SUFFIX));
  }

  private void importResource(Path p, Path original) {
    System.out.println("Import artifact:" + p);
    JsonNode node = withPlainReferences(getArchivedFile(p, ImportExportConstants.NODE_SUFFIX));
    FileSystemResource fsNode = importNodeIntoNeo(p, node);
    if (fsNode.getType() != CedarResourceType.FOLDER) {
      JsonNode content = getArchivedFile(p, ImportExportConstants.CONTENT_SUFFIX);
      importResourceIntoMongo(original, content, fsNode.getType());
    }
  }

  /**
   * The export writes a node's references to other artifacts as {"id": ...} objects, and the graph stores each as the
   * identifier itself. Passed on unchanged, an instance's template would be stored as the object's JSON text and a
   * schema artifact's previous version would be lost.
   */
  static JsonNode withPlainReferences(JsonNode node) {
    if (!(node instanceof ObjectNode object)) {
      return node;
    }
    ObjectNode plain = object.deepCopy();
    for (NodeProperty property : List.of(NodeProperty.IS_BASED_ON, NodeProperty.DERIVED_FROM,
        NodeProperty.PREVIOUS_VERSION)) {
      JsonNode reference = plain.get(property.getValue());
      if (reference != null && reference.isObject()) {
        plain.set(property.getValue(), reference.get("id"));
      }
    }
    return plain;
  }

  private void importIncomingArcs(Path p) {
    createArcs(getArchivedFile(p, ImportExportConstants.INCOMING_SUFFIX));
  }

  private FileSystemResource importNodeIntoNeo(Path p, JsonNode node) {
    System.out.println("Import resource    :" + p);
    //Import artifact into Neo
    return neo4jGraphSession.createFilesystemResource(node);
  }

  private void importResourceIntoMongo(Path p, JsonNode content, CedarResourceType type) {
    try {
      System.out.println("Import " + type + ":" + p);
      if (type == CedarResourceType.FIELD) {
        stores.fields().createTemplateField(content);
      } else if (type == CedarResourceType.ELEMENT) {
        stores.elements().createTemplateElement(content);
      } else if (type == CedarResourceType.TEMPLATE) {
        stores.templates().createTemplate(content);
      } else if (type == CedarResourceType.INSTANCE) {
        stores.instances().createTemplateInstance(content);
      } else if (type == CedarResourceType.VALUE_CONSTRAINT) {
        stores.valueConstraints().createValueConstraintWithRevision(content);
      } else {
        out.error("Unknown artifact type " + type + " in " + p);
        documentsNotWritten.add(p.toString());
      }
    } catch (IOException | RuntimeException e) {
      out.error("Could not write the document in " + p, e);
      documentsNotWritten.add(p.toString());
    }
  }

  private void createArcs(JsonNode incomingArcs) {
    if (incomingArcs == null || !incomingArcs.isArray()) {
      return;
    }
    for (final JsonNode arc : incomingArcs) {
      String sourceId = arc.get("sourceId").textValue();
      String targetId = arc.get("targetId").textValue();
      String label = arc.get("label").textValue();
      RelationLabel relationLabel = RelationLabel.forValue(label);
      // The category restore writes every arc that starts or ends at a category, using its original identifier.
      // An export without categories records assignments to categories it does not hold, which cannot be restored.
      if (relationLabel == RelationLabel.CONTAINSARTIFACT
          || categoryIds.contains(sourceId) || categoryIds.contains(targetId)) {
        continue;
      }
      if (relationLabel != null) {
        neo4jGraphSession.createArc(CedarUntypedResourceId.build(sourceId), relationLabel, CedarUntypedResourceId.build(targetId));
      }
    }
  }

}
