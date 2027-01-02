package org.metadatacenter.admin.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.metadatacenter.admin.SchemaContexts;
import org.metadatacenter.admin.task.importexport.ImpexArtifactStores;
import org.metadatacenter.admin.task.importexport.ImportExportConstants;
import org.metadatacenter.admin.util.AdminOutput;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarTemplateInstanceId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateInstanceServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.server.neo4j.Neo4jConfig;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.util.Neo4JUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * impex-importAll replaces an installation's graph and artifact store with an export of another, or of itself. Its
 * one promise is that nothing is lost or altered on the way, so an installation exported, imported and exported
 * again gives the same export: every user, group, folder and artifact, each artifact's document, and every arc.
 * <p>
 * The installation is a freshly seeded graph, with a folder holding a field, an element, a template and an instance of
 * it, and a group, added to it.
 */
@Tag("integration")
@ExtendWith(FreshStores.class)
class ImpexRoundTripTest {

  private static CedarConfig cedarConfig;
  private static TemplateServiceMongoDB templates;
  private static TemplateFieldServiceMongoDB fields;
  private static TemplateElementServiceMongoDB elements;
  private static TemplateInstanceServiceMongoDB instances;
  private static ValueConstraintServiceMongoDB valueConstraints;

  @BeforeAll
  static void startTheStores() throws Exception {
    // FreshStores has emptied the graph and the artifact store and seeded the graph again, with the uniqueness rules a
    // provisioned graph carries, so the round trip compares this class's installation and nothing an earlier class left.
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
    CedarDataServices.initializeMongoClientFactoryForDocuments(cedarConfig.getArtifactServerConfig().getMongoConnection());
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    // The fixtures are written through the guarded services impex-importAll restores with, so a bound field is
    // accepted only once the exact published revision it references is stored.
    ImpexArtifactStores stores = ImpexArtifactStores.open(client, cedarConfig.getArtifactServerConfig());
    templates = stores.templates();
    fields = stores.fields();
    elements = stores.elements();
    instances = stores.instances();
    valueConstraints = stores.valueConstraints();
  }

  @Test
  void anExportedInstallationImportsBackAsItWas() throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName("Round Trip");
    folder.setDescription("Exported and imported by ImpexRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String fieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD, "Round Trip Field");
    String elementId = artifact(folders, folderId, new FolderServerElement(), CedarResourceType.ELEMENT,
        "Round Trip Element");
    // The template records an earlier template as its previous version and its source, so that both references make
    // the trip, and the instance records the template it is based on.
    String earlierId = artifact(folders, folderId, new FolderServerTemplate(), CedarResourceType.TEMPLATE,
        "Round Trip Template, Earlier");
    FolderServerTemplate template = new FolderServerTemplate();
    template.setPreviousVersion(CedarUntypedSchemaArtifactId.build(earlierId));
    template.setDerivedFrom(CedarUntypedArtifactId.build(earlierId));
    String templateId = artifact(folders, folderId, template, CedarResourceType.TEMPLATE, "Round Trip Template");
    String instanceId = instance(folders, folderId, templateId, "Round Trip Instance");
    String valueConstraintId = artifact(folders, folderId, new FolderServerValueConstraint(),
        CedarResourceType.VALUE_CONSTRAINT, "Round Trip Value Constraint", "1.2.2", "bibo:published", true, false, true);
    FolderServerValueConstraint successorVc = new FolderServerValueConstraint();
    successorVc.setPreviousVersion(CedarUntypedSchemaArtifactId.build(valueConstraintId));
    String successorVcId = artifact(folders, folderId, successorVc,
        CedarResourceType.VALUE_CONSTRAINT, "Round Trip Value Constraint Draft", "1.3.0", "bibo:draft", true, true, false);
    String boundFieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD,
        "Round Trip Bound Field");
    // A predecessor is stored before its successor, and a revision before the field that references it.
    valueConstraints.createValueConstraintWithRevision(
        valueConstraintDocument(valueConstraintId, "Round Trip Value Constraint", "1.2.2", "bibo:published", null));
    valueConstraints.createValueConstraintWithRevision(
        valueConstraintDocument(successorVcId, "Round Trip Value Constraint Draft", "1.3.0", "bibo:draft", valueConstraintId));
    // Legacy value sets have no standalone reference or version pin. Restore must leave them that way.
    ObjectNode legacy = document(fieldId, "Round Trip Field");
    legacy.put("@type", CedarResourceType.AtType.FIELD);
    legacy.put("schema:schemaVersion", "1.6.0");
    legacy.putObject("_ui").put("inputType", "textfield");
    legacy.putObject("properties").putObject("@id").put("type", "string");
    legacy.putObject("_valueConstraints").putArray("valueSets").addObject()
        .put("vsCollection", "CADSR-VS").put("uri", "https://cadsr.example.org/vs/1")
        .put("name", "Example Value Set").put("numTerms", 2);
    fields.createTemplateField(legacy.deepCopy());
    fields.createTemplateField(boundTextFieldDocument(boundFieldId, "Round Trip Bound Field", valueConstraintId, "1.2.2"));
    elements.createTemplateElement(document(elementId, "Round Trip Element"));
    templates.createTemplate(document(earlierId, "Round Trip Template, Earlier"));
    ObjectNode schema = document(templateId, "Round Trip Template");
    schema.putObject("properties").set("Indicator", legacy.deepCopy());
    templates.createTemplate(schema);
    ObjectNode answer = document(instanceId, "Round Trip Instance");
    answer.put("schema:isBasedOn", templateId);
    answer.putObject("Indicator").put("@id", "https://cadsr.example.org/term/1").put("rdfs:label", "Yes");
    instances.createTemplateInstance(answer.deepCopy());

