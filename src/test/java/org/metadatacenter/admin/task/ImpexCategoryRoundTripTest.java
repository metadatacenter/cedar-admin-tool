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
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarUntypedResourceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.util.Neo4JUtil;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;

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
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * impex-exportAll writes the category tree, and impex-importAll rebuilds it: each category under its parent with its
 * name, description and identifier, its owner, the roles users and groups hold on it, and the artifacts assigned to
 * it, a value constraint among them.
 * <p>
 * Each test builds a small tree under the root category of a freshly seeded graph: Domains, with Biology and Chemistry
 * below it and Genomics below Biology. Biology is owned by a test user and shared with a group. A template, a published
 * value constraint and a field bound to it are assigned to categories. A damaged category export is refused before
 * either store changes, so each refusal is checked against both stores as they were.
 */
@Tag("integration")
@ExtendWith(FreshStores.class)
class ImpexCategoryRoundTripTest {

  private static CedarConfig cedarConfig;
  private static TemplateServiceMongoDB templates;
  private static TemplateFieldServiceMongoDB fields;
  private static ValueConstraintServiceMongoDB valueConstraints;

  /** The identifiers a test's tree and artifacts were given. */
  private record Fixture(String userId, String groupId, String domains, String biology, String chemistry,
                         String genomics, String templateId, String valueConstraintId, String boundFieldId) {
  }

