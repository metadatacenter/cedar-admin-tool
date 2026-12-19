package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.artifacts.model.core.SchemaArtifact;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintException;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintReference;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintResolver;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.server.dao.mongodb.ValueConstraintDocuments;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Validates resource archives before {@code impex-importAll} wipes Neo4j and MongoDB.
 *
 * <p>The validator reads only the archives and performs no network or store access. An export made before value
 * constraints existed holds only folders, fields, elements, templates and instances at model version 1.6.0 or
 * earlier, and it is accepted as before. For an export that holds value constraints, the validator checks each
 * standalone definition's envelope, provenance, rules and terminology release pins; each predecessor chain; each
 * reference a coded definition makes to another definition; each bound field's exact reference and effective rule
 * snapshot; the {@code 1.7.0} model version of every schema that holds a binding; and every incoming arc's label.
 * Any finding refuses the import before either store is changed.
 *
 * <p>A coded definition can be composed: beside {@code values} it can state an {@code exclude} list, and either
 * list can hold an {@code intersection} of atomic operands or a {@code reference} to another published coded
 * definition. Each reference must identify a definition the import holds, at its exact version.
 *
 * <p>The store checks the envelope. The same reader and projection used for HTTP writes check the rules, the
 * reference graph and field snapshots. The import also verifies the revision graph and the presence of release
 * pins offline.
 */
public final class ValueConstraintImportValidator {

  private static final Set<CedarResourceType> IMPORTED_TYPES = EnumSet.of(
      CedarResourceType.FOLDER,
      CedarResourceType.FIELD,
      CedarResourceType.ELEMENT,
      CedarResourceType.TEMPLATE,
      CedarResourceType.INSTANCE,
      CedarResourceType.VALUE_CONSTRAINT);

  private static final Set<String> FORBIDDEN_STANDALONE_TOP_LEVEL_KEYS = Set.of(
      ModelNodeNames.UI,
      ModelNodeNames.JSON_SCHEMA_PROPERTIES,
      ModelNodeNames.JSON_SCHEMA_REQUIRED,
      ModelNodeNames.JSON_SCHEMA_ITEMS,
      ModelNodeNames.JSON_SCHEMA_TYPE,
      ModelNodeNames.JSON_SCHEMA_ADDITIONAL_PROPERTIES,
      ModelNodeNames.JSON_SCHEMA_SCHEMA,
      ModelNodeNames.JSON_SCHEMA_ONE_OF,
      ModelNodeNames.JSON_SCHEMA_ENUM,
      ModelNodeNames.VALUE_CONSTRAINT_REF);

  private static final String OPERAND_TYPE = "type";
  private static final String OPERAND_VERSION = "version";
  private static final String PER_SOURCE_EXCLUSIONS = "exclusions";
  private static final Set<String> REFERENCE_KEYS = Set.of(OPERAND_TYPE,
      ModelNodeNames.VALUE_CONSTRAINT_REF_ID, ModelNodeNames.VALUE_CONSTRAINT_REF_VERSION);
  private static final Set<String> INTERSECTION_KEYS = Set.of(OPERAND_TYPE, ModelNodeNames.VALUE_CONSTRAINTS_OF);

  private static final Set<String> METADATA_PROPERTY_KEYS = Set.of(
      ModelNodeNames.JSON_LD_CONTEXT,
      ModelNodeNames.JSON_LD_ID,
      ModelNodeNames.JSON_LD_TYPE,
      ModelNodeNames.SCHEMA_IS_BASED_ON,
      ModelNodeNames.SCHEMA_ORG_NAME,
      ModelNodeNames.SCHEMA_ORG_DESCRIPTION,
      ModelNodeNames.PAV_CREATED_ON,
      ModelNodeNames.PAV_CREATED_BY,
      ModelNodeNames.PAV_LAST_UPDATED_ON,
      ModelNodeNames.OSLC_MODIFIED_BY,
      ModelNodeNames.ANNOTATIONS);

  /** Resource types in the order a restore writes them; a later type may reference an earlier one. */
  private static final List<CedarResourceType> RESTORE_TYPE_ORDER = List.of(
      CedarResourceType.FOLDER,
      CedarResourceType.VALUE_CONSTRAINT,
      CedarResourceType.FIELD,
      CedarResourceType.ELEMENT,
      CedarResourceType.TEMPLATE,
      CedarResourceType.INSTANCE);

  /** A terminology release identifier: the content hash of the release, as 64 lowercase hexadecimal digits. */
  private static final Pattern RELEASE_ID = Pattern.compile("[0-9a-f]{64}");

  /** Coded operators whose source a published definition must pin to one release. */
  private static final Set<String> PINNED_ON_PUBLICATION = Set.of("ontology", "branch");

  private static final Set<String> PROVENANCE_TIME_KEYS = Set.of(
      ModelNodeNames.PAV_CREATED_ON, ModelNodeNames.PAV_LAST_UPDATED_ON);

  private static final Set<String> PROVENANCE_AGENT_KEYS = Set.of(
      ModelNodeNames.PAV_CREATED_BY, ModelNodeNames.OSLC_MODIFIED_BY);

