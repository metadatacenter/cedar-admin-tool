package org.metadatacenter.admin.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import org.metadatacenter.admin.task.importexport.ImportExportConstants;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarResourceId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.FolderServerArc;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphServiceSession;
import org.metadatacenter.server.GroupServiceSession;
import org.metadatacenter.server.UserServiceSession;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.server.service.*;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateInstanceServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ImpexExportAll extends AbstractNeo4JAccessTask {

  public static final String DEFAULT_SORT = "name";
  private static final int EXPORT_MAX_COUNT = 1000000;
  private static final int LOG_BY = 100;

  private FolderServiceSession neo4jFolderSession;
  private UserServiceSession neo4jUserSession;
  private GroupServiceSession neo4jGroupSession;
  private GraphServiceSession neo4jGraphSession;
  private ObjectMapper prettyMapper;
  private List<CedarResourceType> resourceTypeList;
  private List<String> sortList;
  private static TemplateFieldService<String, JsonNode> templateFieldService;
  private static TemplateElementService<String, JsonNode> templateElementService;
  private static TemplateService<String, JsonNode> templateService;
  private static TemplateInstanceService<String, JsonNode> templateInstanceService;
  private static ValueConstraintService<String, JsonNode> valueConstraintService;
  private static UserService userService;
  private int artifactsWithoutDocument;
  private Map<CedarResourceType, Integer> exportedCounts;
  private static final int CATEGORY_PAGE_SIZE = 1000;
  private CategoryServiceSession neo4jCategorySession;
  private int exportedCategories;


  public ImpexExportAll() {
    description.add("Exports users, groups, categories, folders and resources into a directory structure");
    description.add("The export is executed using the cedar-admin user");
    description.add("The export target is the $CEDAR_HOME/export folder");
  }

  @Override
  public void init() {
    super.init();
  }

  /** The archives the export failed to write; a non-zero count fails the export. */
  private int archivesNotWritten;

  @Override
  public int execute() {
    String exportDir = cedarConfig.getImportExportConfig().getExportDir();
    out.println("Export dir:=>" + exportDir + "<=");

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

    MongoClient mongoClientForDocuments = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();

    MongoConfig artifactServerConfig = cedarConfig.getArtifactServerConfig();

    templateFieldService = new TemplateFieldServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        artifactServerConfig.getMongoCollectionName(CedarResourceType.FIELD));

    templateElementService = new TemplateElementServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        artifactServerConfig.getMongoCollectionName(CedarResourceType.ELEMENT));

    templateService = new TemplateServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        artifactServerConfig.getMongoCollectionName(CedarResourceType.TEMPLATE));

    templateInstanceService = new TemplateInstanceServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        artifactServerConfig.getMongoCollectionName(CedarResourceType.INSTANCE));

    valueConstraintService = new ValueConstraintServiceMongoDB(
        mongoClientForDocuments,
        artifactServerConfig.getDatabaseName(),
        artifactServerConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT));

    userService = getNeoUserService();

    neo4jFolderSession = createCedarFolderSession(cedarConfig);
    neo4jUserSession = createCedarUserSession(cedarConfig);
    neo4jGroupSession = createCedarGroupSession(cedarConfig);
    neo4jGraphSession = createCedarGraphSession(cedarConfig);
    neo4jCategorySession = CedarDataServices.getInstance().getCategoryServiceSession(
        CedarRequestContextFactory.fromAdminUser(cedarConfig, getNeoUserService()));

    linkedDataUtil = cedarConfig.getLinkedDataUtil();


    archivesNotWritten = 0;
    out.info("Exporting users");
    Path exportPath = Paths.get(exportDir);
    // An interrupted or partial export must never pass for a complete older backup.
    exportedCategories = 0;
    writeManifest(exportPath, false);
    if (archivesNotWritten > 0) return -1;
    Path userExportPath = exportPath.resolve("users");
    serializeUsers(userExportPath);

    out.info("Exporting groups");
    Path groupExportPath = exportPath.resolve("groups");
    serializeGroups(groupExportPath);

    out.info("Exporting categories");
    boolean categoriesComplete = serializeCategories(exportPath.resolve(ImportExportConstants.CATEGORIES_DIR));

    String rootPath = neo4jFolderSession.getRootPath();
    FolderServerFolder rootFolder = neo4jFolderSession.findFolderByPath(rootPath);

    out.info("Exporting resources");
    Path resourceExportPath = exportPath.resolve("resources");
    artifactsWithoutDocument = 0;
    exportedCounts = new EnumMap<>(CedarResourceType.class);
    walkFolder(resourceExportPath, rootFolder, 0);

    // Such an artifact is exported with JSON null as its document, and impex-importAll refuses the export.
    if (artifactsWithoutDocument > 0) {
      out.error((artifactsWithoutDocument == 1 ? "1 artifact has" : artifactsWithoutDocument + " artifacts have")
          + " no document in the artifact store. The rest of the installation was exported, but impex-importAll "
          + "refuses this export.");
      return -1;
    }
    if (archivesNotWritten > 0) {
      out.error((archivesNotWritten == 1 ? "1 archive was" : archivesNotWritten + " archives were")
          + " not written, so the export is incomplete.");
      return -1;
    }
    if (!categoriesComplete) return -1;
    writeManifest(exportPath, true);
    if (archivesNotWritten > 0) return -1;
    out.info("Exported "
        + exportedCategories + " categories, "
        + exportedCounts.getOrDefault(CedarResourceType.FOLDER, 0) + " folders, "
        + exportedCounts.getOrDefault(CedarResourceType.FIELD, 0) + " fields, "
        + exportedCounts.getOrDefault(CedarResourceType.ELEMENT, 0) + " elements, "
        + exportedCounts.getOrDefault(CedarResourceType.TEMPLATE, 0) + " templates, "
        + exportedCounts.getOrDefault(CedarResourceType.INSTANCE, 0) + " instances, and "
        + exportedCounts.getOrDefault(CedarResourceType.VALUE_CONSTRAINT, 0) + " value constraints.");
    return 0;
  }


  private int walkFolder(Path path, FileSystemResource node, int idx) {
    idx++;
    if (node instanceof FolderServerFolder folder) {
      Path candidateFolder = serializeFolder(path, folder, idx);
      List<FileSystemResource> folderContents = neo4jFolderSession.findFolderContentsFiltered(folder.getResourceId(), resourceTypeList,
          ResourceVersionFilter.ALL, ResourcePublicationStatusFilter.ALL, EXPORT_MAX_COUNT, 0, sortList);
      if (!folderContents.isEmpty()) {
        candidateFolder.toFile().mkdirs();
        for (FileSystemResource child : folderContents) {
          idx = walkFolder(candidateFolder, child, idx);
        }
      }
    } else {
      serializeResource(path, node, idx);
    }
    return idx;
  }

  private Path serializeFolder(Path path, FolderServerFolder folder, int idx) {
    String id = folder.getId();
    String uuid = linkedDataUtil.getUUID(id, CedarResourceType.FOLDER);
    CedarFolderId rid = CedarFolderId.build(id);

    String partition = uuid.substring(0, 2);
    Path folderDir = path.resolve(partition);
    Path wrapperDir = folderDir.resolve(uuid);
    folderDir.toFile().mkdirs();

    List<FolderServerArc> incomingArcs = neo4jGraphSession.getIncomingArcs(rid);

    Map<String, Object> contents = new HashMap<>();
    contents.put(ImportExportConstants.NODE_SUFFIX, folder);
    contents.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);

    createZippedContent(folderDir, uuid, contents);
    exportedCounts.merge(CedarResourceType.FOLDER, 1, Integer::sum);

    logProgress("folder", idx);

    return wrapperDir;
  }

  private void logProgress(String type, int idx) {
    if (idx % LOG_BY == 0) {
      out.info("Exporting " + type + ":" + idx);
    }
  }

  private void serializeResource(Path path, FileSystemResource node, int idx) {
    String id = node.getId();
    CedarResourceType resourceType = node.getType();
    String uuid = linkedDataUtil.getUUID(id, resourceType);
    CedarResourceId rid = CedarResourceId.build(id, node.getType());

    String partition = uuid.substring(0, 2);
    Path wrapperDir = path.resolve(partition);
    wrapperDir.toFile().mkdirs();

    JsonNode resource = getArtifactServerContent(id, resourceType);
    if (resource == null) {
      artifactsWithoutDocument++;
      out.error("The " + resourceType.getValue() + " " + id + " has no document in the artifact store.");
    }
    List<FolderServerArc> incomingArcs = neo4jGraphSession.getIncomingArcs(rid);

    Map<String, Object> contents = new HashMap<>();
    contents.put(ImportExportConstants.CONTENT_SUFFIX, resource);
    contents.put(ImportExportConstants.NODE_SUFFIX, node);
    contents.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);

    createZippedContent(wrapperDir, uuid, contents);
    exportedCounts.merge(resourceType, 1, Integer::sum);

    logProgress("artifact", idx);
  }

  private JsonNode getArtifactServerContent(String id, CedarResourceType resourceType) {
    JsonNode response = null;
    try {
      if (resourceType == CedarResourceType.FIELD) {
        response = templateFieldService.findTemplateField(id);
      } else if (resourceType == CedarResourceType.ELEMENT) {
        response = templateElementService.findTemplateElement(id);
      } else if (resourceType == CedarResourceType.TEMPLATE) {
        response = templateService.findTemplate(id);
      } else if (resourceType == CedarResourceType.INSTANCE) {
        response = templateInstanceService.findTemplateInstance(id);
      } else if (resourceType == CedarResourceType.VALUE_CONSTRAINT) {
        response = valueConstraintService.findValueConstraint(id);
      }
    } catch (IOException e) {
      out.error("There was an error retrieving content for: " + resourceType + ":" + id, e);
    }
    return response;
  }


  private void serializeUsers(Path path) {
    path.toFile().mkdirs();
    List<CedarUser> users = userService.findAll();
    out.info("User count:" + users.size());
    for (CedarUser u : users) {
      serializeUser(path, u);
    }
  }

  private void serializeUser(Path path, CedarUser u) {
    String id = u.getId();
    String uuid = linkedDataUtil.getUUID(id, CedarResourceType.USER);
    CedarUserId uid = CedarUserId.build(id);

    String partition = uuid.substring(0, 2);
    Path wrapperDir = path.resolve(partition);
    wrapperDir.toFile().mkdirs();

    FolderServerUser neoUser = neo4jUserSession.getUser(u.getResourceId());
    List<FolderServerArc> incomingArcs = neo4jGraphSession.getIncomingArcs(uid);

    Map<String, Object> contents = new HashMap<>();
    contents.put(ImportExportConstants.CONTENT_SUFFIX, u);
    contents.put(ImportExportConstants.NODE_SUFFIX, neoUser);
    contents.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);

    createZippedContent(wrapperDir, uuid, contents);
  }

  private void serializeGroups(Path path) {
    path.toFile().mkdirs();
    List<FolderServerGroup> groups = neo4jGroupSession.findGroups();
    out.info("Group count:" + groups.size());
    for (FolderServerGroup g : groups) {
      serializeGroup(path, g);
    }
  }

  private void serializeGroup(Path path, FolderServerGroup g) {
    String id = g.getId();
    String uuid = linkedDataUtil.getUUID(id, CedarResourceType.GROUP);
    CedarGroupId gid = CedarGroupId.build(id);

    String partition = uuid.substring(0, 2);
    Path wrapperDir = path.resolve(partition);
    wrapperDir.toFile().mkdirs();

    List<FolderServerArc> incomingArcs = neo4jGraphSession.getIncomingArcs(gid);

    Map<String, Object> contents = new HashMap<>();
    contents.put(ImportExportConstants.NODE_SUFFIX, g);
    contents.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);

    createZippedContent(wrapperDir, uuid, contents);
  }

  /**
   * Writes one archive per category, with its graph node and the arcs that end at it: from its parent, its owner and
   * the users and groups it is shared with. An artifact's assignment to a category is an arc that ends at the
   * artifact, so the artifact's own archive holds it. Returns whether every category was read.
   */
  private boolean serializeCategories(Path path) {
    path.toFile().mkdirs();
    List<FolderServerCategory> categories = new ArrayList<>();
    try {
      long count = neo4jCategorySession.getCategoryCount();
      List<FolderServerCategory> page;
      do {
        page = neo4jCategorySession.getAllCategories(CATEGORY_PAGE_SIZE, categories.size());
        categories.addAll(page);
      } while (page.size() == CATEGORY_PAGE_SIZE && categories.size() < count);
      if (categories.size() != count || neo4jCategorySession.getCategoryCount() != count
          || categories.stream().map(FolderServerCategory::getId).distinct().count() != count) {
        out.error("The category inventory changed during export. Retry with catalog writes paused.");
        return false;
      }
    } catch (RuntimeException e) {
      out.error("The categories could not be read, so none were exported.", e);
      archivesNotWritten++;
      return false;
    }
    out.info("Category count:" + categories.size());
    for (FolderServerCategory category : categories) {
      String id = category.getId();
      String uuid = linkedDataUtil.getUUID(id, CedarResourceType.CATEGORY);
      Path wrapperDir = path.resolve(uuid.substring(0, 2));
      wrapperDir.toFile().mkdirs();

      List<FolderServerArc> incomingArcs = neo4jGraphSession.getIncomingArcs(CedarCategoryId.build(id));

      Map<String, Object> contents = new HashMap<>();
      contents.put(ImportExportConstants.NODE_SUFFIX, category);
      contents.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);
      if (createZippedContent(wrapperDir, uuid, contents)) {
        exportedCategories++;
      }
    }
    return true;
  }

  /**
   * Writes the manifest, which lets impex-importAll tell a damaged category export from one made before categories
   * were exported.
   */
  private void writeManifest(Path exportPath, boolean categoriesComplete) {
    Path manifest = exportPath.resolve(ImportExportConstants.MANIFEST_FILE);
    ObjectNode content = JsonMapper.STRICT_MAPPER.createObjectNode();
    content.put(ImportExportConstants.MANIFEST_FORMAT_VERSION_KEY, ImportExportConstants.MANIFEST_FORMAT_VERSION);
    content.put(ImportExportConstants.MANIFEST_CATEGORY_ARCHIVES_KEY, exportedCategories);
    content.put(ImportExportConstants.MANIFEST_CATEGORIES_COMPLETE_KEY, categoriesComplete);
    try {
      Files.createDirectories(exportPath);
      Files.writeString(manifest, prettyMapper.writeValueAsString(content), StandardCharsets.UTF_8);
    } catch (IOException e) {
      out.error("Could not write " + manifest, e);
      archivesNotWritten++;
    }
  }

  // Neo4j maps an unknown relationship type to a null label. Once serialized, the original
  // type cannot be recovered safely. Reject it while the export manifest still says incomplete.
  static boolean completeIncomingArcs(Object incoming) {
    if (!(incoming instanceof List<?> arcs)) return false;
    for (Object item : arcs) {
      if (!(item instanceof FolderServerArc arc) || arc.getLabel() == null
          || arc.getSourceId() == null || arc.getSourceId().isBlank()
          || arc.getTargetId() == null || arc.getTargetId().isBlank()) return false;
    }
    return true;
  }

  private boolean createZippedContent(Path wrapperDir, String uuid, Map<String, Object> contents) {
    if (!completeIncomingArcs(contents.get(ImportExportConstants.INCOMING_SUFFIX))) {
      if (archivesNotWritten == 0) {
        out.error("Incomplete or unknown graph relationship. Check the grant-label migration for installations "
            + "upgrading from before 3.0.3, then export again.");
      }
      archivesNotWritten++;
      return false;
    }
    Path archive = wrapperDir.resolve(uuid + ".zip");
    try (FileOutputStream fos = new FileOutputStream(archive.toFile());
         ZipOutputStream zipOut = new ZipOutputStream(fos)) {
      for (String suffix : contents.keySet()) {
        addZipJsonExport(zipOut, suffix, contents.get(suffix));
      }
      return true;
    } catch (IOException e) {
      out.error("Could not write " + archive, e);
      archivesNotWritten++;
      return false;
    }
  }

  private void addZipJsonExport(ZipOutputStream zipOut, String suffix, Object o) throws IOException {
    ZipEntry zipEntry = new ZipEntry(suffix);
    zipOut.putNextEntry(zipEntry);
    String s = prettyMapper.writeValueAsString(JsonMapper.STRICT_MAPPER.valueToTree(o));
    zipOut.write(s.getBytes(StandardCharsets.UTF_8));
  }

}