    var vc = CedarValueConstraintId.build(valueConstraintId);
    var owner = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1);
    var user2 = TestAuthUtil.getTestUser2(cedarConfig);
    var viewer = CedarDataServices.getInstance().getResourcePermissionServiceSession(
        CedarRequestContextFactory.fromUser(user2));
    var acl = new ResourcePermissionsRequest();
    acl.setOwner(new ResourcePermissionUser(TestAuthUtil.getTestUser1(cedarConfig).getId()));
    acl.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), ResourceRole.VIEWER));
    assertFalse(owner.updateResourcePermissions(vc, acl).isError());
    assertEquals(ResourceRole.VIEWER, viewer.getResourceAuthority(vc).role());
    var exportedCounts = documentCounts();
    CedarDataServices.getInstance().getGroupServiceSession(user1).createGroup("Round Trippers", "A group to keep");

    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    Map<String, CedarResourceType> exported = Map.of(fieldId, CedarResourceType.FIELD, boundFieldId, CedarResourceType.FIELD,
        elementId, CedarResourceType.ELEMENT, templateId, CedarResourceType.TEMPLATE, instanceId, CedarResourceType.INSTANCE,
        valueConstraintId, CedarResourceType.VALUE_CONSTRAINT, successorVcId, CedarResourceType.VALUE_CONSTRAINT);
    exported.forEach((id, type) -> archiveOf(importDir.resolve("resources"), cedarConfig.getLinkedDataUtil().getUUID(id, type)));

    // The installation changes between the export and the import, so an import that restores nothing, or that keeps
    // what the export does not hold, leaves a difference: the template loses its node and document, and a folder and
    // an instance document the export never saw are added.
    acl.getUserPermissions().clear();
    assertFalse(owner.updateResourcePermissions(vc, acl).isError());
    assertNull(viewer.getResourceAuthority(vc).role());
    // Remove the dependent answer first. Restore must bring back both its node and coded value.
    assertTrue(folders.deleteResourceById(CedarTemplateInstanceId.build(instanceId)));
    instances.deleteTemplateInstance(instanceId);
    assertTrue(folders.deleteResourceById(CedarTemplateId.build(templateId)), "the template's node is deleted");
    templates.deleteTemplate(templateId);
    FolderServerFolder stray = new FolderServerFolder();
    stray.setName("Stray");
    stray.setDescription("Added after the export by ImpexRoundTripTest");
    CedarFolderId strayFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(stray, folders.findHomeFolderOf().getResourceId(), strayFolderId);
    String strayInstanceId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    instances.createTemplateInstance(document(strayInstanceId, "Stray Instance"));
    String strayValueConstraintId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    valueConstraints.createValueConstraintWithRevision(
        valueConstraintDocument(strayValueConstraintId, "Stray Value Constraint"));

    // Remove only the predecessor index in this disposable embedded store. The refused import
    // must leave even the stray folder and document intact. Then restore the index and try again.
    var config = cedarConfig.getArtifactServerConfig();
    var definitions = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(config.getDatabaseName()).getCollection(config.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT));
    org.bson.Document predecessor = new org.bson.Document("pav:previousVersion", 1);
    definitions.dropIndex(predecessor);
    try {
      Console.Run<Integer> refused = restore();
      assertEquals(-1, refused.result(), refused.printed());
      assertTrue(refused.printed().contains("successor index is unavailable"), refused.printed());
      assertNotNull(folders.findFolderById(strayFolderId));
      assertNotNull(valueConstraints.findValueConstraint(strayValueConstraintId));
    } finally {
      definitions.createIndex(predecessor, new com.mongodb.client.model.IndexOptions().unique(true)
          .partialFilterExpression(new org.bson.Document("pav:previousVersion", new org.bson.Document("$type", "string"))));
    }
    Console.Run<Integer> imported = restore();
    assertEquals(0, imported.result(), imported.printed());
    assertTrue(imported.printed().contains("Restored ") && imported.printed().contains("bound fields verified"),
        imported.printed());
    assertTrue(imported.printed().contains("Not restored by impex-importAll:"), imported.printed());
    assertEquals(exportedCounts, documentCounts(), "every collection returns to its exported size");
    assertEquals(ResourceRole.VIEWER, viewer.getResourceAuthority(vc).role());
    var materialized = owner.getResourceMaterializedPermission(vc);
    assertNotNull(materialized);
    assertEquals(ResourceRole.VIEWER, materialized.getUserRoles().get(user2.getId()));
    assertNull(viewer.getResourceAuthority(CedarValueConstraintId.build(successorVcId)).role());
    JsonNode restoredLegacy = fields.findTemplateField(fieldId);
    assertEquals(legacy.get("_valueConstraints"), restoredLegacy.get("_valueConstraints"));
    assertNull(restoredLegacy.get("_valueConstraintRef"));
    assertNotNull(folders.findArtifactById(CedarTemplateInstanceId.build(instanceId)));
    assertEquals(answer.get("Indicator"), instances.findTemplateInstance(instanceId).get("Indicator"));
    assertNotNull(templates.findTemplate(templateId), "the import restores the template's document");
    assertNotNull(folders.findArtifactById(CedarTemplateId.build(templateId)), "the import restores the template's node");
    assertNotNull(valueConstraints.findValueConstraint(valueConstraintId),
        "the import restores the value constraint's document");
    assertNotNull(valueConstraints.findValueConstraint(successorVcId),
        "the import restores the successor value constraint's document");
    assertNotNull(folders.findArtifactById(CedarValueConstraintId.build(valueConstraintId)),
        "the import restores the value constraint's node");
    JsonNode restoredBoundField = fields.findTemplateField(boundFieldId);
    assertNotNull(restoredBoundField, "the import restores the bound field's document");
    assertEquals(valueConstraintId, restoredBoundField.path("_valueConstraintRef").path("id").asText());
    assertEquals("1.2.2", restoredBoundField.path("_valueConstraintRef").path("version").asText());
    assertEquals("^SP-[A-Z0-9]+$", restoredBoundField.path("_valueConstraints").path("regex").asText());
    assertNull(folders.findFolderById(strayFolderId), "the import removes a folder the export does not hold");
    assertNull(instances.findTemplateInstance(strayInstanceId),
        "the import removes an instance document the export does not hold");
    assertNull(valueConstraints.findValueConstraint(strayValueConstraintId),
        "the import removes a value constraint document the export does not hold");

    export();
    Map<String, Map<String, JsonNode>> before = read(importDir);
    Map<String, Map<String, JsonNode>> after = read(exportDir);
    assertTrue(before.keySet().stream().anyMatch(path -> path.startsWith("groups/")), "the export holds groups");
    assertEquals(before.keySet(), after.keySet(), "the second export holds the same archives");
    List<String> differences = new ArrayList<>();
    for (String archive : before.keySet()) {
      if (!before.get(archive).equals(after.get(archive))) {
        differences.add(archive + "\n  before: " + before.get(archive) + "\n  after:  " + after.get(archive));
      }
    }
    assertEquals(List.of(), differences, "every archive should come back as it was");

    // The export leaves a folder's parent to its CONTAINS arc, and the import records it on the folder again.
    Neo4jConfig neo4j = Neo4jConfig.fromCedarConfig(cedarConfig);
    try (Driver driver = GraphDatabase.driver(neo4j.getUri(), AuthTokens.basic(neo4j.getUserName(), neo4j.getUserPassword()));
         Session session = driver.session()) {
      String id = Neo4JUtil.escapePropertyName(NodeProperty.ID.getValue());
      String parent = Neo4JUtil.escapePropertyName(NodeProperty.PARENT_FOLDER_ID.getValue());
      var counts = session.run("MATCH (p)-[:CONTAINS]->(f) WHERE f." + parent + " IS NOT NULL OR f.resourceType = 'folder' "
          + "RETURN count(f) AS folders, sum(CASE WHEN f." + parent + " = p." + id + " THEN 1 ELSE 0 END) AS recorded").single();
      assertTrue(counts.get("folders").asLong() > 0);
      assertEquals(counts.get("folders").asLong(), counts.get("recorded").asLong(),
          "every contained folder records its parent");
    }
  }

  /** The import acts as the export's administrator, so an export without one is refused before anything is wiped. */
  @Test
  void anExportWithoutTheAdministratorIsRefusedBeforeAnythingChanges() throws Exception {
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    Files.createDirectories(importDir.resolve("users"));

    Console.Run<Integer> refused = Console.run(() -> {
      ImpexImportAll task = new ImpexImportAll();
      task.setArguments(new String[]{"impex-importAll"});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });

    assertEquals(-1, refused.result());
    assertTrue(refused.printed().contains("holds no user with the configured administrator's API key"), refused.printed());
    assertTrue(CedarDataServices.getInstance().getNeoUserService()
        .findUser(TestAuthUtil.getTestUser1(cedarConfig).getResourceId()) != null, "the graph is untouched");
  }

  /**
   * The import empties both stores before it reads an artifact's archive, so an export holding an artifact without
   * its document is refused before anything is wiped, and the refusal names the archive.
   */
  @Test
  void anExportWithAnArtifactWithoutItsDocumentIsRefusedBeforeAnythingChanges() throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName("Refused Import");
    folder.setDescription("Exported by ImpexRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String templateId = artifact(folders, folderId, new FolderServerTemplate(), CedarResourceType.TEMPLATE,
        "Refused Template");
    templates.createTemplate(document(templateId, "Refused Template"));

    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    Path archive = archiveOf(importDir.resolve("resources"),
        cedarConfig.getLinkedDataUtil().getUUID(templateId, CedarResourceType.TEMPLATE));
    replaceTheDocumentWithNull(archive);

    Console.Run<Integer> refused = Console.run(() -> {
      ImpexImportAll task = new ImpexImportAll();
      task.setArguments(new String[]{"impex-importAll"});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });

    assertEquals(-1, refused.result(), refused.printed());
    assertTrue(refused.printed().contains(archive + ": it holds no document for its template"), refused.printed());
    assertTrue(refused.printed().contains("1 resource archive cannot be imported. Nothing was changed."),
        refused.printed());
    assertTrue(templates.findTemplate(templateId) != null, "the artifact store is untouched");
    assertTrue(CedarDataServices.getInstance().getNeoUserService()
        .findUser(TestAuthUtil.getTestUser1(cedarConfig).getResourceId()) != null, "the graph is untouched");
  }

  /**
   * A document the artifact store refuses fails the import, which names its archive. Here two archives hold one
   * document, as two artifacts would that shared one: the store keeps the first and refuses the second.
   */
  @Test
  void aDocumentTheStoreRefusesFailsTheImport() throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName("Twice Imported");
    folder.setDescription("Exported by ImpexRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String fieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD, "Shared Field");
    fields.createTemplateField(document(fieldId, "Shared Field"));

    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    Path archive = archiveOf(importDir.resolve("resources"),
        cedarConfig.getLinkedDataUtil().getUUID(fieldId, CedarResourceType.FIELD));
    String twinId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    Path twin = archive.resolveSibling(cedarConfig.getLinkedDataUtil().getUUID(twinId, CedarResourceType.FIELD) + ".zip");
    Map<String, byte[]> parts = new TreeMap<>();
    try (ZipFile file = new ZipFile(archive.toFile())) {
      for (var entry : Collections.list(file.entries())) {
        byte[] part = file.getInputStream(entry).readAllBytes();
        // The node and its arcs name the twin; the document still names the field.
        if (!entry.getName().equals(ImportExportConstants.CONTENT_SUFFIX)) {
          part = new String(part, StandardCharsets.UTF_8).replace(fieldId, twinId).getBytes(StandardCharsets.UTF_8);
        }
        parts.put(entry.getName(), part);
      }
    }
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(twin))) {
      for (Map.Entry<String, byte[]> part : parts.entrySet()) {
        zip.putNextEntry(new ZipEntry(part.getKey()));
        zip.write(part.getValue());
        zip.closeEntry();
      }
    }

    try {
      Console.Run<Integer> imported = Console.run(() -> {
        ImpexImportAll task = new ImpexImportAll();
        task.setArguments(new String[]{"impex-importAll"});
        task.injectConfig(cedarConfig);
        task.setOutput(new AdminOutput());
        task.init();
        return task.execute();
      }, AbstractCedarAdminTask.CONFIRM);

      assertEquals(-1, imported.result(), imported.printed());
      assertTrue(imported.printed().contains("1 document was not written to the artifact store"), imported.printed());
      assertTrue(imported.printed().contains(archive.toString()) || imported.printed().contains(twin.toString()),
          imported.printed());
    } finally {
      // One of the two nodes is left without a document, which the other tests' exports would refuse.
      Neo4jConfig neo4j = Neo4jConfig.fromCedarConfig(cedarConfig);
      try (Driver driver = GraphDatabase.driver(neo4j.getUri(), AuthTokens.basic(neo4j.getUserName(), neo4j.getUserPassword()));
           Session session = driver.session()) {
        session.run("MATCH (n) WHERE n." + Neo4JUtil.escapePropertyName(NodeProperty.ID.getValue()) + " IN $ids DETACH DELETE n",
            Map.of("ids", List.of(fieldId, twinId))).consume();
      }
      if (fields.findTemplateField(fieldId) != null) {
        fields.deleteTemplateField(fieldId);
      }
    }
  }

  /**
   * A bound field whose referenced value constraint is missing from the export is refused before anything is wiped.
   */
  @Test
  void aBoundFieldWithAMissingValueConstraintDependencyIsRefusedBeforeAnythingChanges() throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName("Missing Dependency Import");
    folder.setDescription("Exported by ImpexRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String vcId = artifact(folders, folderId, new FolderServerValueConstraint(),
        CedarResourceType.VALUE_CONSTRAINT, "Missing Dependency VC", "1.0.0", "bibo:published", true, false, true);
    String boundFieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD,
        "Bound Field Missing Dependency");
    valueConstraints.createValueConstraintWithRevision(
        valueConstraintDocument(vcId, "Missing Dependency VC", "1.0.0", "bibo:published", null));
    fields.createTemplateField(boundTextFieldDocument(boundFieldId, "Bound Field Missing Dependency", vcId, "1.0.0"));

    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    Path vcArchive = archiveOf(importDir.resolve("resources"),
        cedarConfig.getLinkedDataUtil().getUUID(vcId, CedarResourceType.VALUE_CONSTRAINT));
    Files.delete(vcArchive);

    Console.Run<Integer> refused = Console.run(() -> {
      ImpexImportAll task = new ImpexImportAll();
      task.setArguments(new String[]{"impex-importAll"});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });

    assertEquals(-1, refused.result(), refused.printed());
    assertTrue(refused.printed().contains("missing value constraint"), refused.printed());
    assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
    assertNotNull(valueConstraints.findValueConstraint(vcId), "the artifact store is untouched");
    assertNotNull(fields.findTemplateField(boundFieldId), "the bound field is untouched");
  }

  /**
   * A bound field whose stored effective rules do not match the referenced value constraint is refused before
   * anything is wiped, rather than silently dropping or altering the binding.
   */
  @Test
  void aBoundFieldWithTamperedEffectiveRulesIsRefusedBeforeAnythingChanges() throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName("Tampered Snapshot Import");
    folder.setDescription("Exported by ImpexRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String vcId = artifact(folders, folderId, new FolderServerValueConstraint(),
        CedarResourceType.VALUE_CONSTRAINT, "Tampered Snapshot VC", "1.0.0", "bibo:published", true, false, true);
    String boundFieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD,
        "Tampered Bound Field");
    valueConstraints.createValueConstraintWithRevision(
        valueConstraintDocument(vcId, "Tampered Snapshot VC", "1.0.0", "bibo:published", null));
    fields.createTemplateField(boundTextFieldDocument(boundFieldId, "Tampered Bound Field", vcId, "1.0.0"));

    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    Path fieldArchive = archiveOf(importDir.resolve("resources"),
        cedarConfig.getLinkedDataUtil().getUUID(boundFieldId, CedarResourceType.FIELD));
    replaceContent(fieldArchive, content -> ((ObjectNode) content.get("_valueConstraints")).put("minLength", 1));

    Console.Run<Integer> refused = Console.run(() -> {
      ImpexImportAll task = new ImpexImportAll();
      task.setArguments(new String[]{"impex-importAll"});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    });

    assertEquals(-1, refused.result(), refused.printed());
    assertTrue(refused.printed().contains("bound text field effective rules"), refused.printed());
    assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
    assertNotNull(fields.findTemplateField(boundFieldId), "the artifact store is untouched");
  }

  private static Console.Run<Integer> restore() throws Exception {
    return Console.run(() -> {
      ImpexImportAll task = new ImpexImportAll();
      task.setArguments(new String[]{"impex-importAll"});
      task.injectConfig(cedarConfig);
      task.setOutput(new AdminOutput());
      task.init();
      return task.execute();
    }, AbstractCedarAdminTask.CONFIRM);
  }

  private static Map<CedarResourceType, Long> documentCounts() {
    var config = cedarConfig.getArtifactServerConfig();
    var db = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(config.getDatabaseName());
    Map<CedarResourceType, Long> counts = new java.util.EnumMap<>(CedarResourceType.class);
    for (var type : List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT, CedarResourceType.TEMPLATE,
        CedarResourceType.INSTANCE, CedarResourceType.VALUE_CONSTRAINT)) {
      counts.put(type, db.getCollection(config.getMongoCollectionName(type)).countDocuments());
    }
    return counts;
  }

  private static void export() throws Exception {
    FileUtils.deleteDirectory(Path.of(cedarConfig.getImportExportConfig().getExportDir()).toFile());
    ImpexExportAll export = new ImpexExportAll();
    export.setArguments(new String[]{"impex-exportAll"});
    export.injectConfig(cedarConfig);
    export.setOutput(new AdminOutput());
    export.init();
    assertEquals(0, (int) Console.run(export::execute).result());
  }

  /** Compare all archive parts by their actual identities, including category provenance. */
  static Map<String, Map<String, JsonNode>> read(Path dir) throws Exception {
    Map<String, Map<String, JsonNode>> archives = new TreeMap<>();
    List<Path> zips;
    try (Stream<Path> files = Files.walk(dir)) {
      zips = files.filter(f -> f.toString().endsWith(".zip")).toList();
    }
    for (Path zip : zips) {
      Map<String, JsonNode> parts = new TreeMap<>();
      try (ZipFile file = new ZipFile(zip.toFile())) {
        for (var entry : Collections.list(file.entries())) {
          JsonNode part = JsonMapper.STRICT_MAPPER.readTree(file.getInputStream(entry));
          if (entry.getName().equals(ImportExportConstants.INCOMING_SUFFIX)) {
            Set<JsonNode> arcs = new HashSet<>();
            part.forEach(arcs::add);
            part = JsonMapper.STRICT_MAPPER.valueToTree(arcs.stream().map(JsonNode::toString).sorted().toList());
          }
          parts.put(entry.getName(), part);
        }
      }
      archives.put(dir.relativize(zip).toString(), parts);
    }
    return archives;
  }

  private static Path archiveOf(Path dir, String uuid) {
    try (Stream<Path> files = Files.walk(dir)) {
      return files.filter(f -> f.getFileName().toString().equals(uuid + ".zip")).findFirst()
          .orElseThrow(() -> new AssertionError("no archive for " + uuid));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /** Rewrites an archive with JSON null as its document, as the export writes an artifact the store has no document for. */
  private static void replaceTheDocumentWithNull(Path archive) throws Exception {
    Map<String, byte[]> parts = new TreeMap<>();
    try (ZipFile file = new ZipFile(archive.toFile())) {
      for (var entry : Collections.list(file.entries())) {
        parts.put(entry.getName(), file.getInputStream(entry).readAllBytes());
      }
    }
    parts.put(ImportExportConstants.CONTENT_SUFFIX, "null".getBytes(StandardCharsets.UTF_8));
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      for (Map.Entry<String, byte[]> part : parts.entrySet()) {
        zip.putNextEntry(new ZipEntry(part.getKey()));
        zip.write(part.getValue());
        zip.closeEntry();
      }
    }
  }

  private static void replaceContent(Path archive, java.util.function.Consumer<ObjectNode> mutator) throws Exception {
    Map<String, byte[]> parts = new TreeMap<>();
    try (ZipFile file = new ZipFile(archive.toFile())) {
      for (var entry : Collections.list(file.entries())) {
        parts.put(entry.getName(), file.getInputStream(entry).readAllBytes());
      }
    }
    ObjectNode content = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(parts.get(ImportExportConstants.CONTENT_SUFFIX));
    mutator.accept(content);
    parts.put(ImportExportConstants.CONTENT_SUFFIX,
        JsonMapper.STRICT_MAPPER.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      for (Map.Entry<String, byte[]> part : parts.entrySet()) {
        zip.putNextEntry(new ZipEntry(part.getKey()));
        zip.write(part.getValue());
        zip.closeEntry();
      }
    }
  }

  private static String artifact(FolderServiceSession folders, CedarFolderId parent, FolderServerSchemaArtifact artifact,
                                 CedarResourceType type, String name) {
    return artifact(folders, parent, artifact, type, name, "1.0.0", "bibo:draft", true, true, false);
  }

  private static String artifact(FolderServiceSession folders, CedarFolderId parent, FolderServerSchemaArtifact artifact,
                                 CedarResourceType type, String name, String version, String status,
                                 boolean latest, boolean latestDraft, boolean latestPublished) {
    artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type));
    artifact.setName(name);
    artifact.setDescription("Exported and imported by ImpexRoundTripTest");
    artifact.setVersion(version);
    artifact.setPublicationStatus(status);
    artifact.setLatestVersion(latest);
    artifact.setLatestDraftVersion(latestDraft);
    artifact.setLatestPublishedVersion(latestPublished);
    FolderServerArtifact created = folders.createResourceAsChildOfId(artifact, parent);
    return created.getId();
  }

  private static String instance(FolderServiceSession folders, CedarFolderId parent, String templateId, String name) {
    FolderServerInstance instance = new FolderServerInstance();
    instance.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE));
    instance.setName(name);
    instance.setDescription("Exported and imported by ImpexRoundTripTest");
    instance.setIsBasedOn(CedarTemplateId.build(templateId));
    return folders.createResourceAsChildOfId(instance, parent).getId();
  }

  private static ObjectNode document(String id, String name) {
    ObjectNode document = JsonMapper.STRICT_MAPPER.createObjectNode();
    document.put("@id", id);
    document.put("schema:name", name);
    return document;
  }

  private static JsonNode valueConstraintDocument(String id, String name) {
    return valueConstraintDocument(id, name, "1.0.0", "bibo:draft", null);
  }

  private static JsonNode valueConstraintDocument(String id, String name, String version, String status,
                                                  String previousVersion) {
    ObjectNode document = JsonMapper.STRICT_MAPPER.createObjectNode();
    document.put("@id", id);
    document.put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    document.set("@context", SchemaContexts.field());
    document.put("schema:name", name);
    document.put("schema:schemaVersion", "1.7.0");
    document.put("pav:version", version);
    document.put("bibo:status", status);
    if (previousVersion != null) {
      document.put("pav:previousVersion", previousVersion);
    }
    ObjectNode constraints = document.putObject("_valueConstraints");
    constraints.put("datatype", "xsd:string");
    constraints.put("minLength", 6);
    constraints.put("maxLength", 16);
    constraints.put("regex", "^SP-[A-Z0-9]+$");
    return document;
  }

  private static JsonNode boundTextFieldDocument(String id, String name, String vcId, String vcVersion) {
    ObjectNode field = JsonMapper.STRICT_MAPPER.createObjectNode();
    field.put("@id", id);
    field.put("@type", CedarResourceType.AtType.FIELD);
    field.put("schema:name", name);
    field.put("schema:schemaVersion", "1.7.0");
    field.put("$schema", "http://json-schema.org/draft-04/schema#");
    field.put("title", "Question");
    field.put("schema:description", "An independently named question");
    field.set("@context", SchemaContexts.field());
    field.putObject("_ui").put("inputType", "textfield");
    field.putObject("properties").putObject("@value").put("type", "string");
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", vcVersion);
    ObjectNode constraints = field.putObject("_valueConstraints");
    constraints.put("requiredValue", false);
    constraints.put("minLength", 6);
    constraints.put("maxLength", 16);
    constraints.put("regex", "^SP-[A-Z0-9]+$");
    return field;
  }
}
