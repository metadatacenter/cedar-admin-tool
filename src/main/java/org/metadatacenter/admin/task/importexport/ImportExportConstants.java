package org.metadatacenter.admin.task.importexport;

public abstract class ImportExportConstants {

  public static final String CONTENT_SUFFIX = "content.json";
  public static final String NODE_SUFFIX = "resource.json";
  public static final String INCOMING_SUFFIX = "arcs-incoming.json";

  /** The export's directory of category archives, beside {@code users}, {@code groups} and {@code resources}. */
  public static final String CATEGORIES_DIR = "categories";

  /**
   * The export's manifest. It records how many category archives the export wrote and whether it read every
   * category, so an import can tell a damaged category export from one made before categories were exported.
   */
  public static final String MANIFEST_FILE = "export-manifest.json";

  /** The manifest's format version. An import refuses a manifest with a higher version. */
  public static final int MANIFEST_FORMAT_VERSION = 2;

  public static final String MANIFEST_FORMAT_VERSION_KEY = "formatVersion";
  public static final String MANIFEST_CATEGORY_ARCHIVES_KEY = "categoryArchives";
  public static final String MANIFEST_CATEGORIES_COMPLETE_KEY = "categoriesComplete";
}
