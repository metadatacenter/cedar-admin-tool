package org.metadatacenter.admin.task.importexport;

import com.mongodb.client.MongoClient;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.service.mongodb.TemplateElementServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateFieldServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateInstanceServiceMongoDB;
import org.metadatacenter.server.service.mongodb.TemplateServiceMongoDB;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;

import java.util.ArrayList;
import java.util.List;

/**
 * The artifact store's five document services, built the way the artifact server builds them.
 *
 * <p>A field, element or template that holds a {@code _valueConstraintRef} can be written only through a service
 * that checks the reference against the value-constraint collection. The services here share one
 * {@link ValueConstraintReferenceGuard} over that collection, so a bound schema artifact is accepted only when
 * the exact published revision it identifies is already stored. A caller therefore writes value constraints
 * before the schema artifacts that reference them.
 *
 * <p>{@code impex-importAll} and its tests build their services here, so a restore and its fixtures write through
 * the same checks.
 */
public record ImpexArtifactStores(
    TemplateFieldServiceMongoDB fields,
    TemplateElementServiceMongoDB elements,
    TemplateServiceMongoDB templates,
    TemplateInstanceServiceMongoDB instances,
    ValueConstraintServiceMongoDB valueConstraints) {

  /** The resource types whose documents the artifact store holds, in the order a restore writes them. */
  public static final List<CedarResourceType> DOCUMENT_TYPES = List.of(
      CedarResourceType.VALUE_CONSTRAINT,
      CedarResourceType.FIELD,
      CedarResourceType.ELEMENT,
      CedarResourceType.TEMPLATE,
      CedarResourceType.INSTANCE);

  /**
   * The resource types whose collection the configuration does not name. A store with any such type cannot be
   * opened, and a restore refuses before it changes anything.
   */
  public static List<CedarResourceType> unconfiguredTypes(MongoConfig config) {
    List<CedarResourceType> missing = new ArrayList<>();
    for (CedarResourceType type : DOCUMENT_TYPES) {
      String collection = config.getMongoCollectionName(type);
      if (collection == null || collection.isBlank()) {
        missing.add(type);
      }
    }
    return missing;
  }

  /**
   * Opens the five services on the configured database. Every bound-schema write is checked by one reference
   * guard over the value-constraint collection.
   *
   * @throws IllegalStateException when the configuration does not name a collection for every type
   */
  public static ImpexArtifactStores open(MongoClient client, MongoConfig config) {
    List<CedarResourceType> missing = unconfiguredTypes(config);
    if (!missing.isEmpty()) {
      throw new IllegalStateException("The artifact store configuration names no collection for " + missing);
    }
    String database = config.getDatabaseName();
    String fieldCollection = config.getMongoCollectionName(CedarResourceType.FIELD);
    String elementCollection = config.getMongoCollectionName(CedarResourceType.ELEMENT);
    String templateCollection = config.getMongoCollectionName(CedarResourceType.TEMPLATE);
    String instanceCollection = config.getMongoCollectionName(CedarResourceType.INSTANCE);
    String valueConstraintCollection = config.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);

    ValueConstraintReferenceGuard guard =
        new ValueConstraintReferenceGuard(client, database, new ValueConstraintReferenceGuard.Collections(
            fieldCollection, elementCollection, templateCollection, valueConstraintCollection));
    return new ImpexArtifactStores(
        new TemplateFieldServiceMongoDB(client, database, fieldCollection, guard),
        new TemplateElementServiceMongoDB(client, database, elementCollection, guard),
        new TemplateServiceMongoDB(client, database, templateCollection, instanceCollection, guard),
        new TemplateInstanceServiceMongoDB(client, database, instanceCollection),
        new ValueConstraintServiceMongoDB(client, database, valueConstraintCollection));
  }
}