  @BeforeAll
  static void startTheStores() throws Exception {
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.ADMIN_TOOL));
    CedarDataServices.initializeMongoClientFactoryForDocuments(cedarConfig.getArtifactServerConfig().getMongoConnection());
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    ImpexArtifactStores stores = ImpexArtifactStores.open(client, cedarConfig.getArtifactServerConfig());
    templates = stores.templates();
    fields = stores.fields();
    valueConstraints = stores.valueConstraints();
  }

  @Test
  void theCategoryTreeWithItsOwnersRolesAndAssignmentsImportsBackAsItWas() throws Exception {
    Fixture fixture = fixture("Round Trip");
    CategoryServiceSession categories = categories();
    Path importDir = exportIntoTheImportDirectory();
    JsonNode manifest = JsonMapper.STRICT_MAPPER.readTree(importDir.resolve(ImportExportConstants.MANIFEST_FILE).toFile());
    long exportedCategories = categories.getCategoryCount();
    assertEquals(exportedCategories, manifest.get(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY).asLong());
    assertTrue(manifest.get(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY).asBoolean());

    // The installation changes after the export: a category the export never saw is added, and an assignment and a
    // role the export holds are removed. The import must undo all three.
    FolderServerCategory stray = categories.createCategory(categories.getRootCategory().getResourceId(),
        "Stray Category", "Added after the export", null);
    assertNotNull(stray);
    assertTrue(categories.detachCategoryFromArtifact(CedarCategoryId.build(fixture.chemistry()),
        CedarUntypedArtifactId.build(fixture.templateId())));

    Console.Run<Integer> imported = restore();
    assertEquals(0, imported.result(), imported.printed());
    assertTrue(imported.printed().contains("Restored " + exportedCategories + " categories with "),
        imported.printed());

    // Check the original links as well as the restored hierarchy.
    FolderServerCategory root = categories.getRootCategory();
    assertNotNull(root, "the import restores the root category");
    assertNull(categories.getCategoryByParentAndName(root.getResourceId(), "Stray Category"),
        "the import removes a category the export does not hold");
    assertNotNull(categories.getCategoryById(CedarCategoryId.build(fixture.biology())),
        "the original link resolves after restore");
    FolderServerCategory domains = child(categories, root, "Round Trip Domains");
    FolderServerCategory biology = child(categories, domains, "Biology");
    FolderServerCategory chemistry = child(categories, domains, "Chemistry");
    FolderServerCategory genomics = child(categories, biology, "Genomics");
    assertEquals("Life sciences", biology.getDescription());
    assertEquals("BIO-Round Trip", biology.getIdentifier());
    assertEquals(exportedCategories, categories.getCategoryCount(), "the import restores every exported category");

    assertEquals(1, arcs(fixture.userId(), "OWNSCATEGORY", biology.getId()), "the owner is restored");
    assertEquals(1, arcs(null, "OWNSCATEGORY", biology.getId()), "the category has one owner");
    assertEquals(1, arcs(fixture.groupId(), "CLASSIFIER_ROLE", biology.getId()), "the group's role is restored");
    assertEquals(1, arcs(fixture.groupId(), "VIEWER_ROLE", chemistry.getId()), "the group's role is restored");

    assertEquals(Set.of(genomics.getId(), chemistry.getId()), attached(categories, fixture.templateId()),
        "the template is assigned to its categories again");
    assertEquals(Set.of(biology.getId()), attached(categories, fixture.valueConstraintId()),
        "the value constraint is assigned to its category again");
    assertEquals(Set.of(genomics.getId()), attached(categories, fixture.boundFieldId()),
        "the bound field is assigned to its category again");
    assertNotNull(valueConstraints.findValueConstraint(fixture.valueConstraintId()));
    assertNotNull(fields.findTemplateField(fixture.boundFieldId()));

    // A second export, read with each category identified by its path of names, matches the first.
    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    export();
    Map<String, Map<String, JsonNode>> before = ImpexRoundTripTest.read(importDir);
    Map<String, Map<String, JsonNode>> after = ImpexRoundTripTest.read(exportDir);
    assertTrue(before.keySet().stream().anyMatch(k -> k.startsWith(ImportExportConstants.CATEGORIES_DIR + "/")),
        "the export holds categories");
    assertEquals(before.keySet(), after.keySet(), "the second export holds the same archives");
    List<String> differences = new ArrayList<>();
    for (String archive : before.keySet()) {
      if (!before.get(archive).equals(after.get(archive))) {
        differences.add(archive + "\n  before: " + before.get(archive) + "\n  after:  " + after.get(archive));
      }
    }
    assertEquals(List.of(), differences, "every archive should come back as it was");
  }

  @Test
  void aCategoryWhoseParentIsMissingIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Missing Parent");
    Path importDir = exportIntoTheImportDirectory();
    Files.delete(categoryArchive(importDir, fixture.biology()));
    adjustManifest(importDir, -1);

    assertRefusedWithBothStoresIntact(fixture, "the parent " + fixture.biology() + " of the category "
        + fixture.genomics() + " is not in the export");
  }

  @Test
  void aCycleInTheCategoryTreeIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Cycle");
    Path importDir = exportIntoTheImportDirectory();
    // Domains moves below Genomics, its own grandchild.
    rewrite(categoryArchive(importDir, fixture.domains()), parts -> {
      ((ObjectNode) parts.get(ImportExportConstants.NODE_SUFFIX))
          .put(NodeProperty.Label.PARENT_CATEGORY_ID, fixture.genomics());
      for (JsonNode arc : parts.get(ImportExportConstants.INCOMING_SUFFIX)) {
        if ("CONTAINSCATEGORY".equals(arc.path("label").asText())) {
          ((ObjectNode) arc).put("sourceId", fixture.genomics());
        }
      }
    });

    assertRefusedWithBothStoresIntact(fixture, "cannot be reached from the root category");
  }

  @Test
  void anAssignmentToACategoryMissingFromTheExportIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Missing Target");
    Path importDir = exportIntoTheImportDirectory();
    Files.delete(categoryArchive(importDir, fixture.chemistry()));
    adjustManifest(importDir, -1);

    assertRefusedWithBothStoresIntact(fixture,
        "it is assigned to the category " + fixture.chemistry() + ", which is not in the export");
  }

  @Test
  void aRoleForAGroupMissingFromTheExportIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Missing Group");
    Path importDir = exportIntoTheImportDirectory();
    String stranger = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.GROUP);
    rewrite(categoryArchive(importDir, fixture.biology()), parts -> {
      for (JsonNode arc : parts.get(ImportExportConstants.INCOMING_SUFFIX)) {
        if ("CLASSIFIER_ROLE".equals(arc.path("label").asText())) {
          ((ObjectNode) arc).put("sourceId", stranger);
        }
      }
    });

    assertRefusedWithBothStoresIntact(fixture, "which is no user or group in the export");
  }

  @Test
  void aCorruptCategoryArchiveIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Corrupt");
    Path importDir = exportIntoTheImportDirectory();
    Files.writeString(categoryArchive(importDir, fixture.genomics()), "not a zip archive");

    assertRefusedWithBothStoresIntact(fixture, "cannot be read");
  }

  @Test
  void aMissingManifestCannotDisguiseAnIncompleteCategoryBackup() throws Exception {
    Fixture fixture = fixture("Missing Manifest");
    Path importDir = exportIntoTheImportDirectory();
    Files.delete(importDir.resolve(ImportExportConstants.MANIFEST_FILE));
    assertRefusedWithBothStoresIntact(fixture, "missing manifest for the category archives");
  }

  /** Deleting the category directory does not turn the export into one without categories. */
  @Test
  void anExportWhoseCategoryDirectoryIsMissingIsRefusedBeforeAnythingChanges() throws Exception {
    Fixture fixture = fixture("Missing Directory");
    Path importDir = exportIntoTheImportDirectory();
    FileUtils.deleteDirectory(importDir.resolve(ImportExportConstants.CATEGORIES_DIR).toFile());

    assertRefusedWithBothStoresIntact(fixture, "is missing or not a directory");
  }

  /** An export written before categories were exported has neither a manifest nor a category directory. */
  @Test
  void anExportFromBeforeCategoryBackupStillImports() throws Exception {
    Fixture fixture = fixture("Legacy");
    Path importDir = exportIntoTheImportDirectory();
    FileUtils.deleteDirectory(importDir.resolve(ImportExportConstants.CATEGORIES_DIR).toFile());
    Files.delete(importDir.resolve(ImportExportConstants.MANIFEST_FILE));

    Console.Run<Integer> imported = restore();

    assertEquals(0, imported.result(), imported.printed());
    assertTrue(imported.printed().contains("the export predates category backup"), imported.printed());
    assertTrue(imported.printed().contains("recorded assignments were skipped"), imported.printed());
    assertNotNull(templates.findTemplate(fixture.templateId()), "the artifacts are restored");
    assertEquals(0, categories().getCategoryCount(), "no category is restored from an export without categories");
    // Later tests need a root category to build under, as a server creates it when it starts.
    CedarDataServices.getInstance().getAdminServiceSession(administrator()).ensureGlobalObjectsExists();
  }

  private void assertRefusedWithBothStoresIntact(Fixture fixture, String expected) throws Exception {
    CategoryServiceSession categories = categories();
    long categoryCount = categories.getCategoryCount();

    Console.Run<Integer> refused = restore();

    assertEquals(-1, refused.result(), refused.printed());
    assertTrue(refused.printed().contains(expected), refused.printed());
    assertTrue(refused.printed().contains("Nothing was changed."), refused.printed());
    assertEquals(categoryCount, categories.getCategoryCount(), "the graph's categories are untouched");
    assertNotNull(categories.getCategoryById(CedarCategoryId.build(fixture.biology())),
        "the categories keep their identifiers");
    assertEquals(Set.of(fixture.genomics(), fixture.chemistry()), attached(categories, fixture.templateId()),
        "the assignments are untouched");
    assertNotNull(templates.findTemplate(fixture.templateId()), "the artifact store is untouched");
    assertNotNull(valueConstraints.findValueConstraint(fixture.valueConstraintId()), "the artifact store is untouched");
  }

  /** Builds the test's tree, artifacts, owner and roles; {@code prefix} keeps the tree apart from other tests'. */
  private static Fixture fixture(String prefix) throws Exception {
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1);
    CategoryServiceSession categories = CedarDataServices.getInstance().getCategoryServiceSession(user1);

    FolderServerFolder folder = new FolderServerFolder();
    folder.setName(prefix + " Folder");
    folder.setDescription("Exported by ImpexCategoryRoundTripTest");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId);
    String templateId = artifact(folders, folderId, new FolderServerTemplate(), CedarResourceType.TEMPLATE,
        prefix + " Template", "1.0.0", "bibo:draft", true, true, false);
    String vcId = artifact(folders, folderId, new FolderServerValueConstraint(), CedarResourceType.VALUE_CONSTRAINT,
        prefix + " Value Constraint", "1.0.0", "bibo:published", true, false, true);
    String boundFieldId = artifact(folders, folderId, new FolderServerField(), CedarResourceType.FIELD,
        prefix + " Bound Field", "1.0.0", "bibo:draft", true, true, false);
    templates.createTemplate(document(templateId, prefix + " Template"));
    valueConstraints.createValueConstraintWithRevision(valueConstraintDocument(vcId, prefix + " Value Constraint"));
    fields.createTemplateField(boundTextFieldDocument(boundFieldId, prefix + " Bound Field", vcId));

    FolderServerCategory root = categories.getRootCategory();
    assertNotNull(root, "the seeded graph has a root category");
    FolderServerCategory domains = categories.createCategory(root.getResourceId(), prefix + " Domains",
        "Exported by ImpexCategoryRoundTripTest", null);
    FolderServerCategory biology = categories.createCategory(domains.getResourceId(), "Biology", "Life sciences",
        "BIO-" + prefix);
    FolderServerCategory chemistry = categories.createCategory(domains.getResourceId(), "Chemistry", null, null);
    FolderServerCategory genomics = categories.createCategory(biology.getResourceId(), "Genomics", null, null);

    String groupId = CedarDataServices.getInstance().getGroupServiceSession(user1)
        .createGroup(prefix + " Curators", "Classify into Biology").getId();
    var graph = CedarDataServices.getInstance().getGraphServiceSession(user1);
    assertTrue(graph.createArc(CedarUntypedResourceId.build(groupId), RelationLabel.CLASSIFIER_ROLE,
        biology.getResourceId()));
    assertTrue(graph.createArc(CedarUntypedResourceId.build(groupId), RelationLabel.VIEWER_ROLE,
        chemistry.getResourceId()));

    assertTrue(categories.attachCategoriesToArtifact(List.of(genomics.getResourceId(), chemistry.getResourceId()),
        CedarUntypedArtifactId.build(templateId)));
    assertTrue(categories.attachCategoryToArtifact(biology.getResourceId(), CedarUntypedArtifactId.build(vcId)));
    assertTrue(categories.attachCategoryToArtifact(genomics.getResourceId(), CedarUntypedArtifactId.build(boundFieldId)));

    return new Fixture(TestAuthUtil.getTestUser1(cedarConfig).getId(), groupId, domains.getId(), biology.getId(),
        chemistry.getId(), genomics.getId(), templateId, vcId, boundFieldId);
  }

  private static CedarRequestContext administrator() {
    return CedarRequestContextFactory.fromAdminUser(cedarConfig, CedarDataServices.getInstance().getNeoUserService());
  }

  private static CategoryServiceSession categories() {
    return CedarDataServices.getInstance().getCategoryServiceSession(administrator());
  }

  private static FolderServerCategory child(CategoryServiceSession categories, FolderServerCategory parent,
                                            String name) {
    FolderServerCategory child = categories.getCategoryByParentAndName(parent.getResourceId(), name);
    assertNotNull(child, "the import restores " + name + " under " + parent.getName());
    return child;
  }

  private static Set<String> attached(CategoryServiceSession categories, String artifactId) {
    Set<String> ids = new HashSet<>();
    categories.getAttachedCategoryIds(CedarUntypedArtifactId.build(artifactId)).forEach(c -> ids.add(c.getId()));
    return ids;
  }

  /** The arcs with the label from the source, or from anything when it is {@code null}, to the category. */
  private static long arcs(String sourceId, String label, String categoryId) {
    String id = Neo4JUtil.escapePropertyName(NodeProperty.ID.getValue());
    String source = sourceId == null ? "(s)" : "(s {" + id + ": $source})";
    Map<String, Object> parameters = sourceId == null ? Map.of("category", categoryId)
        : Map.of("category", categoryId, "source", sourceId);
    return GraphCounts.count(cedarConfig, "MATCH " + source + "-[r:" + label + "]->(c:Category {" + id
        + ": $category}) RETURN count(r)", parameters);
  }

  private static Path exportIntoTheImportDirectory() throws Exception {
    Path exportDir = Path.of(cedarConfig.getImportExportConfig().getExportDir());
    Path importDir = Path.of(cedarConfig.getImportExportConfig().getImportDir());
    FileUtils.deleteDirectory(importDir.toFile());
    export();
    FileUtils.moveDirectory(exportDir.toFile(), importDir.toFile());
    return importDir;
  }

  private static void export() throws Exception {
    FileUtils.deleteDirectory(Path.of(cedarConfig.getImportExportConfig().getExportDir()).toFile());
    ImpexExportAll export = new ImpexExportAll();
    export.setArguments(new String[]{"impex-exportAll"});
    export.injectConfig(cedarConfig);
    export.setOutput(new AdminOutput());
    export.init();
    Console.Run<Integer> run = Console.run(export::execute);
    assertEquals(0, (int) run.result(), run.printed());
  }

  /** Runs the import with the operator confirming, so only the checks can stop it. */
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

  private static Path categoryArchive(Path importDir, String categoryId) throws Exception {
    String uuid = cedarConfig.getLinkedDataUtil().getUUID(categoryId, CedarResourceType.CATEGORY);
    try (Stream<Path> files = Files.walk(importDir.resolve(ImportExportConstants.CATEGORIES_DIR))) {
      return files.filter(f -> f.getFileName().toString().equals(uuid + ".zip")).findFirst()
          .orElseThrow(() -> new AssertionError("no archive for the category " + categoryId));
    }
  }

  private static void adjustManifest(Path importDir, int delta) throws Exception {
    Path manifest = importDir.resolve(ImportExportConstants.MANIFEST_FILE);
    ObjectNode content = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(manifest.toFile());
    content.put(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY,
        content.get(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY).asInt() + delta);
    Files.writeString(manifest, content.toString());
  }

  /** Rewrites an archive's node and arcs. */
  private static void rewrite(Path archive, Consumer<Map<String, JsonNode>> change) throws Exception {
    Map<String, JsonNode> parts = new TreeMap<>();
    try (ZipFile file = new ZipFile(archive.toFile())) {
      for (var entry : Collections.list(file.entries())) {
        parts.put(entry.getName(), JsonMapper.STRICT_MAPPER.readTree(file.getInputStream(entry)));
      }
    }
    change.accept(parts);
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
      for (Map.Entry<String, JsonNode> part : parts.entrySet()) {
        zip.putNextEntry(new ZipEntry(part.getKey()));
        zip.write(JsonMapper.STRICT_MAPPER.writeValueAsString(part.getValue()).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
  }

  private static String artifact(FolderServiceSession folders, CedarFolderId parent, FolderServerSchemaArtifact artifact,
                                 CedarResourceType type, String name, String version, String status,
                                 boolean latest, boolean latestDraft, boolean latestPublished) {
    artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type));
    artifact.setName(name);
    artifact.setDescription("Exported by ImpexCategoryRoundTripTest");
    artifact.setVersion(version);
    artifact.setPublicationStatus(status);
    artifact.setLatestVersion(latest);
    artifact.setLatestDraftVersion(latestDraft);
    artifact.setLatestPublishedVersion(latestPublished);
    return folders.createResourceAsChildOfId(artifact, parent).getId();
  }

  private static JsonNode document(String id, String name) {
    ObjectNode document = JsonMapper.STRICT_MAPPER.createObjectNode();
    document.put("@id", id);
    document.put("schema:name", name);
    return document;
  }

  private static JsonNode valueConstraintDocument(String id, String name) {
    ObjectNode document = JsonMapper.STRICT_MAPPER.createObjectNode();
    document.put("@id", id);
    document.put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    document.set("@context", SchemaContexts.field());
    document.put("schema:name", name);
    document.put("schema:schemaVersion", "1.7.0");
    document.put("pav:version", "1.0.0");
    document.put("bibo:status", "bibo:published");
    ObjectNode constraints = document.putObject("_valueConstraints");
    constraints.put("datatype", "xsd:string");
    constraints.put("minLength", 6);
    constraints.put("maxLength", 16);
    constraints.put("regex", "^SP-[A-Z0-9]+$");
    return document;
  }

  private static JsonNode boundTextFieldDocument(String id, String name, String vcId) {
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
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", "1.0.0");
    ObjectNode constraints = field.putObject("_valueConstraints");
    constraints.put("requiredValue", false);
    constraints.put("minLength", 6);
    constraints.put("maxLength", 16);
    constraints.put("regex", "^SP-[A-Z0-9]+$");
    return field;
  }
}