  /** Outcome of validating a set of resource archives. */
  public record ValidationResult(
      List<String> errors,
      Map<CedarResourceType, Integer> resourceCounts,
      int boundFieldCount,
      List<Path> restoreOrder,
      Optional<String> predecessorForIndexCheck) {

    public boolean isValid() {
      return errors.isEmpty();
    }

    public int valueConstraintCount() {
      return resourceCounts.getOrDefault(CedarResourceType.VALUE_CONSTRAINT, 0);
    }
  }

  private record StandaloneValueConstraint(
      Path archive,
      String id,
      String version,
      String status,
      String previousVersion,
      ValueConstraintArtifact definition) {
  }

  private final List<String> errors = new ArrayList<>();
  private final Map<CedarResourceType, Integer> counts = new EnumMap<>(CedarResourceType.class);
  private final Map<CedarResourceType, List<Path>> archivesByType = new EnumMap<>(CedarResourceType.class);
  private final Map<String, StandaloneValueConstraint> valueConstraints = new LinkedHashMap<>();
  private List<StandaloneValueConstraint> valueConstraintRestoreOrder = List.of();
  private int boundFieldCount = 0;

  /**
   * Validates every archive in {@code resourceArchives} and returns all findings. When the archives are valid, the
   * result also gives the order in which a restore writes them: folders, then value constraints with each
   * predecessor before its successor and each referenced definition before the definitions that refer to it, then
   * fields, elements, templates and instances. A bound schema artifact is therefore written only after the exact
   * revision it references and every revision that revision refers to.
   */
  public static ValidationResult validateResourceArchives(List<Path> resourceArchives) {
    ValueConstraintImportValidator validator = new ValueConstraintImportValidator();
    for (Path archive : resourceArchives) {
      validator.inspectArchive(archive);
    }
    int definitionIssues = validator.errors.size();
    validator.validatePredecessorChains();
    validator.validateReferenceGraphs();
    if (validator.errors.size() == definitionIssues) {
      validator.orderValueConstraints();
    }
    validator.validateBoundSchemas();
    List<Path> restoreOrder = validator.errors.isEmpty() ? validator.restoreOrder() : List.of();
    return new ValidationResult(
        List.copyOf(validator.errors),
        Map.copyOf(validator.counts),
        validator.boundFieldCount,
        restoreOrder, validator.valueConstraints.values().stream().map(StandaloneValueConstraint::previousVersion)
            .filter(Objects::nonNull).findFirst());
  }

  private List<Path> restoreOrder() {
    List<Path> order = new ArrayList<>();
    for (CedarResourceType type : RESTORE_TYPE_ORDER) {
      if (type == CedarResourceType.VALUE_CONSTRAINT) {
        valueConstraintRestoreOrder.forEach(vc -> order.add(vc.archive()));
      } else {
        order.addAll(archivesByType.getOrDefault(type, List.of()));
      }
    }
    return List.copyOf(order);
  }

  /**
   * Orders the value constraints so that each follows every definition it depends on: its
   * {@code pav:previousVersion} and the target of each of its references. Each definition is placed at its longest
   * distance from a definition with no dependency, and definitions at the same distance keep the order in which the
   * archives were given. A dependency the import does not hold has already been reported, as has a cycle within
   * the predecessor chains or within the reference graph. Those two graphs together can still form a cycle, which
   * is reported here because no restore order could write either definition first.
   */
  private void orderValueConstraints() {
    Map<String, Set<String>> dependents = new HashMap<>();
    Map<String, Integer> unmet = new HashMap<>();
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      Set<String> dependencies = new LinkedHashSet<>();
      if (vc.previousVersion() != null && valueConstraints.containsKey(vc.previousVersion())) {
        dependencies.add(vc.previousVersion());
      }
      for (ValueConstraintReference reference : references(vc)) {
        String target = reference.id().toString();
        if (valueConstraints.containsKey(target)) {
          dependencies.add(target);
        }
      }
      unmet.put(vc.id(), dependencies.size());
      for (String dependency : dependencies) {
        dependents.computeIfAbsent(dependency, d -> new LinkedHashSet<>()).add(vc.id());
      }
    }

