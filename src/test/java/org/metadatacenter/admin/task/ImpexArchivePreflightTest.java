package org.metadatacenter.admin.task;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.admin.task.importexport.CategoryImportValidator;
import org.metadatacenter.admin.task.importexport.ImportExportConstants;
import org.metadatacenter.admin.task.importexport.ValueConstraintImportValidator;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the importer’s archive checks offline. No administrator key, network or writable store is required. */
class ImpexArchivePreflightTest {
  private static final String ARCHIVE_PROPERTY = "cedar.test.archive";

  @Test
  void preflightLocalExportArchive() {
    String configuredPath = System.getProperty(ARCHIVE_PROPERTY);
    Assumptions.assumeTrue(configuredPath != null && !configuredPath.isBlank(),
        "Set -D" + ARCHIVE_PROPERTY + "=/path/to/export to run the local archive preflight");

    Path importPath = Path.of(configuredPath).normalize();
    assertTrue(Files.isDirectory(importPath),
        "Configured " + ARCHIVE_PROPERTY + " must point to an existing directory");

    Path userImportPath = importPath.resolve("users");
    Path groupImportPath = importPath.resolve("groups");
    Path resourceImportPath = importPath.resolve("resources");
    Path categoryImportPath = importPath.resolve(ImportExportConstants.CATEGORIES_DIR);
    assertTrue(Files.isDirectory(userImportPath) && Files.isDirectory(resourceImportPath),
        "Configured " + ARCHIVE_PROPERTY + " does not look like an impex export directory");

    long startNanos = System.nanoTime();

    List<Path> userArchives = ImpexImportAll.collectArchives(userImportPath);
    List<Path> groupArchives = ImpexImportAll.collectArchives(groupImportPath);
    List<Path> resourceArchives = ImpexImportAll.collectArchives(resourceImportPath);
    List<Path> categoryArchives = ImpexImportAll.collectArchives(categoryImportPath);

    assertTrue(!userArchives.isEmpty() && !resourceArchives.isEmpty(), "Expected user and resource archives");
    long auxiliaryErrors = userArchives.stream()
        .filter(p -> ValueConstraintImportValidator.validateAuxiliaryArchive(p, true) != null
            || !canDeserializeUserContent(p)).count()
        + groupArchives.stream()
        .filter(p -> ValueConstraintImportValidator.validateAuxiliaryArchive(p, false) != null).count();

    var validation = ValueConstraintImportValidator.validateResourceArchives(resourceArchives);
    var categoryPlan = CategoryImportValidator.validate(
        importPath, categoryArchives, userArchives, groupArchives, resourceArchives);
    // Only safe aggregate diagnostics can enter build logs, even when validation fails.
    long invalidArcs = validation.errors().stream().filter(message -> message.contains("incoming arc")).count();
    long totalErrors = auxiliaryErrors + validation.errors().size() + categoryPlan.errors().size();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    var counts = validation.resourceCounts();
    String summary = "ImpexArchivePreflight"
        + " status=" + (totalErrors == 0 ? "PASS" : "FAIL")
        + " users=" + userArchives.size()
        + " groups=" + groupArchives.size()
        + " resources=" + resourceArchives.size()
        + " folders=" + counts.getOrDefault(CedarResourceType.FOLDER, 0)
        + " fields=" + counts.getOrDefault(CedarResourceType.FIELD, 0)
        + " elements=" + counts.getOrDefault(CedarResourceType.ELEMENT, 0)
        + " templates=" + counts.getOrDefault(CedarResourceType.TEMPLATE, 0)
        + " instances=" + counts.getOrDefault(CedarResourceType.INSTANCE, 0)
        + " valueConstraints=" + validation.valueConstraintCount()
        + " boundFields=" + validation.boundFieldCount()
        + " categoryMode=" + categoryPlan.mode()
        + " categoryArchives=" + categoryArchives.size()
        + " categories=" + categoryPlan.categories().size()
        + " categoryGrants=" + categoryPlan.grantCount()
        + " categoryAssignments=" + categoryPlan.assignmentCount()
        + " skippedLegacyAssignments=" + categoryPlan.skippedLegacyAssignments()
        + " errors=" + totalErrors
        + " invalidResourceArcs=" + invalidArcs
        + " elapsedMs=" + elapsedMs;
    System.out.println(summary);

    assertEquals(0, totalErrors, summary);
    assertEquals(resourceArchives.size(), validation.restoreOrder().size(),
        "Restore order must include every validated resource archive");
  }

  private static boolean canDeserializeUserContent(Path archive) {
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      ZipEntry entry = zip.getEntry(ImportExportConstants.CONTENT_SUFFIX);
      if (entry == null) {
        return false;
      }
      JsonNode content;
      try (InputStream in = zip.getInputStream(entry)) {
        content = JsonMapper.STRICT_MAPPER.readTree(in);
      }
      if (content == null || !content.isObject()) {
        return false;
      }
      JsonMapper.TOLERANT_MAPPER.treeToValue(content, CedarUser.class);
      return true;
    } catch (IOException e) {
      return false;
    }
  }


  @Test
  void restoreUsesValidatedCopyAndReportsReadFailures(@org.junit.jupiter.api.io.TempDir Path root) throws IOException {
    Path source = Files.createDirectories(root.resolve("export/users")).resolve("user.zip");
    String node = ImportExportConstants.NODE_SUFFIX;
    try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(source))) {
      zip.putNextEntry(new ZipEntry(node));
      zip.write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      zip.putNextEntry(new ZipEntry(ImportExportConstants.CONTENT_SUFFIX));
      zip.write('{');
    }
    Path staged = Files.createDirectory(root.resolve("private"));
    ImpexImportAll.stageExport(root.resolve("export"), staged);
    Files.delete(source);
    Path copy = staged.resolve("users/user.zip");
    assertTrue(ImpexImportAll.getArchivedFile(copy, node).isObject());
    assertTrue(ImpexImportAll.getArchivedFile(copy, ImportExportConstants.INCOMING_SUFFIX).isEmpty());
    for (String name : List.of("missing", ImportExportConstants.CONTENT_SUFFIX)) {
      var error = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
          () -> ImpexImportAll.getArchivedFile(copy, name));
      assertTrue(error.getMessage().contains("user.zip") && error.getMessage().contains(name));
      assertTrue(error.getCause() instanceof IOException);
    }
    Files.delete(copy);
    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
        () -> ImpexImportAll.getArchivedFile(copy, node));
  }
}
