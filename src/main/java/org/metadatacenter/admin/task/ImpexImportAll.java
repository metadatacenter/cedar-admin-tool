package org.metadatacenter.admin.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import org.apache.commons.io.filefilter.DirectoryFileFilter;
import org.apache.commons.io.filefilter.FileFileFilter;
import org.bson.BsonDocument;
import org.bson.Document;
import org.metadatacenter.admin.task.importexport.ImpexArtifactStores;
import org.metadatacenter.admin.task.importexport.ImportExportConstants;
import org.metadatacenter.admin.task.importexport.ValueConstraintImportValidator;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.util.dw.ArtifactIdIndexProbe;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.exception.security.CedarAccessException;
import org.metadatacenter.id.CedarUntypedResourceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.AdminServiceSession;
import org.metadatacenter.server.GraphServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;

import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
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

  public ImpexImportAll() {
    description.add("Imports users, groups, folders and resources from a directory structure");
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
    Path importPath = Paths.get(importDir);
    Path userImportPath = importPath.resolve("users");
    Path groupImportPath = importPath.resolve("groups");
    Path resourceImportPath = importPath.resolve("resources");

    // The import acts throughout as the export's administrator, recognized by the configured API key, so it needs an
    // administrator neither in the graph it replaces nor in the one it builds.
    CedarRequestContext administrator;
    try {
      administrator = exportedAdministrator(userImportPath);
    } catch (IllegalStateException e) {
      out.error(e.getMessage() + ". Nothing was changed.");
      return -1;
    }
    if (administrator == null) {
      out.error("The import holds no user with the configured administrator's API key. Nothing was changed.");
      return -1;
    }

    // The import empties both stores before it reads an artifact's archive, so every archive, standalone
    // value constraint, predecessor chain, bound-field reference and effective rule snapshot is validated first.
    List<Path> userArchives = collectArchives(userImportPath);
    List<Path> groupArchives = collectArchives(groupImportPath);
    List<Path> resourceArchives = collectArchives(resourceImportPath);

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
    if (!auxiliaryErrors.isEmpty() || !validation.isValid()) {
      auxiliaryErrors.forEach(out::error);
      validation.errors().forEach(out::error);
      int resourceErrorCount = validation.errors().size();
      if (resourceErrorCount > 0) {
        out.error((resourceErrorCount == 1 ? "1 resource archive cannot" : resourceErrorCount + " resource archives cannot")
            + " be imported. Nothing was changed.");
      } else {
        out.error((auxiliaryErrors.size() == 1 ? "1 user or group archive cannot"
            : auxiliaryErrors.size() + " user or group archives cannot") + " be imported. Nothing was changed.");
      }
      return -1;
    }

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

    out.info("Importing users");
    processFolder(userImportPath, this::importUser);

    out.info("Importing groups");
    processFolder(groupImportPath, this::importGroup);

    // The guarded stores accept a bound field, element or template only once the exact revision it references is
    // stored, so the resources are written in the validated order: value constraints, each after its
    // predecessor, before the schema artifacts that reference them.
    out.info("Importing resources");
    validation.restoreOrder().forEach(this::importResource);

    // An arc joins two nodes, either of which an archive read later may hold, so the arcs wait for every node.
    out.info("Importing arcs");
    processFolder(userImportPath, this::importIncomingArcs);
    processFolder(groupImportPath, this::importIncomingArcs);
    processFolder(resourceImportPath, this::importIncomingArcs);

    // A folder records its parent's identifier, which the export leaves to the CONTAINS arcs.
    out.info("Recording each folder's parent");
    if (!adminSession.backfillFolderParentIds()) {
      out.error("The folders' parent identifiers could not be recorded.");
      return -1;
    }

    if (!documentsNotWritten.isEmpty()) {
      out.error((documentsNotWritten.size() == 1 ? "1 document was" : documentsNotWritten.size() + " documents were")
          + " not written to the artifact store, so their artifacts cannot be opened: " + documentsNotWritten);
      return -1;
    }
    reportRestoreSummary(userArchives.size(), groupArchives.size(), validation);
    return 0;
  }

  private void reportRestoreSummary(int userCount, int groupCount,
                                    ValueConstraintImportValidator.ValidationResult validation) {
    var counts = validation.resourceCounts();
    out.info("Restored " + userCount + " users, " + groupCount + " groups, "
        + counts.getOrDefault(CedarResourceType.FOLDER, 0) + " folders, "
        + counts.getOrDefault(CedarResourceType.FIELD, 0) + " fields, "
        + counts.getOrDefault(CedarResourceType.ELEMENT, 0) + " elements, "
        + counts.getOrDefault(CedarResourceType.TEMPLATE, 0) + " templates, "
        + counts.getOrDefault(CedarResourceType.INSTANCE, 0) + " instances, and "
        + validation.valueConstraintCount() + " value constraints ("
        + validation.boundFieldCount() + " bound fields verified).");
    out.info("Not restored by impex-importAll: categories and category attachments, OpenSearch index "
        + "(run search-regenerateIndex), Keycloak accounts/credentials, MongoDB/Neo4j indexes and constraints "
        + "(run artifactServer-initDB / graphDb-createIndices), and external terminology server releases.");
  }

  private List<Path> collectArchives(Path rootFolder) {
    List<Path> archives = new ArrayList<>();
    processFolder(rootFolder, archives::add);
    return archives;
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


  private void processFolder(Path rootFolder, Consumer<Path> function) {
    File root = rootFolder.toFile();
    File[] files = root.listFiles((FileFilter) FileFileFilter.FILE);
    if (files != null) {
      for (File file : files) {
        function.accept(file.toPath());
      }
    }
    File[] folders = root.listFiles((FileFilter) DirectoryFileFilter.DIRECTORY);
    if (folders != null) {
      for (File dir : folders) {
        processFolder(dir.toPath(), function);
      }
    }
  }

  private JsonNode getArchivedFile(Path p, String zipEntryName) {
    ZipFile zf = null;
    try {
      zf = new ZipFile(p.toFile());
      InputStream in = zf.getInputStream(zf.getEntry(zipEntryName));
      return JsonMapper.STRICT_MAPPER.readTree(in);
    } catch (IOException e) {
      e.printStackTrace();
    } finally {
      if (zf != null) {
        try {
          zf.close();
        } catch (IOException e) {
          e.printStackTrace();
        }
      }
    }
    return null;
  }

  private void importUser(Path p) {
    System.out.println("Import user:" + p);
    neo4jGraphSession.createUser(getArchivedFile(p, ImportExportConstants.NODE_SUFFIX));
  }

  private CedarRequestContext exportedAdministrator(Path userImportPath) {
    String adminApiKey = cedarConfig.getAdminUserConfig().getApiKey();
    List<CedarUser> administrators = new ArrayList<>();
    processFolder(userImportPath, p -> {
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

  private void importResource(Path p) {
    System.out.println("Import artifact:" + p);
    JsonNode node = withPlainReferences(getArchivedFile(p, ImportExportConstants.NODE_SUFFIX));
    FileSystemResource fsNode = importNodeIntoNeo(p, node);
    if (fsNode.getType() != CedarResourceType.FOLDER) {
      JsonNode content = getArchivedFile(p, ImportExportConstants.CONTENT_SUFFIX);
      importResourceIntoMongo(p, content, fsNode.getType());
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
      if (relationLabel != null) {
        neo4jGraphSession.createArc(CedarUntypedResourceId.build(sourceId), relationLabel, CedarUntypedResourceId.build(targetId));
      }
    }
  }

}