    Map<String, Integer> distance = new HashMap<>();
    Deque<String> ready = new ArrayDeque<>();
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      if (unmet.get(vc.id()) == 0) {
        ready.add(vc.id());
        distance.put(vc.id(), 0);
      }
    }
    while (!ready.isEmpty()) {
      String id = ready.poll();
      int next = distance.get(id) + 1;
      for (String dependent : dependents.getOrDefault(id, Set.of())) {
        distance.merge(dependent, next, Math::max);
        if (unmet.merge(dependent, -1, Integer::sum) == 0) {
          ready.add(dependent);
        }
      }
    }

    List<StandaloneValueConstraint> ordered = new ArrayList<>();
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      if (unmet.get(vc.id()) == 0) {
        ordered.add(vc);
      } else {
        errors.add(vc.archive() + ": value constraint '" + vc.id() + "' depends on itself through its "
            + "pav:previousVersion and reference dependencies, so no restore order can write them first");
      }
    }
    ordered.sort(Comparator.comparingInt(vc -> distance.get(vc.id())));
    valueConstraintRestoreOrder = List.copyOf(ordered);
  }

  /** The distinct references a parsed coded definition makes, in values, exclusions and intersections. */
  private static List<ValueConstraintReference> references(StandaloneValueConstraint vc) {
    if (vc.definition() == null || !(vc.definition().rules() instanceof ValueConstraintRules.CodedRules coded)) {
      return List.of();
    }
    return coded.references().map(ValueConstraintRules.CodedOperand.ReferenceOperand::reference).distinct().toList();
  }

  /**
   * Validates that a non-resource archive (user or group) is readable and holds valid incoming arcs
   * with known {@link RelationLabel} values. Returns an error message or {@code null} when valid.
   */
  public static String validateAuxiliaryArchive(Path archive, boolean requireContent) {
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      JsonNode node = archivedPart(zip, ImportExportConstants.NODE_SUFFIX);
      if (!(node instanceof ObjectNode)) {
        return archive + ": it holds no valid graph node";
      }
      if (requireContent && !(archivedPart(zip, ImportExportConstants.CONTENT_SUFFIX) instanceof ObjectNode)) {
        return archive + ": it holds no valid content document";
      }
      String arcError = validateIncomingArcs(archivedPart(zip, ImportExportConstants.INCOMING_SUFFIX));
      if (arcError != null) {
        return archive + ": " + arcError;
      }
      return null;
    } catch (IOException e) {
      return archive + ": it cannot be read (" + e.getMessage() + ")";
    }
  }

  private void inspectArchive(Path archive) {
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      JsonNode node = archivedPart(zip, ImportExportConstants.NODE_SUFFIX);
      CedarResourceType type = node instanceof ObjectNode
          ? CedarResourceType.forValue(node.path(NodeProperty.Label.RESOURCE_TYPE).asText())
          : null;
      if (type == null || !IMPORTED_TYPES.contains(type)) {
        errors.add(archive + ": it holds no graph node of a folder, field, element, template, instance or value-constraint");
        return;
      }
      counts.merge(type, 1, Integer::sum);
      archivesByType.computeIfAbsent(type, t -> new ArrayList<>()).add(archive);

      String arcError = validateIncomingArcs(archivedPart(zip, ImportExportConstants.INCOMING_SUFFIX));
      if (arcError != null) {
        errors.add(archive + ": " + arcError);
      }

      // Schema contents are streamed after the definitions so the order of ZIP files is immaterial.
      if (type != CedarResourceType.VALUE_CONSTRAINT && type != CedarResourceType.INSTANCE) {
        return;
      }

      JsonNode content = archivedPart(zip, ImportExportConstants.CONTENT_SUFFIX);
      if (!(content instanceof ObjectNode contentObj)) {
        errors.add(archive + ": it holds no document for its " + type.getValue());
        return;
      }

      if (type == CedarResourceType.VALUE_CONSTRAINT) {
        inspectValueConstraint(archive, (ObjectNode) node, contentObj);
      }
    } catch (IOException e) {
      errors.add(archive + ": it cannot be read (" + e.getMessage() + ")");
    }
  }

  private static String validateIncomingArcs(JsonNode arcs) {
    if (arcs == null) {
      return null;
    }
    if (!(arcs instanceof ArrayNode array)) {
      return "incoming arcs must be a JSON array";
    }
    for (int i = 0; i < array.size(); i++) {
      JsonNode arc = array.get(i);
      if (!(arc instanceof ObjectNode)) {
        return "incoming arc at index " + i + " is not an object";
      }
      JsonNode sourceId = arc.get("sourceId");
      JsonNode targetId = arc.get("targetId");
      JsonNode label = arc.get("label");
      if (sourceId == null || !sourceId.isTextual() || sourceId.asText().isBlank()
          || targetId == null || !targetId.isTextual() || targetId.asText().isBlank()
          || label == null || !label.isTextual() || label.asText().isBlank()) {
        return "incoming arc at index " + i + " is missing sourceId, targetId or label";
      }
      if (RelationLabel.forValue(label.asText()) == null) {
        return "incoming arc at index " + i + " has unsupported relation label '" + label.asText() + "'";
      }
    }
    return null;
  }

  private void inspectValueConstraint(Path archive, ObjectNode node, ObjectNode content) {
    String nodeId = textOrNull(node.get(LinkedData.ID));
    if (!ValueConstraintDocuments.isValueConstraintIri(nodeId)) {
      errors.add(archive + ": value-constraint graph node must carry a value-constraint IRI in @id");
      return;
    }

    String storeRefusal = ValueConstraintDocuments.refusal(content, nodeId);
    if (storeRefusal != null) {
      errors.add(archive + ": " + storeRefusal);
      return;
    }

    String version = content.get(ModelNodeNames.PAV_VERSION).asText();
    if (!isValidArtifactVersion(version)) {
      errors.add(archive + ": value constraint pav:version must be a non-zero semantic version, got '" + version + "'");
    }

    String status = content.get(ModelNodeNames.BIBO_STATUS).asText();

    String nodeVersion = textOrNull(node.get(NodeProperty.VERSION.getValue()));
    if (!version.equals(nodeVersion)) {
      errors.add(archive + ": graph node version '" + nodeVersion
          + "' does not match document pav:version '" + version + "'");
    }

    String nodeStatus = textOrNull(node.get(NodeProperty.PUBLICATION_STATUS.getValue()));
    if (!status.equals(nodeStatus)) {
      errors.add(archive + ": graph node publicationStatus '" + nodeStatus
          + "' does not match document bibo:status '" + status + "'");
    }

    String docPrev = textOrNull(content.get(ModelNodeNames.PAV_PREVIOUS_VERSION));
    String nodePrev = extractReferenceId(node.get(NodeProperty.PREVIOUS_VERSION.getValue()));
    if (content.has(ModelNodeNames.PAV_PREVIOUS_VERSION) && !content.get(ModelNodeNames.PAV_PREVIOUS_VERSION).isNull()
        && docPrev == null) {
      errors.add(archive + ": document pav:previousVersion must be a string IRI");
    }
    if (docPrev != null && !ValueConstraintDocuments.isValueConstraintIri(docPrev)) {
      errors.add(archive + ": document pav:previousVersion must be a value-constraint IRI, got '" + docPrev + "'");
    }
    if (nodePrev != null && !ValueConstraintDocuments.isValueConstraintIri(nodePrev)) {
      errors.add(archive + ": graph node previousVersion must be a value-constraint IRI, got '" + nodePrev + "'");
    }
    if (!Objects.equals(docPrev, nodePrev)) {
      errors.add(archive + ": graph node previousVersion '" + nodePrev
          + "' does not match document pav:previousVersion '" + docPrev + "'");
    }
    if (node.hasNonNull(NodeProperty.PREVIOUS_VERSION.getValue()) && nodePrev == null) {
      errors.add(archive + ": invalid graph node previousVersion");
    }

    String schemaVersion = textOrNull(content.get(ModelNodeNames.SCHEMA_ORG_SCHEMA_VERSION));
    if (!ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION.equals(schemaVersion)) {
      errors.add(archive + ": standalone value constraint requires schema:schemaVersion '"
          + ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION + "'");
    }

    for (String forbidden : FORBIDDEN_STANDALONE_TOP_LEVEL_KEYS) {
      if (content.has(forbidden)) {
        errors.add(archive + ": standalone value constraint must not contain '" + forbidden + "'");
      }
    }

    validateProvenance(archive, content);

    JsonNode constraintsNode = content.get(ModelNodeNames.VALUE_CONSTRAINTS);
    if (!(constraintsNode instanceof ObjectNode constraints)) {
      errors.add(archive + ": standalone value constraint must contain an object _valueConstraints");
      return;
    }

    validateStandaloneRules(archive, constraints, BiboStatus.PUBLISHED.getValue().equals(status));

    ValueConstraintArtifact definition = null;
    try {
      definition = new JsonValueConstraintReader().readValueConstraintArtifact(publicDocument(content));
    } catch (RuntimeException invalid) {
      errors.add(archive + ": invalid standalone definition (" + invalid.getMessage() + ")");
    }

    StandaloneValueConstraint existing = valueConstraints.putIfAbsent(nodeId,
        new StandaloneValueConstraint(archive, nodeId, version, status, docPrev, definition));
    if (existing != null) {
      errors.add(archive + ": duplicate value constraint @id '" + nodeId + "' (also in " + existing.archive() + ")");
    }
  }

  /**
   * The restore writes the document as exported, so its provenance is kept only if it is well formed: each
   * timestamp an ISO 8601 date-time with an offset, each agent and the derivation source an absolute IRI.
   */
  private void validateProvenance(Path archive, ObjectNode content) {
    for (String key : PROVENANCE_TIME_KEYS) {
      JsonNode value = content.get(key);
      if (value == null || value.isNull()) {
        continue;
      }
      boolean valid = value.isTextual();
      if (valid) {
        try {
          java.time.OffsetDateTime.parse(value.asText());
        } catch (java.time.format.DateTimeParseException e) {
          valid = false;
        }
      }
      if (!valid) {
        errors.add(archive + ": provenance '" + key + "' must be an ISO 8601 date-time with an offset");
      }
    }
    for (String key : PROVENANCE_AGENT_KEYS) {
      JsonNode value = content.get(key);
      if (value != null && !value.isNull() && !(value.isTextual() && isAbsoluteIri(value.asText()))) {
        errors.add(archive + ": provenance '" + key + "' must be an absolute IRI");
      }
    }
    JsonNode derivedFrom = content.get(ModelNodeNames.PAV_DERIVED_FROM);
    if (derivedFrom != null && !derivedFrom.isNull()
        && !(derivedFrom.isTextual() && isAbsoluteIri(derivedFrom.asText()))) {
      errors.add(archive + ": provenance '" + ModelNodeNames.PAV_DERIVED_FROM + "' must be an absolute IRI");
    }
  }

  private void validateStandaloneRules(Path archive, ObjectNode constraints, boolean published) {
    boolean coded = ModelNodeNames.VALUE_CONSTRAINTS_DATATYPE_IRI.equals(
        textOrNull(constraints.get(ModelNodeNames.VALUE_CONSTRAINTS_DATATYPE)));
    if (coded) {
      validateCodedRules(archive, constraints, published);
    } else if (constraints.has(ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE)) {
      errors.add(archive + ": _valueConstraints.exclude applies only to a coded value constraint, whose datatype is '"
          + ModelNodeNames.VALUE_CONSTRAINTS_DATATYPE_IRI + "'");
    }
  }

  /**
   * Checks the shape of a coded definition's {@code values} and optional {@code exclude}, and the release pin of
   * every ontology and branch operand they hold, including those within an intersection. The reader then checks
   * each operand's content, and {@link #validateReferenceGraphs} checks what each reference identifies.
   */
  private void validateCodedRules(Path archive, ObjectNode constraints, boolean published) {
    JsonNode valuesNode = constraints.get(ModelNodeNames.VALUE_CONSTRAINTS_VALUES);
    if (valuesNode instanceof ArrayNode values && !values.isEmpty()) {
      validateOperands(archive, values, "_valueConstraints." + ModelNodeNames.VALUE_CONSTRAINTS_VALUES, published);
    } else {
      errors.add(archive + ": coded value constraint requires a non-empty _valueConstraints.values array");
    }
    if (constraints.has(ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE)) {
      JsonNode excludeNode = constraints.get(ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE);
      if (excludeNode instanceof ArrayNode exclude && !exclude.isEmpty()) {
        validateOperands(archive, exclude, "_valueConstraints." + ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE,
            published);
      } else {
        errors.add(archive + ": _valueConstraints.exclude must be a non-empty array; omit it to exclude nothing");
      }
    }
  }

  private void validateOperands(Path archive, ArrayNode operands, String listPath, boolean published) {
    for (int i = 0; i < operands.size(); i++) {
      validateOperand(archive, operands.get(i), listPath + "[" + i + "]", published, false);
    }
  }

  private void validateOperand(Path archive, JsonNode item, String itemPath, boolean published,
                               boolean inIntersection) {
    if (!(item instanceof ObjectNode operand)) {
      errors.add(archive + ": " + itemPath + " must be an object");
      return;
    }
    String opType = textOrNull(operand.get(OPERAND_TYPE));
    if (opType == null) {
      errors.add(archive + ": " + itemPath + " is missing 'type'");
      return;
    }
    if (!ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_TYPES.contains(opType)) {
      errors.add(archive + ": unsupported coded entry type '" + opType + "' at " + itemPath);
      return;
    }
    switch (opType) {
      case ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION -> {
        if (inIntersection) {
          errors.add(archive + ": nested intersection at " + itemPath
              + "; an intersection lists only ontology, class, branch and reference operands");
        } else {
          validateIntersection(archive, operand, itemPath, published);
        }
      }
      case ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE -> validateReference(archive, operand, itemPath);
      default -> {
        if (operand.has(PER_SOURCE_EXCLUSIONS)) {
          errors.add(archive + ": retired per-source 'exclusions' at " + itemPath
              + "; a standalone definition removes terms with _valueConstraints.exclude");
        }
        validateReleasePin(archive, opType, operand.get(OPERAND_VERSION), itemPath, published);
      }
    }
  }

  private void validateIntersection(Path archive, ObjectNode intersection, String itemPath, boolean published) {
    intersection.fieldNames().forEachRemaining(key -> {
      if (!INTERSECTION_KEYS.contains(key)) {
        errors.add(archive + ": " + itemPath + " must state only 'type' and 'of', not '" + key + "'");
      }
    });
    JsonNode ofNode = intersection.get(ModelNodeNames.VALUE_CONSTRAINTS_OF);
    if (!(ofNode instanceof ArrayNode of) || of.size() < 2) {
      errors.add(archive + ": " + itemPath + ".of must be an array of at least two operands");
      return;
    }
    for (int j = 0; j < of.size(); j++) {
      validateOperand(archive, of.get(j), itemPath + ".of[" + j + "]", published, true);
    }
  }

  /** A definition states a reference by exact id and version only; the referenced rules are never copied into it. */
  private void validateReference(Path archive, ObjectNode reference, String itemPath) {
    reference.fieldNames().forEachRemaining(key -> {
      if (!REFERENCE_KEYS.contains(key)) {
        errors.add(archive + ": " + itemPath + " must state only 'type', 'id' and 'version', not '" + key + "'");
      }
    });
    if (!ValueConstraintDocuments.isValueConstraintIri(
        textOrNull(reference.get(ModelNodeNames.VALUE_CONSTRAINT_REF_ID)))) {
      errors.add(archive + ": " + itemPath + ".id must be a value-constraint IRI");
    }
    if (!isValidArtifactVersion(textOrNull(reference.get(ModelNodeNames.VALUE_CONSTRAINT_REF_VERSION)))) {
      errors.add(archive + ": " + itemPath + ".version must be a non-zero semantic version");
    }
  }

  private void validateReleasePin(Path archive, String opType, JsonNode version, String itemPath,
                                  boolean published) {
    String path = archive + ": " + itemPath + ".version";
    boolean floating = version == null || version.isNull()
        || (version.isTextual() && "latest".equals(version.asText()));
    if (floating) {
      if (published && PINNED_ON_PUBLICATION.contains(opType)) {
        errors.add(path + " must pin a release: a published value constraint cannot use a floating "
            + opType + " source");
      }
      return;
    }
    if (version.isTextual()) {
      errors.add(path + " string must be 'latest'");
      return;
    }
    if (!version.isObject()) {
      errors.add(path + " must be 'latest' or a release pin object");
      return;
    }
    String releaseId = textOrNull(version.get("id"));
    if (releaseId == null || !RELEASE_ID.matcher(releaseId).matches()) {
      errors.add(path + ".id must identify a release by its 64-digit lowercase hexadecimal content hash");
    }
    JsonNode effectiveDate = version.get("effectiveDate");
    if (effectiveDate != null && !effectiveDate.isNull()) {
      boolean valid = effectiveDate.isTextual();
      if (valid) {
        try {
          java.time.LocalDate.parse(effectiveDate.asText());
        } catch (java.time.format.DateTimeParseException e) {
          valid = false;
        }
      }
      if (!valid) {
        errors.add(path + ".effectiveDate must be an ISO 8601 date string");
      }
    }
    JsonNode declaredVersion = version.get("declaredVersion");
    if (declaredVersion != null && !declaredVersion.isNull()
        && !(declaredVersion.isTextual() && !declaredVersion.asText().isBlank())) {
      errors.add(path + ".declaredVersion must be a non-blank string");
    }
  }

  private void validatePredecessorChains() {
    Map<String, String> claimedPredecessorOwner = new HashMap<>();
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      if (vc.previousVersion() == null) {
        continue;
      }
      StandaloneValueConstraint predecessor = valueConstraints.get(vc.previousVersion());
      if (predecessor == null) {
        errors.add(vc.archive() + ": missing previousVersion value constraint dependency '"
            + vc.previousVersion() + "'");
      } else if (!predecessor.id().equals(vc.id())) {
        // A successor is drafted from a published revision and carries a higher version.
        if (!BiboStatus.PUBLISHED.getValue().equals(predecessor.status())) {
          errors.add(vc.archive() + ": pav:previousVersion '" + vc.previousVersion()
              + "' is not published (status '" + predecessor.status() + "')");
        }
        if (isNumericVersion(vc.version()) && isNumericVersion(predecessor.version())
            && compareVersions(vc.version(), predecessor.version()) <= 0) {
          errors.add(vc.archive() + ": version '" + vc.version() + "' does not follow version '"
              + predecessor.version() + "' of its pav:previousVersion '" + vc.previousVersion() + "'");
        }
      }
      String firstSuccessor = claimedPredecessorOwner.putIfAbsent(vc.previousVersion(), vc.id());
      if (firstSuccessor != null) {
        errors.add(vc.archive() + ": duplicate successor for pav:previousVersion '" + vc.previousVersion()
            + "' (also claimed by '" + firstSuccessor + "')");
      }
    }

    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      Set<String> seen = new HashSet<>();
      String cursor = vc.id();
      while (cursor != null) {
        if (!seen.add(cursor)) {
          errors.add(vc.archive() + ": cycle detected in value constraint pav:previousVersion chain at '" + cursor + "'");
          break;
        }
        StandaloneValueConstraint current = valueConstraints.get(cursor);
        cursor = current == null ? null : current.previousVersion();
      }
    }
  }

  /**
   * Checks every reference a coded definition makes. Each must identify a coded definition the import holds, at
   * the exact version the import holds, and published. Once every reference meets that, each definition's
   * references are resolved as the projection resolves them for a bound field, which refuses a cycle and a graph
   * deeper or wider than {@link ValueConstraintProjection.Limits#DEFAULT}.
   */
  private void validateReferenceGraphs() {
    boolean unresolvable = false;
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      for (ValueConstraintReference reference : references(vc)) {
        StandaloneValueConstraint target = valueConstraints.get(reference.id().toString());
        String problem = referenceProblem(reference, target);
        if (problem != null) {
          errors.add(vc.archive() + ": reference to '" + reference.id() + "' (version " + reference.version() + ") "
              + problem);
          unresolvable = true;
        } else if (target.definition() == null) {
          // The target's own archive has already been refused for its unreadable definition.
          unresolvable = true;
        }
      }
    }
    if (unresolvable) {
      return;
    }

    ValueConstraintResolver resolver = id -> Optional.ofNullable(valueConstraints.get(id.toString()))
        .map(StandaloneValueConstraint::definition);
    for (StandaloneValueConstraint vc : valueConstraints.values()) {
      if (references(vc).isEmpty()) {
        continue;
      }
      try {
        ValueConstraintProjection.resolveRules(vc.definition().rules(), resolver);
      } catch (ValueConstraintException unresolved) {
        errors.add(vc.archive() + ": references of value constraint '" + vc.id() + "' cannot be resolved ("
            + unresolved.getMessage() + ")");
      }
    }
  }

  /** Why {@code target} cannot be what {@code reference} identifies, or {@code null} when it can. */
  private static String referenceProblem(ValueConstraintReference reference, StandaloneValueConstraint target) {
    if (target == null) {
      return "identifies a value constraint the import does not hold";
    }
    if (!reference.version().toString().equals(target.version())) {
      return "does not match the version '" + target.version() + "' the import holds";
    }
    if (!BiboStatus.PUBLISHED.getValue().equals(target.status())) {
      return "identifies a value constraint that is not published (status '" + target.status() + "')";
    }
    if (target.definition() != null && !(target.definition().rules() instanceof ValueConstraintRules.CodedRules)) {
      return "identifies a value constraint of datatype '" + target.definition().datatype()
          + "'; a reference identifies only one of datatype '" + ModelNodeNames.VALUE_CONSTRAINTS_DATATYPE_IRI + "'";
    }
    return null;
  }

  // MongoDB adds its own key to the archived document. It is never part of the JSON-LD model.
  private static ObjectNode publicDocument(ObjectNode stored) {
    ObjectNode body = stored.deepCopy();
    body.remove("_id");
    return body;
  }

  private void validateBoundSchemas() {
    // An export may contain hundreds of thousands of fields. Retain the paths and shared revisions,
    // then check each schema independently once all definition identities are known.
    for (var type : List.of(CedarResourceType.FIELD, CedarResourceType.ELEMENT, CedarResourceType.TEMPLATE)) {
      for (Path archive : archivesByType.getOrDefault(type, List.of())) {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
          var content = archivedPart(zip, ImportExportConstants.CONTENT_SUFFIX);
          if (content instanceof ObjectNode schema) {
            int issues = errors.size();
            boolean bound = walkSchemaNode(archive, schema, "");
            if (errors.size() == issues && (bound || schema.findValue(ModelNodeNames.VALUE_CONSTRAINT_REF) != null)) {
              validateSnapshot(archive, type, publicDocument(schema));
            }
          } else {
            errors.add(archive + ": it holds no document for its " + type.getValue());
          }
        } catch (IOException e) {
          errors.add(archive + ": cannot check bound schemas (" + e.getMessage() + ")");
        }
      }
    }
  }

  private boolean walkSchemaNode(Path archive, JsonNode node, String path) {
    if (!(node instanceof ObjectNode obj)) {
      return false;
    }
    JsonNode items = obj.get(ModelNodeNames.JSON_SCHEMA_ITEMS);
    if (items instanceof ObjectNode) {
      return walkSchemaNode(archive, items, path + "/items");
    }

    String atType = textOrNull(obj.get(LinkedData.TYPE));
    if (ModelNodeNames.TEMPLATE_SCHEMA_ARTIFACT_TYPE_IRI.equals(atType)
        || ModelNodeNames.ELEMENT_SCHEMA_ARTIFACT_TYPE_IRI.equals(atType)) {
      boolean anyChildRequires170 = false;
      JsonNode properties = obj.get(ModelNodeNames.JSON_SCHEMA_PROPERTIES);
      if (properties instanceof ObjectNode propsObj) {
        for (Iterator<Map.Entry<String, JsonNode>> it = propsObj.fields(); it.hasNext(); ) {
          Map.Entry<String, JsonNode> entry = it.next();
          if (METADATA_PROPERTY_KEYS.contains(entry.getKey())) {
            continue;
          }
          String childPath = path + "/properties/" + escapePointer(entry.getKey());
          if (walkSchemaNode(archive, entry.getValue(), childPath)) {
            anyChildRequires170 = true;
          }
        }
      }
      checkSchemaVersionCoupling(archive, obj, path, anyChildRequires170);
      return anyChildRequires170;
    }

    // A composed coded rule reaches a field only as the snapshot of a bound definition, which validateSnapshot
    // checks against the projection, resolved references included. An unbound field has no such source.
    boolean hasRef = obj.has(ModelNodeNames.VALUE_CONSTRAINT_REF);
    if (!hasRef && obj.get(ModelNodeNames.VALUE_CONSTRAINTS) instanceof ObjectNode constraints) {
      for (String composed : List.of(ModelNodeNames.VALUE_CONSTRAINTS_VALUES, ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE)) {
        if (constraints.has(composed)) {
          errors.add(archive + ": unbound field at " + displayPath(path) + " must not carry '_valueConstraints."
              + composed + "'; only a bound field's snapshot holds a composed coded rule");
        }
      }
    }

    checkSchemaVersionCoupling(archive, obj, path, hasRef);
    if (hasRef) {
      boundFieldCount++;
      validateBoundField(archive, obj, path);
    }
    return hasRef;
  }

  private void checkSchemaVersionCoupling(Path archive, ObjectNode node, String path, boolean requires170) {
    String version = textOrNull(node.get(ModelNodeNames.SCHEMA_ORG_SCHEMA_VERSION));
    if (requires170) {
      if (!ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION.equals(version)) {
        errors.add(archive + ": schema with value-constraint binding at " + displayPath(path)
            + " requires schema:schemaVersion '" + ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION + "'");
      }
    } else if (ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION.equals(version)) {
      errors.add(archive + ": unbound schema at " + displayPath(path)
          + " must not declare schema:schemaVersion '" + ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION + "'");
    }
  }

  private void validateBoundField(Path archive, ObjectNode field, String path) {
    String location = displayPath(path);
    JsonNode refNode = field.get(ModelNodeNames.VALUE_CONSTRAINT_REF);
    if (!(refNode instanceof ObjectNode ref)) {
      errors.add(archive + ": _valueConstraintRef at " + location + " must be an object with exact id and version");
      return;
    }

    Set<String> refKeys = new HashSet<>();
    ref.fieldNames().forEachRemaining(refKeys::add);
    if (!refKeys.equals(ModelNodeNames.VALUE_CONSTRAINT_REF_KEYWORDS)) {
      errors.add(archive + ": _valueConstraintRef at " + location + " must contain exactly 'id' and 'version'");
      return;
    }

    String refId = textOrNull(ref.get(ModelNodeNames.VALUE_CONSTRAINT_REF_ID));
    String refVersion = textOrNull(ref.get(ModelNodeNames.VALUE_CONSTRAINT_REF_VERSION));
    if (!ValueConstraintDocuments.isValueConstraintIri(refId)) {
      errors.add(archive + ": _valueConstraintRef.id at " + location + " must be a value-constraint IRI");
      return;
    }
    if (!isValidArtifactVersion(refVersion)) {
      errors.add(archive + ": _valueConstraintRef.version at " + location + " must be a non-zero semantic version");
      return;
    }

    StandaloneValueConstraint target = valueConstraints.get(refId);
    if (target == null) {
      errors.add(archive + ": bound field at " + location + " references missing value constraint '"
          + refId + "' (version " + refVersion + ")");
      return;
    }
    if (!BiboStatus.PUBLISHED.getValue().equals(target.status())) {
      errors.add(archive + ": bound field at " + location + " references non-published value constraint '"
          + refId + "' (status '" + target.status() + "')");
      return;
    }
    if (!refVersion.equals(target.version())) {
      errors.add(archive + ": bound field at " + location + " references version '" + refVersion
          + "' of '" + refId + "', but import holds version '" + target.version() + "'");
      return;
    }

    // Keep the archive-specific numeric diagnostic. validateSnapshot checks all kinds and projections.
    if (target.definition() != null && target.definition().rules() instanceof ValueConstraintRules.NumericRules
        && !"numeric".equals(field.path("_ui").path("inputType").asText())) {
      errors.add(archive + ": bound field at " + location + " is incompatible with numeric value constraint " + refId);
    }
  }

  /** Read the entire schema so nested and repeated fields retain their parent settings. */
  private void validateSnapshot(Path archive, CedarResourceType type, ObjectNode body) {
    String family = switch (type) {
      case FIELD -> switch (body.path("_ui").path("inputType").asText()) {
        case "numeric", "duration", "temporal", "boolean" -> body.path("_ui").path("inputType").asText() + " field";
        default -> body.path("properties").has("@id") ? "controlled-term field" : "text field";
      };
      default -> type.getValue();
    };
    try {
      JsonArtifactReader reader = new JsonArtifactReader();
      SchemaArtifact schema = switch (type) {
        case FIELD -> reader.readFieldSchemaArtifact(body);
        case ELEMENT -> reader.readElementSchemaArtifact(body);
        case TEMPLATE -> reader.readTemplateSchemaArtifact(body);
        default -> throw new IllegalArgumentException("Expected a schema artifact");
      };
      ValueConstraintProjection.requireResolved(schema);
      ValueConstraintProjection.resolve(schema, id -> Optional.ofNullable(valueConstraints.get(id.toString()))
          .map(StandaloneValueConstraint::definition));
    } catch (RuntimeException invalid) {
      errors.add(archive + ": bound " + family + " effective rules could not be verified (" + invalid.getMessage() + ")");
    }
  }

  private static JsonNode archivedPart(ZipFile zip, String name) throws IOException {
    ZipEntry entry = zip.getEntry(name);
    if (entry == null) {
      return null;
    }
    try (InputStream in = zip.getInputStream(entry)) {
      return JsonMapper.STRICT_MAPPER.readTree(in);
    }
  }

  private static String textOrNull(JsonNode node) {
    return node != null && node.isTextual() ? node.asText() : null;
  }

  private static String extractReferenceId(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isTextual()) {
      return node.asText();
    }
    if (node.isObject()) {
      return textOrNull(node.get("id"));
    }
    return null;
  }

  private static boolean isValidArtifactVersion(String version) {
    if (!ValueConstraintDocuments.isScalarVersion(version) || "0.0.0".equals(version)) {
      return false;
    }
    for (String part : version.split("\\.")) {
      if (part.length() > 10 || (part.length() == 10 && part.compareTo(String.valueOf(Integer.MAX_VALUE)) > 0)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isNumericVersion(String version) {
    return isValidArtifactVersion(version) && version.matches("\\d{1,10}(\\.\\d{1,10})*");
  }

  /** Compares two versions that {@link #isNumericVersion} accepts, component by component. */
  private static int compareVersions(String a, String b) {
    String[] left = a.split("\\.");
    String[] right = b.split("\\.");
    for (int i = 0; i < Math.max(left.length, right.length); i++) {
      long l = i < left.length ? Long.parseLong(left[i]) : 0;
      long r = i < right.length ? Long.parseLong(right[i]) : 0;
      if (l != r) {
        return Long.compare(l, r);
      }
    }
    return 0;
  }

  private static boolean isAbsoluteIri(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    try {
      URI uri = new URI(value);
      if (!uri.isAbsolute()) {
        return false;
      }
      String scheme = uri.getScheme();
      if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
        return uri.getRawAuthority() != null && !uri.getRawAuthority().isEmpty();
      }
      return true;
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private static String escapePointer(String component) {
    return component.replace("~", "~0").replace("/", "~1");
  }

  private static String displayPath(String path) {
    return path.isEmpty() ? "/" : path;
  }
}
